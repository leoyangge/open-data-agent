package io.opendataagent.memory;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.agent.DataAgentModelRouter;
import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.mapper.memory.MemorySessionArchiveMapper;
import io.opendataagent.mapper.memory.MemorySessionSummaryMapper;
import io.opendataagent.model.entity.memory.MemorySessionArchive;
import io.opendataagent.model.entity.memory.MemorySessionSummary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话摘要与归档生命周期治理任务：
 * <ol>
 *   <li>定时扫描：末轮闲置超阈值且存在新增轮次的会话（{@link #summarizeIdleSessions()}）；</li>
 *   <li>窗口溢出即时异步触发：Redis {@code AgentState} 发生滑动窗口截断时立即压缩（{@link #summarizeSessionAsync}）；</li>
 *   <li>归档过期清理：按 {@code memory.longterm.archive-retention-days} 清理已摘要的过期流水（{@link #cleanupExpiredArchives()}）。</li>
 * </ol>
 * <ul>
 *   <li>分布式防重：经 {@link MemoryJobLock} 防止多副本重复烧 LLM Token；</li>
 *   <li>安全红线：摘要 Prompt 严禁写入具体敏感业务数值，防权限变更后跨会话泄数；</li>
 *   <li>摘要向量：upsert 后异步/尽力回填 {@code summary_embedding}，供跨会话语义混合召回。</li>
 * </ul>
 */
@Slf4j
@Component
public class MemorySummaryJob {

    private final MemorySessionArchiveMapper archiveMapper;
    private final MemorySessionSummaryMapper summaryMapper;
    private final DataAgentModelRouter modelRouter;
    private final MemoryProperties memoryProperties;
    private final MemoryJobLock jobLock;
    private final EmbeddingClient embeddingClient;

    public MemorySummaryJob(
            MemorySessionArchiveMapper archiveMapper,
            MemorySessionSummaryMapper summaryMapper,
            DataAgentModelRouter modelRouter,
            MemoryProperties memoryProperties) {
        this(archiveMapper, summaryMapper, modelRouter, memoryProperties, new MemoryJobLock(), null);
    }

    @Autowired
    public MemorySummaryJob(
            MemorySessionArchiveMapper archiveMapper,
            MemorySessionSummaryMapper summaryMapper,
            DataAgentModelRouter modelRouter,
            MemoryProperties memoryProperties,
            MemoryJobLock jobLock,
            @Autowired(required = false) EmbeddingClient embeddingClient) {
        this.archiveMapper = archiveMapper;
        this.summaryMapper = summaryMapper;
        this.modelRouter = modelRouter;
        this.memoryProperties = memoryProperties != null ? memoryProperties : new MemoryProperties();
        this.jobLock = jobLock != null ? jobLock : new MemoryJobLock();
        this.embeddingClient = embeddingClient;
    }

    @Scheduled(fixedDelayString =
            "${memory.longterm.summary.scan-fixed-delay-ms:600000}")
    public void summarizeIdleSessions() {
        if (!memoryProperties.getLongterm().isJobsEnabled()) {
            return;
        }
        int idleMinutes = memoryProperties.getLongterm().getSummary().getIdleMinutes();
        List<Map<String, Object>> candidates;
        try {
            candidates = archiveMapper.findFinishedSessions(idleMinutes);
        } catch (Exception e) {
            log.warn("[MemorySummary] 候选查询失败: {}", e.getMessage());
            return;
        }
        if (candidates == null || candidates.isEmpty()) {
            return;
        }
        log.info("━━━ [MemorySummary] 待摘要会话 {} 个（idle>{}min）━━━",
                candidates.size(), idleMinutes);
        Duration lockTtl = Duration.ofSeconds(
                Math.max(30L, memoryProperties.getLongterm().getSummary().getLockTtlSeconds()));
        for (Map<String, Object> candidate : candidates) {
            String sid = String.valueOf(candidate.get("sessionId"));
            jobLock.executeWithLock("summary:" + sid, lockTtl, () -> {
                try {
                    summarizeOne(candidate, 1);
                } catch (Exception e) {
                    log.warn("[MemorySummary] 单会话摘要失败: sessionId={}, error={}",
                            sid, e.getMessage());
                }
            });
        }
    }

    @Async("memoryArchiveExecutor")
    public void summarizeSessionAsync(String sessionId, String userId) {
        if (!memoryProperties.getLongterm().isJobsEnabled()) {
            return;
        }
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sid = sessionId.trim();
        Duration lockTtl = Duration.ofSeconds(
                Math.max(30L, memoryProperties.getLongterm().getSummary().getLockTtlSeconds()));
        jobLock.executeWithLock("summary:" + sid, lockTtl, () -> {
            try {
                Map<String, Object> candidate = new HashMap<>();
                candidate.put("sessionId", sid);
                candidate.put("userId", userId);
                summarizeOne(candidate,
                        memoryProperties.getLongterm().getSummary().getEvictMinNewTurns());
            } catch (Exception e) {
                log.warn("[MemorySummary] 窗口溢出异步摘要失败: sessionId={}, error={}",
                        sid, e.getMessage());
            }
        });
    }

    /**
     * 定期清理超过保留天数且已被摘要覆盖的历史流水，防止 {@code memory_session_archive} 无限膨胀。
     */
    @Scheduled(fixedDelayString =
            "${memory.longterm.cleanup-fixed-delay-ms:86400000}")
    public void cleanupExpiredArchives() {
        if (!memoryProperties.getLongterm().isJobsEnabled()) {
            return;
        }
        int retentionDays = memoryProperties.getLongterm().getArchiveRetentionDays();
        if (retentionDays <= 0) {
            return;
        }
        jobLock.executeWithLock("archive-cleanup", Duration.ofMinutes(10), () -> {
            try {
                int deleted = archiveMapper.deleteExpiredSummarized(retentionDays);
                if (deleted > 0) {
                    log.info("[MemoryArchive] 定期清理已摘要过期流水完成: retentionDays={}, deleted={}",
                            retentionDays, deleted);
                }
            } catch (Exception e) {
                log.warn("[MemoryArchive] 定期清理历史流水失败: {}", e.getMessage());
            }
        });
    }

    void summarizeOne(Map<String, Object> candidate, int minNewTurns) {
        String sessionId = String.valueOf(candidate.get("sessionId"));
        Object userIdObj = candidate.get("userId");
        String userId = userIdObj == null ? null : String.valueOf(userIdObj);
        Object domainObj = candidate.get("domainCode");
        String domainCode = domainObj == null ? null : String.valueOf(domainObj);

        MemorySessionSummary previous = summaryMapper.selectOne(
                new LambdaQueryWrapper<MemorySessionSummary>()
                        .eq(MemorySessionSummary::getSessionId, sessionId));
        LambdaQueryWrapper<MemorySessionArchive> query =
                new LambdaQueryWrapper<MemorySessionArchive>()
                        .eq(MemorySessionArchive::getSessionId, sessionId);
        if (previous != null && previous.getLastTurnAt() != null) {
            query.gt(MemorySessionArchive::getCreatedAt, previous.getLastTurnAt());
        }
        query.orderByAsc(MemorySessionArchive::getCreatedAt);

        List<MemorySessionArchive> newTurns = archiveMapper.selectList(query);
        if (newTurns == null || newTurns.size() < Math.max(1, minNewTurns)) {
            log.debug("[MemorySummary] 新增轮次不足，跳过: sessionId={}, newTurns={}, min={}",
                    sessionId, newTurns == null ? 0 : newTurns.size(), minNewTurns);
            return;
        }
        MemorySessionArchive latestTurn = newTurns.get(newTurns.size() - 1);
        if (userId == null || userId.isBlank() || "null".equals(userId)) {
            userId = latestTurn.getUserId();
        }
        if (domainCode == null || domainCode.isBlank() || "null".equals(domainCode)) {
            domainCode = latestTurn.getDomainCode();
        }
        if (domainCode == null || domainCode.isBlank()) {
            domainCode = (previous != null && previous.getDomainCode() != null && !previous.getDomainCode().isBlank())
                    ? previous.getDomainCode() : "default";
        }

        String previousSummary = previous == null ? null : previous.getSummary();
        String summary = callFastLlmSummary(previousSummary, buildTurnsText(newTurns));
        if (summary == null || summary.isBlank()) {
            log.warn("[MemorySummary] LLM 摘要失败，本轮跳过: sessionId={}", sessionId);
            return;
        }

        int previousCount = (previous == null || previous.getTurnCount() == null)
                ? 0 : previous.getTurnCount();
        MemorySessionSummary record = new MemorySessionSummary();
        record.setSessionId(sessionId);
        record.setUserId(userId);
        record.setDomainCode(domainCode.trim());
        record.setSummary(summary.trim());
        record.setTurnCount(previousCount + newTurns.size());
        record.setFirstTurnAt(previous != null && previous.getFirstTurnAt() != null
                ? previous.getFirstTurnAt()
                : newTurns.get(0).getCreatedAt());
        record.setLastTurnAt(latestTurn.getCreatedAt());
        summaryMapper.upsert(record);
        updateSummaryEmbeddingQuietly(sessionId, record.getSummary());
        log.info("[MemorySummary] 会话摘要完成 sessionId={}, domain={}, newTurns={}, totalTurns={}",
                sessionId, record.getDomainCode(), newTurns.size(), record.getTurnCount());
    }

    private void updateSummaryEmbeddingQuietly(String sessionId, String summaryText) {
        if (embeddingClient == null || summaryText == null || summaryText.isBlank()) {
            return;
        }
        try {
            float[] vec = embeddingClient.embed(summaryText);
            summaryMapper.updateEmbedding(sessionId, EmbeddingClient.toVectorStr(vec));
        } catch (Exception e) {
            log.debug("[MemorySummary] 摘要向量写入跳过（降级为时间召回）: sessionId={}, reason={}",
                    sessionId, e.getMessage());
        }
    }

    String buildTurnsText(List<MemorySessionArchive> turns) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < turns.size(); i++) {
            MemorySessionArchive turn = turns.get(i);
            String turnType = (turn.getTurnType() == null || turn.getTurnType().isBlank())
                    ? "SQL" : turn.getTurnType();
            sb.append(i + 1)
                    .append(". [类型:").append(turnType).append("] ")
                    .append("问:").append(turn.getQuestion());
            if (turn.getEffectiveQuestion() != null
                    && !turn.getEffectiveQuestion().equals(turn.getQuestion())) {
                sb.append(" 改写:").append(turn.getEffectiveQuestion());
            }
            if (turn.getAnswer() != null && !turn.getAnswer().isBlank()) {
                sb.append(" 答:").append(turn.getAnswer());
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /**
     * 构建严格去数值泄密边界的摘要 Prompt。
     */
    static String buildSummaryPrompt(String previousSummary, String turnsText) {
        String previousBlock = (previousSummary == null || previousSummary.isBlank())
                ? "（无）" : previousSummary;
        return """
                你是数据查询与知识问答会话压缩器。把【已有摘要】与【新增轮次】合并成 100 字以内的中文摘要。
                保留：用户关注的业务主题、实体、指标、维度、过滤口径演进与定性趋势方向。
                安全红线：严禁写入具体业务数值、金额、产量数字、百分比数值或具体明细单号（仅保留定性描述，如“对比各车间产量趋势并排查异常工单”），防止跨会话或权限变更后泄露历史敏感数据。
                不要 SQL、不要工具过程、不要逐轮复述。
                【已有摘要】
                %s
                【新增轮次】
                %s
                【输出】直接输出摘要正文，禁止任何前缀、解释或引号。
                """.formatted(previousBlock, turnsText);
    }

    protected String callFastLlmSummary(String previousSummary, String turnsText) {
        String prompt = buildSummaryPrompt(previousSummary, turnsText);
        OpenAIChatModel fastModel = modelRouter.resolveTier("fast");
        StringBuilder sb = new StringBuilder();
        try {
            fastModel.stream(List.of(new UserMessage(prompt)), List.of(), null)
                    .doOnNext(resp -> {
                        if (resp.getContent() != null) {
                            for (var block : resp.getContent()) {
                                if (block instanceof TextBlock tb) {
                                    sb.append(tb.getText());
                                }
                            }
                        }
                    })
                    .blockLast(Duration.ofSeconds(30));
        } catch (Exception e) {
            log.warn("[MemorySummary] LLM 调用失败: {}", e.getMessage());
            return null;
        }
        String result = sb.toString().trim();
        if (result.startsWith("\"") && result.endsWith("\"") && result.length() > 2) {
            result = result.substring(1, result.length() - 1).trim();
        }
        return result.isEmpty() ? null : result;
    }
}
