package io.opendataagent.semantic.metadata;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.mapper.dsl.*;
import io.opendataagent.model.entity.dsl.*;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Semantic metadata service with an in-memory TTL catalog cache to eliminate per-request
 * N+1 PostgreSQL metadata round-trips while supporting explicit local and cross-node
 * Redis Pub/Sub cache invalidation ({@value #METADATA_EVICT_CHANNEL}).
 */
@Slf4j
@Service
public class DslMetaDataServiceImpl implements IDslMetaDataService {

    public static final String METADATA_EVICT_CHANNEL = "data-agent:metadata:evict";

    private static final Object NULL_SENTINEL = new Object();

    private final DslDataSourceMapper dslDataSourceMapper;
    private final DslEntityMapper dslEntityMapper;
    private final DslAttributeMapper dslAttributeMapper;
    private final DslRelationMapper dslRelationMapper;
    private final DslMetricMapper dslMetricMapper;
    private final DslDimensionMapper dslDimensionMapper;
    private final DslDimensionValueMapper dslDimensionValueMapper;
    private final DslMetricDimensionMapper dslMetricDimensionMapper;
    private final DslFilterMapper dslFilterMapper;
    private final DslSynonymMapper dslSynonymMapper;
    private final DslGoldenCaseMapper dslGoldenCaseMapper;

    private final StringRedisTemplate redisTemplate;
    private final boolean redisSyncEnabled;
    private final RedisMessageListenerContainer listenerContainer;
    private final String nodeId = UUID.randomUUID().toString();
    private final List<Runnable> evictListeners = new CopyOnWriteArrayList<>();

    @Value("${dsl.metadata.cache-ttl-ms:60000}")
    private long cacheTtlMs = 60_000L;

    private final AtomicLong cacheVersion = new AtomicLong(1L);
    private volatile CacheState state = new CacheState(0L);

    public DslMetaDataServiceImpl(
            DslDataSourceMapper dslDataSourceMapper,
            DslEntityMapper dslEntityMapper,
            DslAttributeMapper dslAttributeMapper,
            DslRelationMapper dslRelationMapper,
            DslMetricMapper dslMetricMapper,
            DslDimensionMapper dslDimensionMapper,
            DslDimensionValueMapper dslDimensionValueMapper,
            DslMetricDimensionMapper dslMetricDimensionMapper,
            DslFilterMapper dslFilterMapper,
            DslSynonymMapper dslSynonymMapper,
            DslGoldenCaseMapper dslGoldenCaseMapper) {
        this(dslDataSourceMapper, dslEntityMapper, dslAttributeMapper, dslRelationMapper,
                dslMetricMapper, dslDimensionMapper, dslDimensionValueMapper, dslMetricDimensionMapper,
                dslFilterMapper, dslSynonymMapper, dslGoldenCaseMapper, null, null, false);
    }

    @Autowired
    public DslMetaDataServiceImpl(
            DslDataSourceMapper dslDataSourceMapper,
            DslEntityMapper dslEntityMapper,
            DslAttributeMapper dslAttributeMapper,
            DslRelationMapper dslRelationMapper,
            DslMetricMapper dslMetricMapper,
            DslDimensionMapper dslDimensionMapper,
            DslDimensionValueMapper dslDimensionValueMapper,
            DslMetricDimensionMapper dslMetricDimensionMapper,
            DslFilterMapper dslFilterMapper,
            DslSynonymMapper dslSynonymMapper,
            DslGoldenCaseMapper dslGoldenCaseMapper,
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Autowired(required = false) RedisConnectionFactory redisConnectionFactory,
            @Value("${data-agent.distributed.redis-sync-enabled:false}") boolean redisSyncEnabled) {
        this.dslDataSourceMapper = dslDataSourceMapper;
        this.dslEntityMapper = dslEntityMapper;
        this.dslAttributeMapper = dslAttributeMapper;
        this.dslRelationMapper = dslRelationMapper;
        this.dslMetricMapper = dslMetricMapper;
        this.dslDimensionMapper = dslDimensionMapper;
        this.dslDimensionValueMapper = dslDimensionValueMapper;
        this.dslMetricDimensionMapper = dslMetricDimensionMapper;
        this.dslFilterMapper = dslFilterMapper;
        this.dslSynonymMapper = dslSynonymMapper;
        this.dslGoldenCaseMapper = dslGoldenCaseMapper;
        this.redisTemplate = redisTemplate;
        this.redisSyncEnabled = redisSyncEnabled && redisTemplate != null;
        this.listenerContainer = initListenerContainer(redisConnectionFactory, this.redisSyncEnabled);
    }

    private RedisMessageListenerContainer initListenerContainer(
            RedisConnectionFactory connectionFactory, boolean enabled) {
        if (!enabled || connectionFactory == null) {
            return null;
        }
        try {
            RedisMessageListenerContainer container = new RedisMessageListenerContainer();
            container.setConnectionFactory(connectionFactory);
            container.addMessageListener(
                    (message, pattern) -> {
                        if (message != null && message.getBody() != null) {
                            onRedisEvictMessage(new String(message.getBody(), StandardCharsets.UTF_8));
                        }
                    },
                    new ChannelTopic(METADATA_EVICT_CHANNEL));
            container.afterPropertiesSet();
            container.start();
            log.info("[Metadata-Sync] Subscribed to Redis Pub/Sub channel {}", METADATA_EVICT_CHANNEL);
            return container;
        } catch (Exception e) {
            log.warn("[Metadata-Sync] Failed to subscribe to Redis channel {}; falling back to local cache eviction: {}",
                    METADATA_EVICT_CHANNEL, e.getMessage());
            return null;
        }
    }

    @PreDestroy
    public void destroy() {
        if (listenerContainer != null) {
            try {
                listenerContainer.stop();
                listenerContainer.destroy();
            } catch (Exception e) {
                log.debug("[Metadata-Sync] Error stopping Redis listener container: {}", e.getMessage());
            }
        }
    }

    public String getNodeId() {
        return nodeId;
    }

    /**
     * Registers a local callback invoked whenever the metadata cache is evicted locally or remotely
     * (e.g. clearing {@code SemanticQueryPipeline}'s compiled DSL cache).
     */
    public void addEvictListener(Runnable listener) {
        if (listener != null) {
            evictListeners.add(listener);
        }
    }

    public void setCacheTtlMs(long cacheTtlMs) {
        this.cacheTtlMs = cacheTtlMs;
        evictLocalCache();
    }

    /**
     * Evicts only this node's in-memory metadata cache and triggers local eviction listeners.
     */
    public void evictLocalCache() {
        cacheVersion.incrementAndGet();
        state = new CacheState(0L);
        for (Runnable listener : evictListeners) {
            try {
                listener.run();
            } catch (Exception e) {
                log.debug("[Metadata-Sync] Evict listener error: {}", e.getMessage());
            }
        }
    }

    @Override
    public void evictCache() {
        evictLocalCache();
        if (redisSyncEnabled) {
            try {
                JSONObject msg = new JSONObject();
                msg.put("nodeId", nodeId);
                msg.put("ts", System.currentTimeMillis());
                redisTemplate.convertAndSend(METADATA_EVICT_CHANNEL, msg.toJSONString());
                log.info("[Metadata-Sync] Broadcast cache eviction to Redis channel {}", METADATA_EVICT_CHANNEL);
            } catch (Exception e) {
                log.warn("[Metadata-Sync] Failed to broadcast eviction to Redis (local cache already evicted): {}",
                        e.getMessage());
            }
        }
    }

    /**
     * Handles an incoming cross-node cache eviction message from Redis Pub/Sub.
     * Ignores self-originated broadcasts to prevent redundant invalidation.
     */
    public void onRedisEvictMessage(String messageBody) {
        if (messageBody == null || messageBody.isBlank()) {
            evictLocalCache();
            return;
        }
        try {
            JSONObject obj = JSON.parseObject(messageBody);
            if (obj != null && nodeId.equals(obj.getString("nodeId"))) {
                return;
            }
        } catch (Exception ignored) {
            // Non-JSON payload still triggers safe local eviction
        }
        log.info("[Metadata-Sync] Received remote cache eviction from Redis channel {}", METADATA_EVICT_CHANNEL);
        evictLocalCache();
    }

    @Override
    public long getCacheVersion() {
        ensureFreshState();
        return cacheVersion.get();
    }

    private CacheState ensureFreshState() {
        long ttl = cacheTtlMs;
        if (ttl <= 0L) {
            return null;
        }
        long now = System.currentTimeMillis();
        CacheState current = state;
        if (current.expireAtMs > now) {
            return current;
        }
        synchronized (this) {
            current = state;
            if (current.expireAtMs > now) {
                return current;
            }
            cacheVersion.incrementAndGet();
            CacheState fresh = new CacheState(now + ttl);
            state = fresh;
            return fresh;
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T cached(CacheState cs, String key, Supplier<T> loader) {
        if (cs == null) {
            return loader.get();
        }
        Object existing = cs.entries.get(key);
        if (existing != null) {
            return existing == NULL_SENTINEL ? null : (T) existing;
        }
        T loaded = loader.get();
        cs.entries.put(key, loaded == null ? NULL_SENTINEL : loaded);
        return loaded;
    }

    private <T> List<T> cachedList(CacheState cs, String key, Supplier<List<T>> loader) {
        List<T> result = cached(cs, key, () -> {
            List<T> raw = loader.get();
            return (raw == null || raw.isEmpty()) ? List.of() : List.copyOf(raw);
        });
        return result == null ? List.of() : result;
    }

    private <T> Map<String, T> cachedIndex(
            CacheState cs,
            String indexKey,
            Supplier<List<T>> allLoader,
            Function<T, String> codeExtractor) {
        return cached(cs, indexKey, () -> {
            List<T> all = allLoader.get();
            if (all == null || all.isEmpty()) {
                return Map.of();
            }
            Map<String, T> map = new LinkedHashMap<>(all.size() * 2);
            for (T item : all) {
                if (item != null) {
                    String code = codeExtractor.apply(item);
                    if (code != null) {
                        map.putIfAbsent(code, item);
                    }
                }
            }
            return Collections.unmodifiableMap(map);
        });
    }

    private <T> List<T> lookupManyFromIndex(List<String> codes, Map<String, T> index) {
        if (codes == null || codes.isEmpty() || index.isEmpty()) {
            return Collections.emptyList();
        }
        List<T> out = new ArrayList<>(codes.size());
        Set<String> seen = new HashSet<>(codes.size() * 2);
        for (String code : codes) {
            if (code != null && seen.add(code)) {
                T found = index.get(code);
                if (found != null) {
                    out.add(found);
                }
            }
        }
        return out;
    }

    @Override
    public List<DslDataSource> getAllEnabledDataSources() {
        return cachedList(ensureFreshState(), "allDataSources", dslDataSourceMapper::selectAllEnabled);
    }

    @Override
    public DslDataSource getDataSourceByCode(String datasourceCode) {
        if (datasourceCode == null || datasourceCode.isBlank()) {
            return null;
        }
        String code = datasourceCode.trim();
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslDataSourceMapper.selectByCode(code);
        }
        return cached(cs, "ds:" + code, () -> dslDataSourceMapper.selectByCode(code));
    }

    @Override
    public DslEntity getEntityByCode(String entityCode) {
        if (entityCode == null || entityCode.isBlank()) {
            return null;
        }
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslEntityMapper.selectByEntityCode(entityCode);
        }
        return entityIndex(cs).get(entityCode);
    }

    @Override
    public List<DslEntity> getEntitiesByCodes(List<String> c) {
        if (c == null || c.isEmpty()) {
            return Collections.emptyList();
        }
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslEntityMapper.selectByEntityCodes(c);
        }
        return lookupManyFromIndex(c, entityIndex(cs));
    }

    @Override
    public List<DslEntity> getAllEntities() {
        return cachedList(ensureFreshState(), "allEntities", dslEntityMapper::selectAll);
    }

    private Map<String, DslEntity> entityIndex(CacheState cs) {
        return cachedIndex(cs, "entityIndex", () -> cachedList(cs, "allEntities", dslEntityMapper::selectAll),
                DslEntity::getEntityCode);
    }

    @Override
    public List<DslAttribute> getAttributesByEntityCode(String entityCode) {
        if (entityCode == null || entityCode.isBlank()) {
            return Collections.emptyList();
        }
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslAttributeMapper.selectByEntityCode(entityCode);
        }
        Map<String, List<DslAttribute>> allAttrMap = cached(cs, "allAttrsByEntity", () -> {
            List<DslEntity> entities = cachedList(cs, "allEntities", dslEntityMapper::selectAll);
            if (entities.isEmpty()) {
                return Map.of();
            }
            List<String> codes = entities.stream()
                    .map(DslEntity::getEntityCode)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            if (codes.isEmpty()) {
                return Map.of();
            }
            List<DslAttribute> allAttrs = dslAttributeMapper.selectByEntityCodes(codes);
            Map<String, List<DslAttribute>> grouped = new HashMap<>(codes.size() * 2);
            for (String code : codes) {
                grouped.put(code, new ArrayList<>());
            }
            if (allAttrs != null) {
                for (DslAttribute attr : allAttrs) {
                    if (attr != null && attr.getEntityCode() != null) {
                        grouped.computeIfAbsent(attr.getEntityCode(), k -> new ArrayList<>()).add(attr);
                    }
                }
            }
            Map<String, List<DslAttribute>> frozen = new HashMap<>(grouped.size() * 2);
            grouped.forEach((k, v) -> frozen.put(k, v.isEmpty() ? List.of() : List.copyOf(v)));
            return Collections.unmodifiableMap(frozen);
        });
        if (allAttrMap != null && allAttrMap.containsKey(entityCode)) {
            return allAttrMap.get(entityCode);
        }
        return cachedList(cs, "attr:" + entityCode, () -> dslAttributeMapper.selectByEntityCode(entityCode));
    }

    @Override
    public List<DslRelation> getAllRelations() {
        return cachedList(ensureFreshState(), "allRelations", dslRelationMapper::selectAll);
    }

    @Override
    public DslMetric getMetricByCode(String metricCode) {
        if (metricCode == null || metricCode.isBlank()) {
            return null;
        }
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslMetricMapper.selectByMetricCode(metricCode);
        }
        return metricIndex(cs).get(metricCode);
    }

    @Override
    public List<DslMetric> getMetricsByCodes(List<String> c) {
        if (c == null || c.isEmpty()) {
            return Collections.emptyList();
        }
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslMetricMapper.selectByMetricCodes(c);
        }
        return lookupManyFromIndex(c, metricIndex(cs));
    }

    @Override
    public List<DslMetric> getAllMetrics() {
        return cachedList(ensureFreshState(), "allMetrics", dslMetricMapper::selectAll);
    }

    private Map<String, DslMetric> metricIndex(CacheState cs) {
        return cachedIndex(cs, "metricIndex", () -> cachedList(cs, "allMetrics", dslMetricMapper::selectAll),
                DslMetric::getMetricCode);
    }

    @Override
    public DslDimension getDimensionByCode(String dimensionCode) {
        if (dimensionCode == null || dimensionCode.isBlank()) {
            return null;
        }
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslDimensionMapper.selectByDimensionCode(dimensionCode);
        }
        return dimensionIndex(cs).get(dimensionCode);
    }

    @Override
    public List<DslDimension> getDimensionsByCodes(List<String> c) {
        if (c == null || c.isEmpty()) {
            return Collections.emptyList();
        }
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslDimensionMapper.selectByDimensionCodes(c);
        }
        return lookupManyFromIndex(c, dimensionIndex(cs));
    }

    @Override
    public List<DslDimension> getAllDimensions() {
        return cachedList(ensureFreshState(), "allDimensions", dslDimensionMapper::selectAll);
    }

    private Map<String, DslDimension> dimensionIndex(CacheState cs) {
        return cachedIndex(cs, "dimensionIndex", () -> cachedList(cs, "allDimensions", dslDimensionMapper::selectAll),
                DslDimension::getDimensionCode);
    }

    @Override
    public List<DslDimensionValue> getDimensionValuesByCodes(List<String> c) {
        if (c == null || c.isEmpty()) {
            return Collections.emptyList();
        }
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslDimensionValueMapper.selectByDimensionCodes(c);
        }
        List<String> missing = null;
        for (String code : c) {
            if (code != null && !cs.dimValuesByDim.containsKey(code)) {
                if (missing == null) {
                    missing = new ArrayList<>();
                }
                missing.add(code);
            }
        }
        if (missing != null && !missing.isEmpty()) {
            List<String> distinctMissing = missing.stream().distinct().toList();
            List<DslDimensionValue> loaded = dslDimensionValueMapper.selectByDimensionCodes(distinctMissing);
            Map<String, List<DslDimensionValue>> grouped = new HashMap<>(distinctMissing.size() * 2);
            for (String code : distinctMissing) {
                grouped.put(code, new ArrayList<>());
            }
            if (loaded != null) {
                for (DslDimensionValue dv : loaded) {
                    if (dv != null && dv.getDimensionCode() != null) {
                        grouped.computeIfAbsent(dv.getDimensionCode(), k -> new ArrayList<>()).add(dv);
                    }
                }
            }
            grouped.forEach((k, v) -> cs.dimValuesByDim.put(k, v.isEmpty() ? List.of() : List.copyOf(v)));
        }
        List<DslDimensionValue> result = new ArrayList<>();
        Set<String> seen = new HashSet<>(c.size() * 2);
        for (String code : c) {
            if (code != null && seen.add(code)) {
                List<DslDimensionValue> vals = cs.dimValuesByDim.get(code);
                if (vals != null && !vals.isEmpty()) {
                    result.addAll(vals);
                }
            }
        }
        return result;
    }

    @Override
    public DslMetricDimension getMetricDimension(String m, String d) {
        if (m == null || m.isBlank() || d == null || d.isBlank()) {
            return null;
        }
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslMetricDimensionMapper.selectByMetricAndDimension(m, d);
        }
        for (DslMetricDimension md : getMetricDimensionsByMetricCode(m)) {
            if (md != null && d.equals(md.getDimensionCode())) {
                return md;
            }
        }
        return null;
    }

    @Override
    public List<DslMetricDimension> getMetricDimensionsByMetricCode(String metricCode) {
        if (metricCode == null || metricCode.isBlank()) {
            return Collections.emptyList();
        }
        return cachedList(ensureFreshState(), "md:" + metricCode,
                () -> dslMetricDimensionMapper.selectByMetricCode(metricCode));
    }

    @Override
    public List<DslFilter> getSystemFilters(String entityCode) {
        if (entityCode == null || entityCode.isBlank()) {
            return Collections.emptyList();
        }
        return cachedList(ensureFreshState(), "sysFilter:" + entityCode,
                () -> dslFilterMapper.selectSystemFiltersByEntityCode(entityCode));
    }

    @Override
    public List<DslFilter> getRowPermissionFilters(String entityCode) {
        if (entityCode == null || entityCode.isBlank()) {
            return Collections.emptyList();
        }
        return cachedList(ensureFreshState(), "rlsFilter:" + entityCode,
                () -> dslFilterMapper.selectRowPermissionFiltersByEntityCode(entityCode));
    }

    @Override
    public List<DslFilter> getAllNamedFilters() {
        return cachedList(ensureFreshState(), "allNamedFilters", dslFilterMapper::selectAllNamedFilters);
    }

    @Override
    public DslFilter getFilterByCode(String filterCode) {
        if (filterCode == null || filterCode.isBlank()) {
            return null;
        }
        String code = filterCode.trim();
        CacheState cs = ensureFreshState();
        if (cs == null) {
            return dslFilterMapper.selectByFilterCode(code);
        }
        return cached(cs, "filter:" + code, () -> dslFilterMapper.selectByFilterCode(code));
    }

    @Override
    public List<DslFilter> searchNamedFiltersByVector(String vectorStr, int limit) {
        return dslFilterMapper.selectNamedFiltersByVector(vectorStr, limit);
    }

    @Override
    public List<DslSynonym> getAllSynonyms() {
        return cachedList(ensureFreshState(), "allSynonyms", dslSynonymMapper::selectAll);
    }

    @Override
    public List<DslSynonym> getSynonymsByText(String text) {
        if (text == null || text.isBlank()) {
            return Collections.emptyList();
        }
        return cachedList(ensureFreshState(), "syn:" + text, () -> dslSynonymMapper.selectBySynonymText(text));
    }

    @Override
    public List<String> searchEntitiesByVector(String v, int l) {
        return dslEntityMapper.selectVectorSearch(v, l);
    }

    @Override
    public List<String> searchMetricsByVector(String v, int l) {
        return dslMetricMapper.selectVectorSearch(v, l);
    }

    @Override
    public List<String> searchDimensionsByVector(String v, int l) {
        return dslDimensionMapper.selectVectorSearch(v, l);
    }

    @Override
    public List<String> searchSynonymsByVector(String v, int l) {
        return dslSynonymMapper.selectVectorSearch(v, l);
    }

    @Override
    public List<DslSynonym> searchSynonymRowsByVector(String v, int l) {
        return dslSynonymMapper.selectVectorSearchRows(v, l);
    }

    @Override
    public List<DslGoldenCase> getAllGoldenCases() {
        return cachedList(ensureFreshState(), "allGoldenCases", dslGoldenCaseMapper::selectAll);
    }

    @Override
    public List<DslGoldenCase> searchGoldenCasesByVector(String v, int l) {
        return dslGoldenCaseMapper.selectVectorSearchRows(v, l);
    }

    private static final class CacheState {
        final long expireAtMs;
        final ConcurrentHashMap<String, Object> entries = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, List<DslDimensionValue>> dimValuesByDim = new ConcurrentHashMap<>();

        CacheState(long expireAtMs) {
            this.expireAtMs = expireAtMs;
        }
    }
}
