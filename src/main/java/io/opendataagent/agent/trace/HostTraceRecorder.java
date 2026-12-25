package io.opendataagent.agent.trace;

import io.opendataagent.config.DataAgentTraceProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 内存 + PostgreSQL 持久化 trace 记录器：按 {@code traceId}（UUID）保留每轮请求全链路，避免同会话多轮覆盖。
 * <p>
 * 同时维护 {@code sessionId -> latest traceId} 索引，{@link #get(String)} 传入 {@code traceId}
 * 返回精确记录，传入 {@code sessionId} 返回该会话最新一轮记录；内存未命中时自动回退至
 * {@link TracePersistenceService} 查询 PostgreSQL 历史记录。
 * 线程安全，按 {@code maxRecords} 与 {@code ttlMs} 淘汰内存记录。
 */
@Slf4j
@Component
public class HostTraceRecorder {

    private static final long CLEANUP_INTERVAL_MS = 30_000L;
    private static final String DEFAULT_DOMAIN_CODE = "default";

    private final DataAgentTraceProperties properties;
    private final int maxRecords;
    private final long ttlMs;
    private final TracePersistenceService persistenceService;
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong lastCleanupMs = new AtomicLong();
    /** Primary storage keyed by traceId (UUID) so multi-turn conversations never overwrite prior turns */
    private final Map<String, HostTraceRecord> records = new ConcurrentHashMap<>();
    /** Secondary index mapping sessionId -> latest traceId */
    private final Map<String, String> latestTraceBySession = new ConcurrentHashMap<>();

    /**
     * @param properties trace 配置
     */
    public HostTraceRecorder(DataAgentTraceProperties properties) {
        this(properties, null);
    }

    /**
     * @param properties         trace 配置
     * @param persistenceService 可选的 PostgreSQL 持久化服务（未启用或单测场景可为 null）
     */
    @Autowired
    public HostTraceRecorder(
            DataAgentTraceProperties properties,
            @Autowired(required = false) TracePersistenceService persistenceService) {
        DataAgentTraceProperties effective = properties != null ? properties : new DataAgentTraceProperties();
        this.properties = effective;
        this.maxRecords = Math.max(effective.getMaxRecords(), 1);
        this.ttlMs = Math.max(effective.getTtlMs(), 0);
        this.persistenceService = persistenceService;
    }

    /**
     * 开启一条新 trace（生成独立 {@code traceId} 并保留历史轮次）。
     *
     * @param sessionId 会话 ID
     * @param question  用户问题
     * @return 新生成的 {@code traceId}（sessionId 为空时返回 {@code null}）
     */
    public String start(String sessionId, String question) {
        return start(sessionId, null, HostTraceRecord.CHANNEL_CHAT, null, null, question);
    }

    /**
     * 开启一条带完整上下文字段的新 trace（覆盖 Chat 与 MCP 入口）。
     *
     * @param sessionId  会话 ID
     * @param userId     用户 ID（可空）
     * @param channel    通道标识（CHAT / CHAT_FAST_PATH / CHAT_REACT / MCP）
     * @param toolName   工具名（如 MCP 工具名，可空）
     * @param domainCode 业务域编码（为空时默认 default）
     * @param question   用户问题或查询请求
     * @return 新生成的 {@code traceId}（sessionId 为空时返回 {@code null}）
     */
    public String start(String sessionId, String userId, String channel,
                        String toolName, String domainCode, String question) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        cleanupExpired();
        String traceId = UUID.randomUUID().toString();
        HostTraceRecord record = new HostTraceRecord();
        record.setTraceId(traceId);
        record.setSessionId(sessionId);
        record.setUserId(userId);
        record.setChannel(channel != null && !channel.isBlank() ? channel : HostTraceRecord.CHANNEL_CHAT);
        record.setToolName(toolName);
        record.setDomainCode(domainCode != null && !domainCode.isBlank() ? domainCode : DEFAULT_DOMAIN_CODE);
        record.setQuestion(question);
        record.setStatus(HostTraceRecord.STATUS_RUNNING);
        record.setStartTimeMs(System.currentTimeMillis());
        record.setSeq(sequence.incrementAndGet());
        records.put(traceId, record);
        latestTraceBySession.put(sessionId, traceId);
        log.debug("[Trace] start traceId={} sessionId={} channel={} toolName={} domain={}",
                traceId, sessionId, record.getChannel(), toolName, record.getDomainCode());
        return traceId;
    }

    /**
     * 更新请求通道标识（例如 Chat 命中 Fast-Path 或降级 ReAct 时细化通道）。
     *
     * @param key     会话 ID 或 traceId
     * @param channel 通道标识
     */
    public void channel(String key, String channel) {
        if (channel == null || channel.isBlank()) {
            return;
        }
        withRecord(key, r -> r.setChannel(channel));
    }

    /**
     * 记录语义查询编译与执行计划元数据（非空字段增量回填）。
     *
     * @param key             会话 ID 或 traceId
     * @param intent          识别出的意图
     * @param dslJson         结构化 DSL JSON
     * @param sql             编译后的最终只读 SQL
     * @param explainCost     PostgreSQL EXPLAIN 预估代价
     * @param explainPlanRows PostgreSQL EXPLAIN 预估扫描行数
     */
    public void queryMeta(String key, String intent, String dslJson, String sql,
                          Double explainCost, Long explainPlanRows) {
        withRecord(key, r -> {
            if (intent != null && !intent.isBlank()) {
                r.setIntent(intent);
            }
            if (dslJson != null && !dslJson.isBlank()) {
                r.setDslJson(dslJson);
            }
            if (sql != null && !sql.isBlank()) {
                r.setSql(sql);
            }
            if (explainCost != null) {
                r.setExplainCost(explainCost);
            }
            if (explainPlanRows != null) {
                r.setExplainPlanRows(explainPlanRows);
            }
        });
    }

    /**
     * 记录 SQL 实际返回行数。
     *
     * @param key      会话 ID 或 traceId
     * @param rowCount 返回行数
     */
    public void rowCount(String key, Integer rowCount) {
        if (rowCount == null) {
            return;
        }
        withRecord(key, r -> r.setRowCount(rowCount));
    }

    /**
     * 记录失败所处阶段。
     *
     * @param key          会话 ID 或 traceId
     * @param failureStage 失败阶段名
     */
    public void failureStage(String key, String failureStage) {
        if (failureStage == null || failureStage.isBlank()) {
            return;
        }
        withRecord(key, r -> r.setFailureStage(failureStage));
    }

    /**
     * 记录模型路由结果。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param tier               复杂度档位
     * @param modelName          选中模型
     */
    public void recordModel(String sessionIdOrTraceId, String tier, String modelName) {
        withRecord(sessionIdOrTraceId, r -> {
            r.setTier(tier);
            r.setModelName(modelName);
        });
        step(sessionIdOrTraceId, "route-model", "tier=" + tier + ", model=" + modelName);
    }

    /**
     * 追加一个执行阶段。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param name               阶段名
     * @param detail             阶段详情
     */
    public void step(String sessionIdOrTraceId, String name, String detail) {
        withRecord(sessionIdOrTraceId, r -> {
            HostTraceRecord.Step s = new HostTraceRecord.Step();
            s.setName(name);
            s.setDetail(detail);
            s.setTimeMs(System.currentTimeMillis());
            r.getSteps().add(s);
        });
    }

    /**
     * 记录最终 SQL。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param sql                待执行 SQL
     */
    public void sql(String sessionIdOrTraceId, String sql) {
        withRecord(sessionIdOrTraceId, r -> r.setSql(sql));
    }

    /**
     * 记录 HITL 确认结果。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param approved           是否批准
     * @param reason             原因（超时/拒绝等，可为 null）
     */
    public void hitl(String sessionIdOrTraceId, Boolean approved, String reason) {
        withRecord(sessionIdOrTraceId, r -> r.setHitlApproved(approved));
        step(sessionIdOrTraceId, "sql-confirm", "approved=" + approved
                + (reason == null ? "" : ", " + reason));
    }

    /**
     * 记录一次工具调用（事件跟踪器在完成时调用）。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param toolCall           工具调用记录
     */
    public void tool(String sessionIdOrTraceId, HostTraceRecord.ToolCallRecord toolCall) {
        withRecord(sessionIdOrTraceId, r -> r.getToolCalls().add(toolCall));
    }

    /**
     * 记录一次 LLM 调用耗时（事件跟踪器在 ModelCallEnd 时调用）。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param llmCall            LLM 调用记录
     */
    public void llm(String sessionIdOrTraceId, HostTraceRecord.LlmCallRecord llmCall) {
        withRecord(sessionIdOrTraceId, r -> r.getLlmCalls().add(llmCall));
    }

    /**
     * 标记完成并异步落库。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param status             结束状态
     */
    public void finish(String sessionIdOrTraceId, String status) {
        HostTraceRecord record = resolveRecord(sessionIdOrTraceId);
        if (record != null) {
            synchronized (record) {
                record.setStatus(status);
                record.setEndTimeMs(System.currentTimeMillis());
                record.setDurationMs(Math.max(0, record.getEndTimeMs() - record.getStartTimeMs()));
            }
            persistIfEnabled(record);
        }
        log.debug("[Trace] finish key={} status={}", sessionIdOrTraceId, status);
    }

    /**
     * 标记失败/取消并异步落库。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param status             结束状态
     * @param error              原因
     */
    public void fail(String sessionIdOrTraceId, String status, String error) {
        fail(sessionIdOrTraceId, status, null, error);
    }

    /**
     * 标记失败/取消（附失败阶段）并异步落库。
     *
     * @param key          会话 ID 或 traceId
     * @param status       结束状态
     * @param failureStage 失败所处阶段（为空时保留先前已记录的阶段）
     * @param error        原因
     */
    public void fail(String key, String status, String failureStage, String error) {
        HostTraceRecord record = resolveRecord(key);
        if (record != null) {
            synchronized (record) {
                record.setStatus(status);
                if (failureStage != null && !failureStage.isBlank()) {
                    record.setFailureStage(failureStage);
                }
                record.setError(error);
                record.setEndTimeMs(System.currentTimeMillis());
                record.setDurationMs(Math.max(0, record.getEndTimeMs() - record.getStartTimeMs()));
            }
            persistIfEnabled(record);
        }
        log.debug("[Trace] fail key={} status={} failureStage={} error={}",
                key, status, failureStage, error);
    }

    /**
     * 开启一个计时阶段：结束时（close）回填耗时并打结构化日志。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param name               阶段名
     * @param detail             阶段详情（可在 close 前用 detail() 追加结果）
     * @return 计时句柄；会话不存在时返回空句柄（只打日志，不写 trace）
     */
    public TimedStep timedStep(String sessionIdOrTraceId, String name, String detail) {
        HostTraceRecord.Step step = new HostTraceRecord.Step();
        step.setName(name);
        step.setDetail(detail);
        step.setTimeMs(System.currentTimeMillis());
        HostTraceRecord record = resolveRecord(sessionIdOrTraceId);
        if (record != null) {
            synchronized (record) {
                record.getSteps().add(step);
            }
        }
        return new TimedStep(sessionIdOrTraceId, record, step, System.nanoTime());
    }

    /**
     * 计时阶段句柄。
     */
    public class TimedStep implements AutoCloseable {

        private final String key;
        private final HostTraceRecord record;
        private final HostTraceRecord.Step step;
        private final long startNanos;
        private boolean closed;

        private TimedStep(String key, HostTraceRecord record, HostTraceRecord.Step step, long startNanos) {
            this.key = key;
            this.record = record;
            this.step = step;
            this.startNanos = startNanos;
        }

        /**
         * 补充阶段结果详情（在 close 前调用）。
         *
         * @param detail 结果详情
         * @return this
         */
        public TimedStep detail(String detail) {
            if (record != null) {
                synchronized (record) {
                    step.setDetail(detail);
                }
            } else {
                step.setDetail(detail);
            }
            return this;
        }

        /**
         * 结束计时：回填耗时并打结构化日志；重复调用无副作用。
         */
        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            long durationMs = Math.max(0, (System.nanoTime() - startNanos) / 1_000_000);
            if (record != null) {
                synchronized (record) {
                    step.setDurationMs(durationMs);
                }
            } else {
                step.setDurationMs(durationMs);
            }
            log.info("[Trace] key={} phase={} durationMs={} detail={}",
                    key, step.getName(), durationMs, step.getDetail());
        }
    }

    /**
     * 取单条 trace：传 {@code traceId} 返回精确那条，传 {@code sessionId} 返回该会话最新一条；
     * 内存未命中且开启持久化时自动回退至 PostgreSQL。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @return trace 或 null
     */
    public HostTraceRecord get(String sessionIdOrTraceId) {
        cleanupExpired();
        HostTraceRecord inMemory = resolveRecord(sessionIdOrTraceId);
        if (inMemory != null) {
            return inMemory;
        }
        if (sessionIdOrTraceId != null && !sessionIdOrTraceId.isBlank()
                && persistenceService != null && persistenceService.isEnabled()) {
            return persistenceService.findByTraceIdOrSessionId(sessionIdOrTraceId);
        }
        return null;
    }

    /**
     * 取最近 trace 列表（按开始时间倒序，同毫秒按 seq 倒序）。
     *
     * @return trace 列表
     */
    public List<HostTraceRecord> listRecent() {
        return listRecent(null, null, null, properties.getDbListLimit());
    }

    /**
     * 按可选通道、状态、业务域过滤查询最近 trace 列表，自动合并内存态与 PostgreSQL 历史记录，
     * 按 {@code traceId} 去重（优先保留内存中最新状态），并按 {@code startTimeMs DESC, seq DESC} 排序裁剪。
     *
     * @param channel    可选通道过滤
     * @param status     可选状态过滤
     * @param domainCode 可选业务域过滤
     * @param limit      最大返回条数（小于等于 0 时采用默认 {@code dbListLimit}）
     * @return 合并去重后的 trace 列表
     */
    public List<HostTraceRecord> listRecent(String channel, String status, String domainCode, int limit) {
        cleanupExpired();
        int effectiveLimit = limit > 0 ? limit : Math.max(properties.getDbListLimit(), 1);
        String normChannel = normalizeFilter(channel);
        String normStatus = normalizeFilter(status);
        String normDomain = normalizeFilter(domainCode);

        Map<String, HostTraceRecord> merged = new LinkedHashMap<>();
        for (HostTraceRecord r : records.values()) {
            if (r != null && r.getTraceId() != null && matchesFilters(r, normChannel, normStatus, normDomain)) {
                merged.put(r.getTraceId(), r);
            }
        }

        if (persistenceService != null && persistenceService.isEnabled()) {
            List<HostTraceRecord> dbRecords = persistenceService.listRecent(
                    normChannel, normStatus, normDomain, effectiveLimit);
            if (dbRecords != null) {
                for (HostTraceRecord r : dbRecords) {
                    if (r != null && r.getTraceId() != null
                            && !records.containsKey(r.getTraceId())
                            && matchesFilters(r, normChannel, normStatus, normDomain)) {
                        merged.putIfAbsent(r.getTraceId(), r);
                    }
                }
            }
        }

        return merged.values().stream()
                .sorted(Comparator.comparingLong(HostTraceRecord::getStartTimeMs)
                        .thenComparingLong(HostTraceRecord::getSeq)
                        .reversed())
                .limit(effectiveLimit)
                .toList();
    }

    private void persistIfEnabled(HostTraceRecord record) {
        if (record != null && persistenceService != null && persistenceService.isEnabled()) {
            persistenceService.persistAsync(record);
        }
    }

    private static String normalizeFilter(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean matchesFilters(HostTraceRecord r,
                                          String channel, String status, String domainCode) {
        if (channel != null && !channel.equals(r.getChannel())) {
            return false;
        }
        if (status != null && !status.equals(r.getStatus())) {
            return false;
        }
        if (domainCode != null && !domainCode.equals(r.getDomainCode())) {
            return false;
        }
        return true;
    }

    private HostTraceRecord resolveRecord(String sessionIdOrTraceId) {
        if (sessionIdOrTraceId == null || sessionIdOrTraceId.isBlank()) {
            return null;
        }
        HostTraceRecord byTraceId = records.get(sessionIdOrTraceId);
        if (byTraceId != null) {
            return byTraceId;
        }
        String latestTraceId = latestTraceBySession.get(sessionIdOrTraceId);
        if (latestTraceId != null) {
            HostTraceRecord latest = records.get(latestTraceId);
            if (latest != null) {
                return latest;
            }
            latestTraceBySession.remove(sessionIdOrTraceId, latestTraceId);
        }
        return records.values().stream()
                .filter(r -> sessionIdOrTraceId.equals(r.getSessionId()))
                .max(Comparator.comparingLong(HostTraceRecord::getStartTimeMs)
                        .thenComparingLong(HostTraceRecord::getSeq))
                .orElse(null);
    }

    /**
     * 对指定 traceId 或会话最新记录执行操作（记录不存在时忽略）。
     */
    private void withRecord(
            String sessionIdOrTraceId,
            java.util.function.Consumer<HostTraceRecord> consumer) {
        HostTraceRecord record = resolveRecord(sessionIdOrTraceId);
        if (record != null) {
            synchronized (record) {
                consumer.accept(record);
            }
        }
    }

    /**
     * 清理 TTL 过期记录并裁剪到上限（节流：仅在超容量或超过 30 秒间隔时扫描）。
     */
    private void cleanupExpired() {
        long now = System.currentTimeMillis();
        boolean overLimit = records.size() > maxRecords;
        long prev = lastCleanupMs.get();
        if (!overLimit && (now - prev < CLEANUP_INTERVAL_MS || !lastCleanupMs.compareAndSet(prev, now))) {
            return;
        }
        if (overLimit) {
            lastCleanupMs.set(now);
        }
        if (ttlMs > 0) {
            records.entrySet().removeIf(e -> {
                if (now - e.getValue().getStartTimeMs() > ttlMs) {
                    if (e.getValue().getSessionId() != null) {
                        latestTraceBySession.remove(e.getValue().getSessionId(), e.getKey());
                    }
                    return true;
                }
                return false;
            });
        }
        int over = records.size() - maxRecords;
        if (over > 0) {
            Comparator<Map.Entry<String, HostTraceRecord>> byOldest =
                    Comparator.comparingLong(
                            (Map.Entry<String, HostTraceRecord> e) ->
                                    e.getValue().getStartTimeMs())
                            .thenComparingLong(
                                    (Map.Entry<String, HostTraceRecord> e) ->
                                            e.getValue().getSeq());
            records.entrySet().stream()
                    .sorted(byOldest)
                    .limit(over)
                    .forEach(e -> {
                        if (records.remove(e.getKey()) != null && e.getValue().getSessionId() != null) {
                            latestTraceBySession.remove(e.getValue().getSessionId(), e.getKey());
                        }
                    });
        }
    }
}
