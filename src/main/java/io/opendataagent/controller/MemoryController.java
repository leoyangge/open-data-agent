package io.opendataagent.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.opendataagent.agent.A2aHostAgentFactory;
import io.opendataagent.mapper.memory.MemorySessionArchiveMapper;
import io.opendataagent.mapper.memory.MemorySessionSummaryMapper;
import io.opendataagent.mapper.memory.MemoryUserProfileMapper;
import io.opendataagent.memory.SessionSnapshotStore;
import io.opendataagent.memory.impl.SpringRedisAgentStateStore;
import io.opendataagent.model.entity.memory.MemorySessionArchive;
import io.opendataagent.model.entity.memory.MemorySessionSummary;
import io.opendataagent.model.entity.memory.MemoryUserProfile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only inspection endpoints for tiered Redis + PostgreSQL session memory.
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

    public MemoryController(SessionSnapshotStore snapshotStore,
                            MemorySessionArchiveMapper archiveMapper,
                            MemorySessionSummaryMapper summaryMapper,
                            MemoryUserProfileMapper profileMapper,
                            SpringRedisAgentStateStore stateStore) {
        this.snapshotStore = snapshotStore;
        this.archiveMapper = archiveMapper;
        this.summaryMapper = summaryMapper;
        this.profileMapper = profileMapper;
        this.stateStore = stateStore;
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

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", sessionId);
        result.put("stateMessageCount", stateCounts);
        result.put("snapshot", snapshotStore.get(sessionId));
        result.put("recentTurns", recentTurns);
        result.put("summary", summary);
        return result;
    }

    @GetMapping(value = "/user/{userId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> userMemory(@PathVariable String userId) {
        MemoryUserProfile profile = profileMapper.selectById(userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("userId", userId);
        result.put("profile", profile);
        return result;
    }
}
