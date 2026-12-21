package io.opendataagent.memory.impl;

import io.opendataagent.config.MemoryProperties;
import io.opendataagent.memory.SessionSnapshotStore;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Zero-Redis standalone in-memory {@link SessionSnapshotStore} maintaining a bounded
 * per-session semantic snapshot stack (default 3 turns) with TTL expiration and LRU eviction.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "data-agent.memory.store", havingValue = "memory", matchIfMissing = true)
public class InMemorySessionSnapshotStore implements SessionSnapshotStore {

    private static final int MAX_SESSIONS = 1024;

    private final MemoryProperties memoryProperties;
    private final Map<String, SnapshotEntry> snapshots = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SnapshotEntry> eldest) {
                    return size() > MAX_SESSIONS;
                }
            });

    public InMemorySessionSnapshotStore(MemoryProperties memoryProperties) {
        this.memoryProperties = memoryProperties != null ? memoryProperties : new MemoryProperties();
    }

    @Override
    public SemanticSessionSnapshot get(String sessionId) {
        List<SemanticSessionSnapshot> history = getHistory(sessionId);
        return history.isEmpty() ? null : history.get(history.size() - 1);
    }

    @Override
    public List<SemanticSessionSnapshot> getHistory(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        String sid = sessionId.trim();
        SnapshotEntry entry = snapshots.get(sid);
        if (entry == null) {
            return List.of();
        }
        if (entry.isExpired()) {
            snapshots.remove(sid);
            return List.of();
        }
        return List.copyOf(entry.history());
    }

    @Override
    public void putSnapshot(String sessionId, SemanticSessionSnapshot snapshot) {
        if (sessionId == null || sessionId.isBlank() || snapshot == null) {
            return;
        }
        String sid = sessionId.trim();
        synchronized (snapshots) {
            List<SemanticSessionSnapshot> history = new ArrayList<>(getHistory(sid));
            if (!history.isEmpty() && isSameTurn(history.get(history.size() - 1), snapshot)) {
                history.set(history.size() - 1, snapshot);
            } else {
                history.add(snapshot);
            }
            int maxTurns = resolveMaxTurns();
            if (history.size() > maxTurns) {
                history = new ArrayList<>(history.subList(history.size() - maxTurns, history.size()));
            }
            snapshots.put(sid, new SnapshotEntry(List.copyOf(history), expireAtMs()));
            log.debug("[MemoryStore] 快照栈写入内存 sessionId={}, size={}, question={}",
                    sid, history.size(), snapshot.getQuestion());
        }
    }

    @Override
    public void delete(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        snapshots.remove(sessionId.trim());
    }

    private static boolean isSameTurn(SemanticSessionSnapshot prev, SemanticSessionSnapshot next) {
        if (prev == null || next == null) {
            return false;
        }
        return Objects.equals(prev.getEffectiveQuestion(), next.getEffectiveQuestion())
                && Objects.equals(prev.getDsl(), next.getDsl());
    }

    private int resolveMaxTurns() {
        int configured = memoryProperties.getSnapshotMaxTurns();
        return configured > 0 ? Math.min(configured, 10) : 3;
    }

    private long expireAtMs() {
        Duration ttl = memoryProperties.getSessionTtl();
        long ttlMs = (ttl == null || ttl.isZero() || ttl.isNegative())
                ? Duration.ofHours(24).toMillis()
                : ttl.toMillis();
        return System.currentTimeMillis() + ttlMs;
    }

    private record SnapshotEntry(List<SemanticSessionSnapshot> history, long expireAtMs) {
        boolean isExpired() {
            return System.currentTimeMillis() > expireAtMs;
        }
    }
}
