package io.opendataagent.memory.impl;

import com.alibaba.fastjson2.JSON;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.util.JsonUtils;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.memory.ManagedAgentStateStore;
import io.opendataagent.memory.MemorySummaryJob;
import io.opendataagent.memory.UserKeyResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Zero-Redis standalone in-memory {@link ManagedAgentStateStore} with TTL expiration,
 * bounded LRU capacity, agent-name namespacing, and sliding-window turn truncation.
 * <p>
 * Active by default ({@code data-agent.memory.store=memory}) so single-node deployments
 * and open-source quickstarts run full multi-turn conversations with PostgreSQL only.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "data-agent.memory.store", havingValue = "memory", matchIfMissing = true)
public class InMemoryAgentStateStore implements ManagedAgentStateStore {

    private static final int MAX_ENTRIES = 2048;

    private final MemoryProperties memoryProperties;
    private final MemorySummaryJob summaryJob;
    private final UserKeyResolver userKeyResolver;

    private final Map<String, CacheEntry> stateStore = Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    private final Map<String, CacheEntry> listStore = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    public InMemoryAgentStateStore(MemoryProperties memoryProperties) {
        this(memoryProperties, null, new UserKeyResolver());
    }

    @Autowired
    public InMemoryAgentStateStore(
            MemoryProperties memoryProperties,
            @Autowired(required = false) MemorySummaryJob summaryJob,
            @Autowired(required = false) UserKeyResolver userKeyResolver) {
        this.memoryProperties = memoryProperties != null ? memoryProperties : new MemoryProperties();
        this.summaryJob = summaryJob;
        this.userKeyResolver = userKeyResolver != null ? userKeyResolver : new UserKeyResolver();
        log.info("[MemoryStateStore] Active backend: in-memory (standalone zero-Redis mode)");
    }

    @Override
    public String storeMode() {
        return "memory";
    }

    @Override
    public void save(String userId, String sessionId, String stateKey, State state) {
        if (sessionId == null || sessionId.isBlank()
                || stateKey == null || stateKey.isBlank()
                || state == null) {
            return;
        }
        String sid = sessionId.trim();
        String key = stateKey.trim();

        if (state instanceof AgentState agentState) {
            evictOverflowMessagesIfNeeded(userId, sid, agentState);
        }

        try {
            String json = JsonUtils.getJsonCodec().toJson(state);
            stateStore.put(composeKey(sid, key), new CacheEntry(json, expireAtMs()));
        } catch (Exception e) {
            log.warn("[InMemoryStateStore] 保存状态失败: sessionId={}, stateKey={}, error={}",
                    sid, key, e.getMessage());
        }
    }

    @Override
    public void save(String userId, String sessionId, String stateKey, List<? extends State> states) {
        if (sessionId == null || sessionId.isBlank()
                || stateKey == null || stateKey.isBlank()
                || states == null) {
            return;
        }
        String sid = sessionId.trim();
        String key = stateKey.trim();
        try {
            List<String> serializedItems = new ArrayList<>(states.size());
            for (State item : states) {
                if (item != null) {
                    serializedItems.add(JsonUtils.getJsonCodec().toJson(item));
                }
            }
            listStore.put(composeKey(sid, key), new CacheEntry(JSON.toJSONString(serializedItems), expireAtMs()));
        } catch (Exception e) {
            log.warn("[InMemoryStateStore] 保存列表状态失败: sessionId={}, stateKey={}, error={}",
                    sid, key, e.getMessage());
        }
    }

