package io.opendataagent.semantic.metadata;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Semantic metadata service backed by tiered Caffeine L1 caches with non-blocking
 * Stale-While-Revalidate (SWR) background refresh and per-entity/per-dimension lazy loading.
 * <ul>
 *   <li><b>Hot catalog cache</b>: immutable list + code-index snapshots for entities, metrics,
 *       dimensions, relations, named filters, synonyms, golden cases, and datasources — refreshed
 *       asynchronously on a virtual thread after {@code cacheTtlMs} without blocking readers.</li>
 *   <li><b>Warm lazy caches</b>: per-{@code entityCode} attributes, per-{@code dimensionCode}
 *       enum values, per-{@code metricCode} metric-dimension rules, and per-{@code entityCode}
 *       system/RLS filters — avoiding full-table attribute loads when onboarding hundreds of tables.</li>
 *   <li><b>Immediate invalidation</b>: explicit {@link #evictCache()} synchronously clears all local
 *       caches, notifies local listeners, and optionally broadcasts over Redis Pub/Sub.</li>
 * </ul>
 */
@Slf4j
@Service
public class DslMetaDataServiceImpl implements IDslMetaDataService {

    public static final String METADATA_EVICT_CHANNEL = "data-agent:metadata:evict";

    private static final int CATALOG_CACHE_MAX_SIZE = 512;
    private static final int WARM_CACHE_MAX_SIZE = 2048;
    private static final Object NULL_SENTINEL = new Object();
    private static final ExecutorService REFRESH_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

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
    private volatile long cacheTtlMs = 60_000L;

    private final AtomicLong cacheVersion = new AtomicLong(1L);
    private final AtomicLong evictGeneration = new AtomicLong(1L);
    private final Set<String> inFlightRefresh = ConcurrentHashMap.newKeySet();

    private final Cache<String, TimedEntry> catalogCache = Caffeine.newBuilder()
            .maximumSize(CATALOG_CACHE_MAX_SIZE)
            .recordStats()
            .build();
    private final Cache<String, TimedEntry> attributeCache = Caffeine.newBuilder()
            .maximumSize(WARM_CACHE_MAX_SIZE)
            .recordStats()
            .build();
    private final Cache<String, TimedEntry> dimensionValueCache = Caffeine.newBuilder()
            .maximumSize(WARM_CACHE_MAX_SIZE)
            .recordStats()
            .build();
    private final Cache<String, TimedEntry> metricDimensionCache = Caffeine.newBuilder()
            .maximumSize(WARM_CACHE_MAX_SIZE)
            .recordStats()
            .build();
    private final Cache<String, TimedEntry> entityFilterCache = Caffeine.newBuilder()
            .maximumSize(WARM_CACHE_MAX_SIZE)
            .recordStats()
            .build();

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
     * Evicts only this node's in-memory Caffeine metadata caches and triggers local eviction listeners.
     */
    public void evictLocalCache() {
        evictGeneration.incrementAndGet();
        cacheVersion.incrementAndGet();
        catalogCache.invalidateAll();
        attributeCache.invalidateAll();
        dimensionValueCache.invalidateAll();
        metricDimensionCache.invalidateAll();
        entityFilterCache.invalidateAll();
        inFlightRefresh.clear();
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
        return cacheVersion.get();
    }

    /**
     * Returns live Caffeine cache statistics across hot and warm metadata tiers for observability.
     */
    public Map<String, Object> getCacheStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("cacheVersion", cacheVersion.get());
        stats.put("ttlMs", cacheTtlMs);
        stats.put("catalog", formatStats(catalogCache));
        stats.put("attributes", formatStats(attributeCache));
        stats.put("dimensionValues", formatStats(dimensionValueCache));
        stats.put("metricDimensions", formatStats(metricDimensionCache));
        stats.put("entityFilters", formatStats(entityFilterCache));
        return stats;
    }

    private static Map<String, Object> formatStats(Cache<?, ?> cache) {
        CacheStats s = cache.stats();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("estimatedSize", cache.estimatedSize());
        m.put("hitCount", s.hitCount());
        m.put("missCount", s.missCount());
        m.put("hitRate", Math.round(s.hitRate() * 10000.0) / 10000.0);
        m.put("evictionCount", s.evictionCount());
        return m;
    }

    @SuppressWarnings("unchecked")
    private <T> T cached(
            Cache<String, TimedEntry> cache,
            String refreshKey,
            String key,
            Supplier<T> loader,
            boolean bumpVersionOnRefresh) {
        long ttl = cacheTtlMs;
        if (ttl <= 0L) {
            return loader.get();
        }
        TimedEntry entry = cache.get(key, k -> {
            T val = loader.get();
            return new TimedEntry(val == null ? NULL_SENTINEL : val, System.currentTimeMillis() + ttl);
        });
        if (entry == null) {
            return null;
        }
        if (System.currentTimeMillis() >= entry.refreshAtMs()) {
            triggerAsyncRefresh(cache, refreshKey, key, loader, ttl, bumpVersionOnRefresh);
        }
        return entry.value() == NULL_SENTINEL ? null : (T) entry.value();
    }

    private <T> void triggerAsyncRefresh(
            Cache<String, TimedEntry> cache,
            String refreshKey,
            String key,
            Supplier<T> loader,
            long ttl,
            boolean bumpVersionOnRefresh) {
        if (!inFlightRefresh.add(refreshKey)) {
            return;
        }
        long startGen = evictGeneration.get();
        REFRESH_EXECUTOR.execute(() -> {
            try {
                T fresh = loader.get();
                if (evictGeneration.get() == startGen && cacheTtlMs > 0L) {
                    cache.put(key, new TimedEntry(
                            fresh == null ? NULL_SENTINEL : fresh,
                            System.currentTimeMillis() + ttl));
                    if (bumpVersionOnRefresh) {
                        cacheVersion.incrementAndGet();
                    }
                }
            } catch (Exception e) {
                log.warn("[Metadata-Cache] Background SWR refresh failed for key={}: {}", refreshKey, e.getMessage());
            } finally {
                inFlightRefresh.remove(refreshKey);
            }
        });
    }

    private <T> List<T> cachedCatalogList(String key, Supplier<List<T>> loader) {
        List<T> result = cached(catalogCache, "cat:" + key, key, () -> {
            List<T> raw = loader.get();
            return (raw == null || raw.isEmpty()) ? List.of() : List.copyOf(raw);
        }, true);
        return result == null ? List.of() : result;
    }

    private <T> IndexedCatalog<T> loadIndexedCatalog(
            String key,
            Supplier<List<T>> allLoader,
            Function<T, String> codeExtractor) {
        IndexedCatalog<T> result = cached(catalogCache, "cat:" + key, key, () -> {
            List<T> raw = allLoader.get();
            if (raw == null || raw.isEmpty()) {
                return new IndexedCatalog<>(List.of(), Map.of());
            }
            List<T> items = List.copyOf(raw);
            Map<String, T> byCode = new LinkedHashMap<>(items.size() * 2);
            for (T item : items) {
                if (item != null) {
                    String code = codeExtractor.apply(item);
                    if (code != null) {
                        byCode.putIfAbsent(code, item);
                    }
                }
            }
            return new IndexedCatalog<>(items, Collections.unmodifiableMap(byCode));
        }, true);
        return result == null ? new IndexedCatalog<>(List.of(), Map.of()) : result;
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
        return cachedCatalogList("allDataSources", dslDataSourceMapper::selectAllEnabled);
    }

    @Override
    public DslDataSource getDataSourceByCode(String datasourceCode) {
        if (datasourceCode == null || datasourceCode.isBlank()) {
            return null;
        }
        String code = datasourceCode.trim();
        return cached(catalogCache, "cat:ds:" + code, "ds:" + code,
                () -> dslDataSourceMapper.selectByCode(code), false);
    }

    private IndexedCatalog<DslEntity> entitiesCatalog() {
        return loadIndexedCatalog("entitiesCatalog", dslEntityMapper::selectAll, DslEntity::getEntityCode);
    }

    @Override
    public DslEntity getEntityByCode(String entityCode) {
        if (entityCode == null || entityCode.isBlank()) {
            return null;
        }
        if (cacheTtlMs <= 0L) {
            return dslEntityMapper.selectByEntityCode(entityCode);
        }
        return entitiesCatalog().byCode().get(entityCode);
    }

    @Override
    public List<DslEntity> getEntitiesByCodes(List<String> c) {
        if (c == null || c.isEmpty()) {
            return Collections.emptyList();
        }
        if (cacheTtlMs <= 0L) {
            return dslEntityMapper.selectByEntityCodes(c);
        }
        return lookupManyFromIndex(c, entitiesCatalog().byCode());
    }

    @Override
    public List<DslEntity> getAllEntities() {
        return entitiesCatalog().items();
    }

    /**
     * Lazily loads and caches attributes per {@code entityCode} via Caffeine (bounded to 2048 entities),
     * avoiding full-catalog attribute loads when onboarding hundreds of tables across MES/WMS/QMS.
     */
    @Override
    public List<DslAttribute> getAttributesByEntityCode(String entityCode) {
        if (entityCode == null || entityCode.isBlank()) {
            return Collections.emptyList();
        }
        String code = entityCode.trim();
        if (cacheTtlMs <= 0L) {
            List<DslAttribute> raw = dslAttributeMapper.selectByEntityCode(code);
            return raw == null ? List.of() : raw;
        }
        List<DslAttribute> result = cached(attributeCache, "attr:" + code, code, () -> {
            List<DslAttribute> rows = dslAttributeMapper.selectByEntityCodes(List.of(code));
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<DslAttribute> filtered = new ArrayList<>(rows.size());
            for (DslAttribute attr : rows) {
                if (attr != null && (attr.getEntityCode() == null || code.equals(attr.getEntityCode()))) {
                    filtered.add(attr);
                }
            }
            return filtered.isEmpty() ? List.of() : List.copyOf(filtered);
        }, false);
        return result == null ? List.of() : result;
    }

    @Override
    public List<DslRelation> getAllRelations() {
        return cachedCatalogList("allRelations", dslRelationMapper::selectAll);
    }

    private IndexedCatalog<DslMetric> metricsCatalog() {
        return loadIndexedCatalog("metricsCatalog", dslMetricMapper::selectAll, DslMetric::getMetricCode);
    }

    @Override
    public DslMetric getMetricByCode(String metricCode) {
        if (metricCode == null || metricCode.isBlank()) {
            return null;
        }
        if (cacheTtlMs <= 0L) {
            return dslMetricMapper.selectByMetricCode(metricCode);
        }
        return metricsCatalog().byCode().get(metricCode);
    }

    @Override
    public List<DslMetric> getMetricsByCodes(List<String> c) {
        if (c == null || c.isEmpty()) {
            return Collections.emptyList();
        }
        if (cacheTtlMs <= 0L) {
            return dslMetricMapper.selectByMetricCodes(c);
        }
        return lookupManyFromIndex(c, metricsCatalog().byCode());
    }

    @Override
    public List<DslMetric> getAllMetrics() {
        return metricsCatalog().items();
    }

    private IndexedCatalog<DslDimension> dimensionsCatalog() {
        return loadIndexedCatalog("dimensionsCatalog", dslDimensionMapper::selectAll, DslDimension::getDimensionCode);
    }

    @Override
    public DslDimension getDimensionByCode(String dimensionCode) {
        if (dimensionCode == null || dimensionCode.isBlank()) {
            return null;
        }
        if (cacheTtlMs <= 0L) {
            return dslDimensionMapper.selectByDimensionCode(dimensionCode);
        }
        return dimensionsCatalog().byCode().get(dimensionCode);
    }

    @Override
    public List<DslDimension> getDimensionsByCodes(List<String> c) {
        if (c == null || c.isEmpty()) {
            return Collections.emptyList();
        }
        if (cacheTtlMs <= 0L) {
            return dslDimensionMapper.selectByDimensionCodes(c);
        }
        return lookupManyFromIndex(c, dimensionsCatalog().byCode());
    }

    @Override
    public List<DslDimension> getAllDimensions() {
        return dimensionsCatalog().items();
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<DslDimensionValue> getDimensionValuesByCodes(List<String> c) {
        if (c == null || c.isEmpty()) {
            return Collections.emptyList();
        }
        long ttl = cacheTtlMs;
        if (ttl <= 0L) {
            List<DslDimensionValue> raw = dslDimensionValueMapper.selectByDimensionCodes(c);
            return raw == null ? Collections.emptyList() : raw;
        }
        long now = System.currentTimeMillis();
        List<String> distinctCodes = new ArrayList<>(c.size());
        Set<String> seen = new HashSet<>(c.size() * 2);
        List<String> missing = null;
        List<String> staleCodes = null;
        Map<String, List<DslDimensionValue>> resolved = new HashMap<>(c.size() * 2);

        for (String code : c) {
            if (code == null || !seen.add(code)) {
                continue;
            }
            distinctCodes.add(code);
            TimedEntry entry = dimensionValueCache.getIfPresent(code);
            if (entry != null) {
                resolved.put(code, (List<DslDimensionValue>) entry.value());
                if (now >= entry.refreshAtMs()) {
                    if (staleCodes == null) {
                        staleCodes = new ArrayList<>();
                    }
                    staleCodes.add(code);
                }
            } else {
                if (missing == null) {
                    missing = new ArrayList<>();
                }
                missing.add(code);
            }
        }

        if (staleCodes != null && !staleCodes.isEmpty()) {
            triggerBatchDimensionValuesRefresh(staleCodes, ttl);
        }

        if (missing != null && !missing.isEmpty()) {
            Map<String, List<DslDimensionValue>> loadedMap = fetchDimensionValuesGrouped(missing);
            long refreshAt = System.currentTimeMillis() + ttl;
            loadedMap.forEach((k, v) -> {
                dimensionValueCache.put(k, new TimedEntry(v, refreshAt));
                resolved.put(k, v);
            });
        }

        List<DslDimensionValue> result = new ArrayList<>();
        for (String code : distinctCodes) {
            List<DslDimensionValue> vals = resolved.get(code);
            if (vals != null && !vals.isEmpty()) {
                result.addAll(vals);
            }
        }
        return result;
    }

    private void triggerBatchDimensionValuesRefresh(List<String> staleCodes, long ttl) {
        List<String> toRefresh = new ArrayList<>();
        for (String code : staleCodes) {
            if (inFlightRefresh.add("dv:" + code)) {
                toRefresh.add(code);
            }
        }
        if (toRefresh.isEmpty()) {
            return;
        }
        long startGen = evictGeneration.get();
        REFRESH_EXECUTOR.execute(() -> {
            try {
                Map<String, List<DslDimensionValue>> loaded = fetchDimensionValuesGrouped(toRefresh);
                if (evictGeneration.get() == startGen && cacheTtlMs > 0L) {
                    long refreshAt = System.currentTimeMillis() + ttl;
                    loaded.forEach((k, v) -> dimensionValueCache.put(k, new TimedEntry(v, refreshAt)));
                    cacheVersion.incrementAndGet();
                }
            } catch (Exception e) {
                log.warn("[Metadata-Cache] Background dimension value refresh failed: {}", e.getMessage());
            } finally {
                for (String code : toRefresh) {
                    inFlightRefresh.remove("dv:" + code);
                }
            }
        });
    }

    private Map<String, List<DslDimensionValue>> fetchDimensionValuesGrouped(List<String> codes) {
        List<DslDimensionValue> loaded = dslDimensionValueMapper.selectByDimensionCodes(codes);
        Map<String, List<DslDimensionValue>> grouped = new HashMap<>(codes.size() * 2);
        for (String code : codes) {
            grouped.put(code, new ArrayList<>());
        }
        if (loaded != null) {
            for (DslDimensionValue dv : loaded) {
                if (dv != null && dv.getDimensionCode() != null) {
                    grouped.computeIfAbsent(dv.getDimensionCode(), k -> new ArrayList<>()).add(dv);
                }
            }
        }
        Map<String, List<DslDimensionValue>> frozen = new HashMap<>(grouped.size() * 2);
        grouped.forEach((k, v) -> frozen.put(k, v.isEmpty() ? List.of() : List.copyOf(v)));
        return frozen;
    }

    @Override
    public DslMetricDimension getMetricDimension(String m, String d) {
        if (m == null || m.isBlank() || d == null || d.isBlank()) {
            return null;
        }
        if (cacheTtlMs <= 0L) {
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
        String code = metricCode.trim();
        List<DslMetricDimension> result = cached(metricDimensionCache, "md:" + code, code, () -> {
            List<DslMetricDimension> raw = dslMetricDimensionMapper.selectByMetricCode(code);
            return (raw == null || raw.isEmpty()) ? List.of() : List.copyOf(raw);
        }, false);
        return result == null ? List.of() : result;
    }

    @Override
    public List<DslFilter> getSystemFilters(String entityCode) {
        if (entityCode == null || entityCode.isBlank()) {
            return Collections.emptyList();
        }
        String code = entityCode.trim();
        String key = "sys:" + code;
        List<DslFilter> result = cached(entityFilterCache, "flt:" + key, key, () -> {
            List<DslFilter> raw = dslFilterMapper.selectSystemFiltersByEntityCode(code);
            return (raw == null || raw.isEmpty()) ? List.of() : List.copyOf(raw);
        }, false);
        return result == null ? List.of() : result;
    }

    @Override
    public List<DslFilter> getRowPermissionFilters(String entityCode) {
        if (entityCode == null || entityCode.isBlank()) {
            return Collections.emptyList();
        }
        String code = entityCode.trim();
        String key = "rls:" + code;
        List<DslFilter> result = cached(entityFilterCache, "flt:" + key, key, () -> {
            List<DslFilter> raw = dslFilterMapper.selectRowPermissionFiltersByEntityCode(code);
            return (raw == null || raw.isEmpty()) ? List.of() : List.copyOf(raw);
        }, false);
        return result == null ? List.of() : result;
    }

    @Override
    public List<DslFilter> getAllNamedFilters() {
        return cachedCatalogList("allNamedFilters", dslFilterMapper::selectAllNamedFilters);
    }

    @Override
    public DslFilter getFilterByCode(String filterCode) {
        if (filterCode == null || filterCode.isBlank()) {
            return null;
        }
        String code = filterCode.trim();
        return cached(catalogCache, "cat:filter:" + code, "filter:" + code,
                () -> dslFilterMapper.selectByFilterCode(code), false);
    }

    @Override
    public List<DslFilter> searchNamedFiltersByVector(String vectorStr, int limit) {
        return dslFilterMapper.selectNamedFiltersByVector(vectorStr, limit);
    }

    @Override
    public List<DslSynonym> getAllSynonyms() {
        return cachedCatalogList("allSynonyms", dslSynonymMapper::selectAll);
    }

    @Override
    public List<DslSynonym> getSynonymsByText(String text) {
        if (text == null || text.isBlank()) {
            return Collections.emptyList();
        }
        List<DslSynonym> result = cached(catalogCache, "cat:syn:" + text, "syn:" + text, () -> {
            List<DslSynonym> raw = dslSynonymMapper.selectBySynonymText(text);
            return (raw == null || raw.isEmpty()) ? List.of() : List.copyOf(raw);
        }, false);
        return result == null ? List.of() : result;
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
        return cachedCatalogList("allGoldenCases", dslGoldenCaseMapper::selectAll);
    }

    @Override
    public List<DslGoldenCase> searchGoldenCasesByVector(String v, int l) {
        return dslGoldenCaseMapper.selectVectorSearchRows(v, l);
    }

    private record TimedEntry(Object value, long refreshAtMs) {
    }

    private record IndexedCatalog<T>(List<T> items, Map<String, T> byCode) {
    }
}
