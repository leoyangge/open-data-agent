package io.opendataagent.service;

import io.opendataagent.agent.DataAgentFactory;
import io.opendataagent.mapper.memory.MemorySessionArchiveMapper;
import io.opendataagent.mapper.memory.MemorySessionSummaryMapper;
import io.opendataagent.mapper.memory.MemoryUserProfileMapper;
import io.opendataagent.memory.ManagedAgentStateStore;
import io.opendataagent.memory.MemoryProfileService;
import io.opendataagent.memory.SessionSnapshotStore;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import io.opendataagent.model.entity.memory.MemorySessionArchive;
import io.opendataagent.model.entity.memory.MemorySessionSummary;
import io.opendataagent.model.entity.memory.MemoryUserProfile;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Service layer for inspecting and resetting tiered Redis + PostgreSQL session &amp; user memory.
 * Uses explicit PostgreSQL Mapper XML queries instead of {@code LambdaQueryWrapper}.
 */
@Service
public class MemoryManagementService {

    private static final int RECENT_TURNS_LIMIT = 50;
    private static final int USER_SUMMARIES_LIMIT = 20;

    private final SessionSnapshotStore snapshotStore;
    private final MemorySessionArchiveMapper archiveMapper;
    private final MemorySessionSummaryMapper summaryMapper;
    private final MemoryUserProfileMapper profileMapper;
    private final ManagedAgentStateStore stateStore;
    private final MemoryProfileService memoryProfileService;

    @Autowired
    public MemoryManagementService(
            SessionSnapshotStore snapshotStore,
            MemorySessionArchiveMapper archiveMapper,
            MemorySessionSummaryMapper summaryMapper,
            MemoryUserProfileMapper profileMapper,
            ManagedAgentStateStore stateStore,
            @Autowired(required = false) MemoryProfileService memoryProfileService) {
        this.snapshotStore = snapshotStore;
        this.archiveMapper = archiveMapper;
        this.summaryMapper = summaryMapper;
        this.profileMapper = profileMapper;
        this.stateStore = stateStore;
        this.memoryProfileService = memoryProfileService;
    }

    public Map<String, Object> getSessionMemory(String sessionId) {
        MemorySessionSummary summary = summaryMapper.selectBySessionId(sessionId);
        List<MemorySessionArchive> recentTurns =
                archiveMapper.selectRecentBySessionId(sessionId, RECENT_TURNS_LIMIT);

        Map<String, Object> stateCounts = new LinkedHashMap<>();
        stateCounts.put(DataAgentFactory.AGENT_NAME,
                stateStore.getContextMessageCount(sessionId, DataAgentFactory.AGENT_NAME));

        List<SemanticSessionSnapshot> snapshots = snapshotStore.getHistory(sessionId);
        SemanticSessionSnapshot latestSnapshot = snapshots.isEmpty()
                ? null : snapshots.get(snapshots.size() - 1);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", sessionId);
        result.put("storeMode", resolveStoreMode());
        result.put("stateMessageCount", stateCounts);
        result.put("snapshot", latestSnapshot);
        result.put("snapshots", snapshots);
        result.put("recentTurns", recentTurns);
        result.put("summary", summary);
        return result;
    }

    public Map<String, Object> resetSessionMemory(String sessionId) {
        stateStore.forAgent(DataAgentFactory.AGENT_NAME).delete(null, sessionId);
        snapshotStore.delete(sessionId);
        String mode = resolveStoreMode();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("sessionId", sessionId);
        result.put("storeMode", mode);
        result.put("cleared", "memory".equals(mode)
                ? List.of("memory_agent_state", "memory_snapshot_stack")
                : List.of("redis_agent_state", "redis_snapshot_stack"));
        return result;
    }

    private String resolveStoreMode() {
        String mode = stateStore != null ? stateStore.storeMode() : null;
        return (mode == null || mode.isBlank()) ? "redis" : mode;
    }

    public Map<String, Object> getUserMemory(String userId) {
        MemoryUserProfile profile = profileMapper.selectByUserId(userId);
        List<MemorySessionSummary> summaries = summaryMapper.selectRecentByUserId(userId, USER_SUMMARIES_LIMIT);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("userId", userId);
        result.put("profile", profile);
        result.put("summaries", summaries);
        return result;
    }

    public Map<String, Object> resetUserMemory(String userId) {
        int deletedProfile = profileMapper.deleteByUserId(userId);
        int deletedSummaries = summaryMapper.deleteByUserId(userId);
        if (memoryProfileService != null) {
            memoryProfileService.evictUser(userId);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("userId", userId);
        result.put("deletedProfile", deletedProfile);
        result.put("deletedSummaries", deletedSummaries);
        return result;
    }
}