    @Override
    public <T extends State> Optional<T> get(
            String userId, String sessionId, String stateKey, Class<T> type) {
        if (sessionId == null || sessionId.isBlank()
                || stateKey == null || stateKey.isBlank()
                || type == null) {
            return Optional.empty();
        }
        String sid = sessionId.trim();
        String key = stateKey.trim();
        String composed = composeKey(sid, key);
        CacheEntry entry = stateStore.get(composed);
        if (entry == null || entry.isExpired()) {
            if (entry != null) {
                stateStore.remove(composed);
            }
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(JsonUtils.getJsonCodec().fromJson(entry.json(), type));
        } catch (Exception e) {
            log.warn("[InMemoryStateStore] 读取状态失败: sessionId={}, stateKey={}, error={}",
                    sid, key, e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public <T extends State> List<T> getList(
            String userId, String sessionId, String stateKey, Class<T> type) {
        if (sessionId == null || sessionId.isBlank()
                || stateKey == null || stateKey.isBlank()
                || type == null) {
            return List.of();
        }
        String sid = sessionId.trim();
        String key = stateKey.trim();
        String composed = composeKey(sid, key);
        CacheEntry entry = listStore.get(composed);
        if (entry == null || entry.isExpired()) {
            if (entry != null) {
                listStore.remove(composed);
            }
            return List.of();
        }
        try {
            List<String> items = JSON.parseArray(entry.json(), String.class);
            if (items == null || items.isEmpty()) {
                return List.of();
            }
            List<T> result = new ArrayList<>(items.size());
            for (String itemJson : items) {
                if (itemJson != null && !itemJson.isBlank()) {
                    T decoded = JsonUtils.getJsonCodec().fromJson(itemJson, type);
                    if (decoded != null) {
                        result.add(decoded);
                    }
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("[InMemoryStateStore] 读取列表状态失败: sessionId={}, stateKey={}, error={}",
                    sid, key, e.getMessage());
            return List.of();
        }
    }

    @Override
    public boolean exists(String userId, String sessionId) {
        return existsKey(sessionId, DEFAULT_AGENT_STATE_KEY);
    }

    @Override
    public void delete(String userId, String sessionId) {
        delete(userId, sessionId, DEFAULT_AGENT_STATE_KEY);
    }

    @Override
    public void delete(String userId, String sessionId, String stateKey) {
        if (sessionId == null || sessionId.isBlank()
                || stateKey == null || stateKey.isBlank()) {
            return;
        }
        String composed = composeKey(sessionId.trim(), stateKey.trim());
        stateStore.remove(composed);
        listStore.remove(composed);
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        return Set.of();
    }

    @Override
    public AgentStateStore forAgent(String agentName) {
        if (agentName == null || agentName.isBlank()) {
            throw new IllegalArgumentException("agentName 不能为空");
        }
        return new NamespacedView(agentName.trim());
    }

    @Override
    public int getContextMessageCount(String sessionId, String agentName) {
        return get(null, sessionId, agentName + ":" + DEFAULT_AGENT_STATE_KEY, AgentState.class)
                .map(AgentState::getContext)
                .filter(Objects::nonNull)
                .map(List::size)
                .orElse(0);
    }

    private boolean existsKey(String sessionId, String stateKey) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String composed = composeKey(sessionId.trim(), stateKey);
        CacheEntry entry = stateStore.get(composed);
        if (entry == null) {
            return false;
        }
        if (entry.isExpired()) {
            stateStore.remove(composed);
            return false;
        }
        return true;
    }

    private void evictOverflowMessagesIfNeeded(String userId, String sessionId, AgentState agentState) {
        int maxMessages = memoryProperties.getMaxStateMessages();
        if (maxMessages <= 0) {
            return;
        }
        List<Msg> context = agentState.contextMutable();
        if (context == null || context.size() <= maxMessages) {
            return;
        }

        int removeFrom = (context.get(0) != null && context.get(0).getRole() == MsgRole.SYSTEM)
                ? 1 : 0;
        int startSearch = Math.max(removeFrom, context.size() - maxMessages);

        int cutIdx = -1;
        for (int i = startSearch; i < context.size(); i++) {
            if (isUserTurnStart(context.get(i))) {
                cutIdx = i;
                break;
            }
        }
        if (cutIdx <= removeFrom) {
            for (int i = startSearch - 1; i > removeFrom; i--) {
                if (isUserTurnStart(context.get(i))) {
                    cutIdx = i;
                    break;
                }
            }
        }

        if (cutIdx > removeFrom) {
            int evicted = cutIdx - removeFrom;
            context.subList(removeFrom, cutIdx).clear();
            log.info("[InMemoryStateStore] 滑动窗口截断 sessionId={}, evicted={}, remaining={}",
                    sessionId, evicted, context.size());
            if (summaryJob != null) {
                try {
                    String resolvedUid = userKeyResolver.resolve(
                            sessionId,
                            (userId != null && !userId.isBlank()) ? userId : agentState.getUserId());
                    summaryJob.summarizeSessionAsync(sessionId, resolvedUid);
                } catch (Exception e) {
                    log.warn("[InMemoryStateStore] 触发窗口溢出异步摘要失败: sessionId={}, error={}",
                            sessionId, e.getMessage());
                }
            }
        }
    }

    private boolean isUserTurnStart(Msg msg) {
        if (msg == null || msg.getRole() != MsgRole.USER) {
            return false;
        }
        return msg.getMetadata() == null
                || !msg.getMetadata().containsKey(Msg.METADATA_CONFIRM_RESULTS);
    }

    private String composeKey(String sessionId, String stateKey) {
        return sessionId + "|" + stateKey;
    }

    private long expireAtMs() {
        Duration ttl = memoryProperties.getSessionTtl();
        long ttlMs = (ttl == null || ttl.isZero() || ttl.isNegative())
                ? Duration.ofHours(24).toMillis()
                : ttl.toMillis();
        return System.currentTimeMillis() + ttlMs;
    }

    private record CacheEntry(String json, long expireAtMs) {
        boolean isExpired() {
            return System.currentTimeMillis() > expireAtMs;
        }
    }

    private final class NamespacedView implements AgentStateStore {

        private final String namespace;

        private NamespacedView(String namespace) {
            this.namespace = namespace;
        }

        private String ns(String stateKey) {
            return namespace + ":" + (stateKey == null ? "" : stateKey.trim());
        }

        @Override
        public void save(String userId, String sessionId, String stateKey, State state) {
            InMemoryAgentStateStore.this.save(userId, sessionId, ns(stateKey), state);
        }

        @Override
        public void save(String userId, String sessionId, String stateKey, List<? extends State> states) {
            InMemoryAgentStateStore.this.save(userId, sessionId, ns(stateKey), states);
        }

        @Override
        public <T extends State> Optional<T> get(
                String userId, String sessionId, String stateKey, Class<T> type) {
            return InMemoryAgentStateStore.this.get(userId, sessionId, ns(stateKey), type);
        }

        @Override
        public <T extends State> List<T> getList(
                String userId, String sessionId, String stateKey, Class<T> type) {
            return InMemoryAgentStateStore.this.getList(userId, sessionId, ns(stateKey), type);
        }

        @Override
        public boolean exists(String userId, String sessionId) {
            return InMemoryAgentStateStore.this.existsKey(sessionId, ns(DEFAULT_AGENT_STATE_KEY));
        }

        @Override
        public void delete(String userId, String sessionId) {
            InMemoryAgentStateStore.this.delete(userId, sessionId, ns(DEFAULT_AGENT_STATE_KEY));
        }

        @Override
        public void delete(String userId, String sessionId, String stateKey) {
            InMemoryAgentStateStore.this.delete(userId, sessionId, ns(stateKey));
        }

        @Override
        public Set<String> listSessionIds(String userId) {
            return Set.of();
        }
    }
}
