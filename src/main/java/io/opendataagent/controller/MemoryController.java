package io.opendataagent.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.opendataagent.agent.A2aHostAgentFactory;
import io.opendataagent.mapper.memory.MemorySessionArchiveMapper;
import io.opendataagent.mapper.memory.MemorySessionSummaryMapper;
import io.opendataagent.mapper.memory.MemoryUserProfileMapper;
import io.opendataagent.memory.MemoryProfileService;
import io.opendataagent.memory.SessionSnapshotStore;
import io.opendataagent.memory.impl.SpringRedisAgentStateStore;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import io.opendataagent.model.entity.memory.MemorySessionArchive;
import io.opendataagent.model.entity.memory.MemorySessionSummary;
import io.opendataagent.model.entity.memory.MemoryUserProfile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Inspection and reset endpoints for tiered Redis + PostgreSQL session memory.
 */
@RestController
@RequestMapping("/api/v1/memory")
public class MemoryController {

    private static final int RECENT_TURNS_LIMIT = 50;

    private final SessionSnapshotStore snapshotStore;
    private final MemorySessionArchiveMapper archiveMapper;
    private final MemorySessionSummaryMapper summaryMapper;
    private final MemoryUserProfileMapper profileMapper;
    private final SpringRedisAgentStateStore stateStore;
    private final MemoryProfileService memoryProfileService;

    public MemoryController(SessionSnapshotStore snapshotStore,
                            MemorySessionArchiveMapper archiveMapper,
                            MemorySessionSummaryMapper summaryMapper,
                            MemoryUserProfileMapper profileMapper,
                            SpringRedisAgentStateStore stateStore,
                            MemoryProfileService memoryProfileService) {
        this.snapshotStore = snapshotStore;
        this.archiveMapper = archiveMapper;
        this.summaryMapper = summaryMapper;
        this.profileMapper = profileMapper;
        this.stateStore = stateStore;
        this.memoryProfileService = memoryProfileService;
    }

    @GetMapping(value = "/session/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> sessionMemory(@PathVariable String sessionId) {
        MemorySessionSummary summary = summaryMapper.selectOne(
                new LambdaQueryWrapper<MemorySessionSummary>()
                        .eq(MemorySessionSummary::getSessionId, sessionId));
        List<MemorySessionArchive> recentTurns = archiveMapper.selectList(
                new LambdaQueryWrapper<MemorySessionArchive>()
                        .eq(MemorySessionArchive::getSessionId, sessionId)
                        .orderByDesc(MemorySessionArchive::getCreatedAt)
                        .last("LIMIT " + RECENT_TURNS_LIMIT));

        Map<String, Object> stateCounts = new LinkedHashMap<>();
        stateCounts.put(A2aHostAgentFactory.AGENT_NAME,
                stateStore.getContextMessageCount(sessionId, A2aHostAgentFactory.AGENT_NAME));

        List<SemanticSessionSnapshot> snapshots = snapshotStore.getHistory(sessionId);
        SemanticSessionSnapshot latestSnapshot = snapshots.isEmpty()
                ? null : snapshots.get(snapshots.size() - 1);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", sessionId);
        result.put("stateMessageCount", stateCounts);
        result.put("snapshot", latestSnapshot);
        result.put("snapshots", snapshots);
        result.put("recentTurns", recentTurns);
        result.put("summary", summary);
        return result;
    }

    /**
     * Clear short-term Redis conversation state and semantic snapshot stack for a session.
     */
    @DeleteMapping(value = "/session/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> resetSessionMemory(@PathVariable String sessionId) {
        stateStore.forAgent(A2aHostAgentFactory.AGENT_NAME).delete(null, sessionId);
        snapshotStore.delete(sessionId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("sessionId", sessionId);
        result.put("cleared", List.of("redis_agent_state", "redis_snapshot_stack"));
        return result;
    }

    @GetMapping(value = "/user/{userId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> userMemory(@PathVariable String userId) {
        MemoryUserProfile profile = profileMapper.selectById(userId);
        List<MemorySessionSummary> summaries = summaryMapper.selectRecentByUserId(userId, 20);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("userId", userId);
        result.put("profile", profile);
        result.put("summaries", summaries);
        return result;
    }

    /**
     * Clear long-term profile and session summaries for a user (forget / reset).
     */
    @DeleteMapping(value = "/user/{userId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> resetUserMemory(@PathVariable String userId) {
        int deletedProfile = profileMapper.deleteById(userId);
        int deletedSummaries = summaryMapper.delete(
                new LambdaQueryWrapper<MemorySessionSummary>()
                        .eq(MemorySessionSummary::getUserId, userId));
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
