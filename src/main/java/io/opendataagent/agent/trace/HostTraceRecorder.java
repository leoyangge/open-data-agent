package io.opendataagent.agent.trace;

import io.opendataagent.config.DataAgentTraceProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 内存 trace 记录器：按 {@code traceId}（UUID）保留每轮请求全链路，避免同会话多轮覆盖。
 * <p>
 * 同时维护 {@code sessionId -> latest traceId} 索引，{@link #get(String)} 传入 {@code traceId}
 * 返回精确记录，传入 {@code sessionId} 返回该会话最新一轮记录。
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
    /** Primary storage keyed by traceId (UUID) so multi-turn conversations never overwrite prior turns */
    private final Map<String, HostTraceRecord> records = new ConcurrentHashMap<>();
    /** Secondary index mapping sessionId -> latest traceId */
    private final Map<String, String> latestTraceBySession = new ConcurrentHashMap<>();

    /**
     * @param properties trace 配置
     */
    public HostTraceRecorder(DataAgentTraceProperties properties) {
        this.maxRecords = Math.max(properties.getMaxRecords(), 1);
        this.ttlMs = Math.max(properties.getTtlMs(), 0);
    }

    /**
     * 开启一条新 trace（生成独立 {@code traceId} 并保留历史轮次）。
     *
     * @param sessionId 会话 ID
     * @param question  用户问题
     * @return 新生成的 {@code traceId}（sessionId 为空时返回 {@code null}）
     */
    public String start(String sessionId, String question) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        cleanupExpired();
        String traceId = UUID.randomUUID().toString();
        HostTraceRecord record = new HostTraceRecord();
        record.setTraceId(traceId);
        record.setSessionId(sessionId);
        record.setQuestion(question);
        record.setStatus(HostTraceRecord.STATUS_RUNNING);
        record.setStartTimeMs(System.currentTimeMillis());
        record.setSeq(sequence.incrementAndGet());
        records.put(traceId, record);
        latestTraceBySession.put(sessionId, traceId);
        log.debug("[Trace] start traceId={} sessionId={}", traceId, sessionId);
        return traceId;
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
     * 标记完成。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param status             结束状态
     */
    public void finish(String sessionIdOrTraceId, String status) {
        withRecord(sessionIdOrTraceId, r -> {
            r.setStatus(status);
            r.setEndTimeMs(System.currentTimeMillis());
            r.setDurationMs(Math.max(0, r.getEndTimeMs() - r.getStartTimeMs()));
        });
        log.debug("[Trace] finish key={} status={}", sessionIdOrTraceId, status);
    }

    /**
     * 标记失败/取消。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @param status             结束状态
     * @param error              原因
     */
    public void fail(String sessionIdOrTraceId, String status, String error) {
        withRecord(sessionIdOrTraceId, r -> {
            r.setStatus(status);
            r.setError(error);
            r.setEndTimeMs(System.currentTimeMillis());
            r.setDurationMs(Math.max(0, r.getEndTimeMs() - r.getStartTimeMs()));
        });
        log.debug("[Trace] fail key={} status={} error={}",
                sessionIdOrTraceId, status, error);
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
        withRecord(sessionIdOrTraceId, r -> r.getSteps().add(step));
        return new TimedStep(sessionIdOrTraceId, step, System.nanoTime());
    }

    /**
     * 计时阶段句柄。
     */
    public class TimedStep implements AutoCloseable {

        private final String key;
        private final HostTraceRecord.Step step;
        private final long startNanos;
        private boolean closed;

        private TimedStep(String key, HostTraceRecord.Step step, long startNanos) {
            this.key = key;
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
            log.info("[Trace] key={} phase={} durationMs={} detail={}",
                    key, step.getName(), durationMs, step.getDetail());
        }
    }

    /**
     * 取单条 trace：传 {@code traceId} 返回精确那条，传 {@code sessionId} 返回该会话最新一条。
     *
     * @param sessionIdOrTraceId 会话 ID 或 traceId
     * @return trace 或 null
     */
    public HostTraceRecord get(String sessionIdOrTraceId) {
        cleanupExpired();
        return resolveRecord(sessionIdOrTraceId);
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
