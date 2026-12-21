package io.opendataagent.memory.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.memory.SessionSnapshotStore;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
    private final Cache<String, List<SemanticSessionSnapshot>> snapshots;

    public InMemorySessionSnapshotStore(MemoryProperties memoryProperties) {
        this.memoryProperties = memoryProperties != null ? memoryProperties : new MemoryProperties();
        this.snapshots = Caffeine.newBuilder()
                .maximumSize(MAX_SESSIONS)
                .expireAfterWrite(resolveSessionTtl(this.memoryProperties))
                .recordStats()
                .build();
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
        List<SemanticSessionSnapshot> history = snapshots.getIfPresent(sessionId.trim());
        return history == null ? List.of() : history;
    }

    @Override
    public void putSnapshot(String sessionId, SemanticSessionSnapshot snapshot) {
        if (sessionId == null || sessionId.isBlank() || snapshot == null) {
            return;
        }
        String sid = sessionId.trim();
        int maxTurns = resolveMaxTurns();
        List<SemanticSessionSnapshot> updated = snapshots.asMap().compute(sid, (k, existing) -> {
            List<SemanticSessionSnapshot> history = existing == null
                    ? new ArrayList<>()
                    : new ArrayList<>(existing);
            if (!history.isEmpty() && isSameTurn(history.get(history.size() - 1), snapshot)) {
                history.set(history.size() - 1, snapshot);
            } else {
                history.add(snapshot);
            }
            if (history.size() > maxTurns) {
                history = new ArrayList<>(history.subList(history.size() - maxTurns, history.size()));
            }
            return List.copyOf(history);
        });
        log.debug("[MemoryStore] 快照栈写入 Caffeine 内存 sessionId={}, size={}, question={}",
                sid, updated != null ? updated.size() : 0, snapshot.getQuestion());
    }

    @Override
    public void delete(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        snapshots.invalidate(sessionId.trim());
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

    private static Duration resolveSessionTtl(MemoryProperties props) {
        Duration ttl = props.getSessionTtl();
        return (ttl == null || ttl.isZero() || ttl.isNegative()) ? Duration.ofHours(24) : ttl;
    }
}
