package io.opendataagent.agent.trace;

import lombok.extern.slf4j.Slf4j;
import io.opendataagent.config.A2aHostTraceProperties;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 内存 trace 记录器：按 sessionId 记录 A2A Host 请求全链路。
 * <p>
 * 线程安全，按 {@code maxRecords} 与 {@code ttlMs} 淘汰。
 */
@Slf4j
@Component
public class HostTraceRecorder {

    private static final long CLEANUP_INTERVAL_MS = 30_000L;

    private final int maxRecords;
    private final long ttlMs;
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong lastCleanupMs = new AtomicLong();
    private final Map<String, HostTraceRecord> records = new ConcurrentHashMap<>();

    /**
     * @param properties trace 配置
     */
    public HostTraceRecorder(A2aHostTraceProperties properties) {
        this.maxRecords = Math.max(properties.getMaxRecords(), 1);
        this.ttlMs = Math.max(properties.getTtlMs(), 0);
    }

    /**
     * 开启一条新 trace。
     *
     * @param sessionId 会话 ID
     * @param question  用户问题
     */
    public void start(String sessionId, String question) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        cleanupExpired();
        HostTraceRecord record = new HostTraceRecord();
        record.setSessionId(sessionId);
        record.setQuestion(question);
        record.setStatus(HostTraceRecord.STATUS_RUNNING);
        record.setStartTimeMs(System.currentTimeMillis());
        record.setSeq(sequence.incrementAndGet());
        records.put(sessionId, record);
        log.debug("[Trace] start sessionId={}", sessionId);
    }

    /**
     * 记录模型路由结果。
     *
     * @param sessionId 会话 ID
     * @param tier      复杂度档位
     * @param modelName 选中模型
     */
    public void recordModel(String sessionId, String tier, String modelName) {
        withRecord(sessionId, r -> {
            r.setTier(tier);
            r.setModelName(modelName);
        });
        step(sessionId, "route-model", "tier=" + tier + ", model=" + modelName);
    }

    /**
     * 追加一个执行阶段。
     *
     * @param sessionId 会话 ID
     * @param name      阶段名
     * @param detail    阶段详情
     */
    public void step(String sessionId, String name, String detail) {
        withRecord(sessionId, r -> {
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
     * @param sessionId 会话 ID
     * @param sql       待执行 SQL
     */
    public void sql(String sessionId, String sql) {
        withRecord(sessionId, r -> r.setSql(sql));
    }

    /**
     * 记录 HITL 确认结果。
     *
     * @param sessionId 会话 ID
     * @param approved  是否批准
     * @param reason    原因（超时/拒绝等，可为 null）
     */
    public void hitl(String sessionId, Boolean approved, String reason) {
        withRecord(sessionId, r -> r.setHitlApproved(approved));
        step(sessionId, "sql-confirm", "approved=" + approved
                + (reason == null ? "" : ", " + reason));
    }

    /**
     * 记录一次工具调用（事件跟踪器在完成时调用）。
     *
     * @param sessionId 会话 ID
     * @param toolCall  工具调用记录
     */
    public void tool(String sessionId, HostTraceRecord.ToolCallRecord toolCall) {
        withRecord(sessionId, r -> r.getToolCalls().add(toolCall));
    }

    /**
     * 记录一次 LLM 调用耗时（事件跟踪器在 ModelCallEnd 时调用）。
     *
     * @param sessionId 会话 ID
     * @param llmCall   LLM 调用记录
     */
    public void llm(String sessionId, HostTraceRecord.LlmCallRecord llmCall) {
        withRecord(sessionId, r -> r.getLlmCalls().add(llmCall));
    }

    /**
     * 标记完成。
     *
     * @param sessionId 会话 ID
     * @param status    结束状态
     */
    public void finish(String sessionId, String status) {
        withRecord(sessionId, r -> {
            r.setStatus(status);
            r.setEndTimeMs(System.currentTimeMillis());
            r.setDurationMs(Math.max(0, r.getEndTimeMs() - r.getStartTimeMs()));
        });
        log.debug("[Trace] finish sessionId={} status={}", sessionId, status);
    }

    /**
     * 标记失败/取消。
     *
     * @param sessionId 会话 ID
     * @param status    结束状态
     * @param error     原因
     */
    public void fail(String sessionId, String status, String error) {
        withRecord(sessionId, r -> {
            r.setStatus(status);
            r.setError(error);
            r.setEndTimeMs(System.currentTimeMillis());
            r.setDurationMs(Math.max(0, r.getEndTimeMs() - r.getStartTimeMs()));
        });
        log.debug("[Trace] fail sessionId={} status={} error={}",
                sessionId, status, error);
    }

    /**
     * 开启一个计时阶段：结束时（close）回填耗时并打结构化日志。
     * <p>
     * 配合 try-with-resources 使用，保证异常路径也 closed：
     * <pre>
     * try (var timer = traceRecorder.timedStep(sid, "hitl-wait", null)) {
     *     ...
     *     timer.detail("approved");
     * }
     * </pre>
     *
     * @param sessionId 会话 ID
     * @param name      阶段名
     * @param detail    阶段详情（可在 close 前用 detail() 追加结果）
     * @return 计时句柄；会话不存在时返回空句柄（只打日志，不写 trace）
     */
    public TimedStep timedStep(String sessionId, String name, String detail) {
        HostTraceRecord.Step step = new HostTraceRecord.Step();
        step.setName(name);
        step.setDetail(detail);
        step.setTimeMs(System.currentTimeMillis());
        withRecord(sessionId, r -> r.getSteps().add(step));
        return new TimedStep(sessionId, step, System.nanoTime());
    }

    /**
     * 计时阶段句柄。
     */
    public class TimedStep implements AutoCloseable {

        private final String sessionId;
        private final HostTraceRecord.Step step;
        private final long startNanos;
        private boolean closed;

        private TimedStep(String sessionId, HostTraceRecord.Step step, long startNanos) {
            this.sessionId = sessionId;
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
            step.setDetail(detail);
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
            step.setDurationMs(durationMs);
            log.info("[Trace] sessionId={} phase={} durationMs={} detail={}",
                    sessionId, step.getName(), durationMs, step.getDetail());
        }
    }

    /**
     * 取单条 trace。
     *
     * @param sessionId 会话 ID
     * @return trace 或 null
     */
    public HostTraceRecord get(String sessionId) {
        cleanupExpired();
        if (sessionId == null) {
            return null;
        }
        return records.get(sessionId);
    }

    /**
     * 取最近 trace 列表（按开始时间倒序，同毫秒按 seq 倒序）。
     *
     * @return trace 列表
     */
    public List<HostTraceRecord> listRecent() {
        cleanupExpired();
        return records.values().stream()
                .sorted(Comparator.comparingLong(
                                HostTraceRecord::getStartTimeMs)
                        .thenComparingLong(HostTraceRecord::getSeq)
                        .reversed())
                .toList();
    }

    /**
     * 对指定会话执行操作（记录不存在时忽略）。
     */
    private void withRecord(
            String sessionId,
            java.util.function.Consumer<HostTraceRecord> consumer) {
        if (sessionId == null) {
            return;
        }
        HostTraceRecord record = records.get(sessionId);
        if (record != null) {
            consumer.accept(record);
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
            records.entrySet().removeIf(e -> now - e.getValue().getStartTimeMs() > ttlMs);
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
                    .forEach(e -> records.remove(e.getKey()));
        }
    }
}
