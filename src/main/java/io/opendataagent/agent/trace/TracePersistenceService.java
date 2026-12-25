package io.opendataagent.agent.trace;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.config.DataAgentTraceProperties;
import io.opendataagent.mapper.trace.TraceExecutionLogMapper;
import io.opendataagent.model.entity.trace.TraceExecutionLog;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PostgreSQL 执行追踪持久化服务（{@code data_agent.trace_execution_log}）。
 * <p>
 * 采用有界守护线程异步落库，确保主查询链路不被阻塞；当数据库持久化关闭、Mapper 缺失
 * 或底层数据库异常时自动降级并记录告警日志，绝不向业务调用方抛出异常。
 */
@Slf4j
@Service
public class TracePersistenceService {

    private static final String DEFAULT_DOMAIN_CODE = "default";
    private static final int MAX_ERROR_MESSAGE_LENGTH = 4000;
    private static final int ASYNC_QUEUE_CAPACITY = 2048;

    private final TraceExecutionLogMapper mapper;
    private final DataAgentTraceProperties properties;
    private final ExecutorService executor;

    @Autowired
    public TracePersistenceService(
            @Autowired(required = false) TraceExecutionLogMapper mapper,
            DataAgentTraceProperties properties) {
        this.mapper = mapper;
        this.properties = properties != null ? properties : new DataAgentTraceProperties();
        AtomicInteger threadSeq = new AtomicInteger(1);
        ThreadFactory daemonFactory = r -> {
            Thread t = new Thread(r, "trace-persist-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        this.executor = new ThreadPoolExecutor(
                1,
                2,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(ASYNC_QUEUE_CAPACITY),
                daemonFactory,
                (r, e) -> log.warn("[TracePersistence] async queue full or executor closed, dropping trace write"));
    }

    /**
     * 判断 PostgreSQL Trace 持久化是否启用且可用。
     */
    public boolean isEnabled() {
        return properties.isEnabled() && properties.isDbEnabled() && mapper != null;
    }

    /**
     * 在调用线程即时快照 {@link HostTraceRecord} 并异步幂等写入 PostgreSQL（绝不抛异常）。
     *
     * @param record 执行追踪记录
     */
    public void persistAsync(HostTraceRecord record) {
        if (!isPersistable(record)) {
            return;
        }
        TraceExecutionLog entity;
        try {
            entity = toEntity(record);
        } catch (Exception e) {
            log.warn("[TracePersistence] failed to snapshot traceId={}: {}",
                    record.getTraceId(), e.getMessage());
            return;
        }
        try {
            executor.execute(() -> upsertQuietly(entity));
        } catch (Exception e) {
            log.warn("[TracePersistence] failed to submit async persist traceId={}: {}",
                    entity.getTraceId(), e.getMessage());
        }
    }

    /**
     * 同步将 {@link HostTraceRecord} 快照并幂等写入 PostgreSQL（用于测试或停机刷盘，绝不抛异常）。
     *
     * @param record 执行追踪记录
     */
    public void persistNow(HostTraceRecord record) {
        if (!isPersistable(record)) {
            return;
        }
        try {
            TraceExecutionLog entity = toEntity(record);
            upsertQuietly(entity);
        } catch (Exception e) {
            log.warn("[TracePersistence] failed to persist traceId={}: {}",
                    record.getTraceId(), e.getMessage());
        }
    }

    /**
     * 先按 {@code traceId} 精确查询，未命中则按 {@code sessionId} 查询最新一条追踪记录。
     *
     * @param id traceId 或 sessionId
     * @return 还原后的 {@link HostTraceRecord} 或 null
     */
    public HostTraceRecord findByTraceIdOrSessionId(String id) {
        if (id == null || id.isBlank() || !isEnabled()) {
            return null;
        }
        try {
            TraceExecutionLog entity = mapper.selectByTraceId(id);
            if (entity == null) {
                entity = mapper.selectLatestBySessionId(id);
            }
            return entity == null ? null : toRecord(entity);
        } catch (Exception e) {
            log.warn("[TracePersistence] failed to query trace id={}: {}", id, e.getMessage());
            return null;
        }
    }

    /**
     * 按可选通道、状态、业务域过滤查询最近持久化追踪记录列表。
     *
     * @param channel    可选通道过滤
     * @param status     可选状态过滤
     * @param domainCode 可选业务域过滤
     * @param limit      返回条数上限（小于等于 0 时采用默认配置 {@code dbListLimit}）
     * @return 追踪记录列表（异常或关闭时返回空列表）
     */
    public List<HostTraceRecord> listRecent(String channel, String status, String domainCode, int limit) {
        if (!isEnabled()) {
            return List.of();
        }
        int effectiveLimit = limit > 0 ? limit : Math.max(properties.getDbListLimit(), 1);
        try {
            List<TraceExecutionLog> rows = mapper.selectRecent(
                    blankToNull(channel),
                    blankToNull(status),
                    blankToNull(domainCode),
                    effectiveLimit);
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<HostTraceRecord> result = new ArrayList<>(rows.size());
            for (TraceExecutionLog row : rows) {
                if (row != null) {
                    result.add(toRecord(row));
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("[TracePersistence] failed to list recent traces: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 定时清理超过保留天数的历史追踪记录。
     */
    @Scheduled(fixedDelayString = "${data-agent.trace.cleanup-fixed-delay-ms:86400000}")
    public void cleanupExpiredTraces() {
        int retentionDays = properties.getDbRetentionDays();
        if (!isEnabled() || retentionDays <= 0) {
            return;
        }
        try {
            int deleted = mapper.deleteExpiredBefore(retentionDays);
            if (deleted > 0) {
                log.info("[TracePersistence] cleaned up {} expired trace rows (retentionDays={})",
                        deleted, retentionDays);
            }
        } catch (Exception e) {
            log.warn("[TracePersistence] failed to cleanup expired traces: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    /**
     * 将内存态 {@link HostTraceRecord} 线程安全快照为数据库实体 {@link TraceExecutionLog}。
     */
    public static TraceExecutionLog toEntity(HostTraceRecord record) {
        if (record == null) {
            return null;
        }
        synchronized (record) {
            TraceExecutionLog entity = new TraceExecutionLog();
            entity.setTraceId(truncatePlain(record.getTraceId(), 64));
            entity.setSessionId(truncatePlain(record.getSessionId(), 64));
            entity.setUserId(truncatePlain(record.getUserId(), 64));
            entity.setChannel(truncatePlain(
                    nonBlankOrDefault(record.getChannel(), HostTraceRecord.CHANNEL_CHAT), 32));
            entity.setToolName(truncatePlain(record.getToolName(), 64));
            entity.setDomainCode(truncatePlain(
                    nonBlankOrDefault(record.getDomainCode(), DEFAULT_DOMAIN_CODE), 64));
            entity.setQuestion(record.getQuestion());
            entity.setIntent(truncatePlain(record.getIntent(), 32));
            entity.setTier(truncatePlain(record.getTier(), 32));
            entity.setModelName(truncatePlain(record.getModelName(), 128));
            entity.setStatus(truncatePlain(
                    nonBlankOrDefault(record.getStatus(), HostTraceRecord.STATUS_RUNNING), 32));
            entity.setDslJson(record.getDslJson());
            entity.setCompiledSql(record.getSql());
            entity.setExplainCost(record.getExplainCost());
            entity.setExplainPlanRows(record.getExplainPlanRows());
            entity.setRowCount(record.getRowCount());
            entity.setHitlApproved(record.getHitlApproved());
            entity.setFailureStage(truncatePlain(record.getFailureStage(), 64));
            entity.setErrorMessage(truncateError(record.getError(), MAX_ERROR_MESSAGE_LENGTH));
            entity.setStepsJson(serializeList(record.getSteps()));
            entity.setToolCallsJson(serializeList(record.getToolCalls()));
            entity.setLlmCallsJson(serializeList(record.getLlmCalls()));
            entity.setStartTimeMs(record.getStartTimeMs());
            entity.setEndTimeMs(record.getEndTimeMs() > 0 ? record.getEndTimeMs() : null);
            entity.setDurationMs(Math.max(0L, record.getDurationMs()));
            return entity;
        }
    }

    /**
     * 将数据库实体 {@link TraceExecutionLog} 还原为 {@link HostTraceRecord}。
     */
    public static HostTraceRecord toRecord(TraceExecutionLog entity) {
        if (entity == null) {
            return null;
        }
        HostTraceRecord record = new HostTraceRecord();
        record.setTraceId(entity.getTraceId());
        record.setSessionId(entity.getSessionId());
        record.setUserId(entity.getUserId());
        record.setChannel(nonBlankOrDefault(entity.getChannel(), HostTraceRecord.CHANNEL_CHAT));
        record.setToolName(entity.getToolName());
        record.setDomainCode(nonBlankOrDefault(entity.getDomainCode(), DEFAULT_DOMAIN_CODE));
        record.setQuestion(entity.getQuestion());
        record.setIntent(entity.getIntent());
        record.setTier(entity.getTier());
        record.setModelName(entity.getModelName());
        record.setStatus(nonBlankOrDefault(entity.getStatus(), HostTraceRecord.STATUS_RUNNING));
        record.setDslJson(entity.getDslJson());
        record.setSql(entity.getCompiledSql());
        record.setExplainCost(entity.getExplainCost());
        record.setExplainPlanRows(entity.getExplainPlanRows());
        record.setRowCount(entity.getRowCount());
        record.setHitlApproved(entity.getHitlApproved());
        record.setFailureStage(entity.getFailureStage());
        record.setError(entity.getErrorMessage());
        record.setSteps(parseList(entity.getStepsJson(), HostTraceRecord.Step.class));
        record.setToolCalls(parseList(entity.getToolCallsJson(), HostTraceRecord.ToolCallRecord.class));
        record.setLlmCalls(parseList(entity.getLlmCallsJson(), HostTraceRecord.LlmCallRecord.class));
        record.setStartTimeMs(entity.getStartTimeMs() != null ? entity.getStartTimeMs() : 0L);
        record.setEndTimeMs(entity.getEndTimeMs() != null ? entity.getEndTimeMs() : 0L);
        record.setDurationMs(entity.getDurationMs() != null ? entity.getDurationMs() : 0L);
        record.setSeq(entity.getId() != null ? entity.getId() : 0L);
        return record;
    }

    private boolean isPersistable(HostTraceRecord record) {
        return record != null
                && isEnabled()
                && record.getTraceId() != null && !record.getTraceId().isBlank()
                && record.getSessionId() != null && !record.getSessionId().isBlank();
    }

    private void upsertQuietly(TraceExecutionLog entity) {
        try {
            mapper.upsertTrace(entity);
        } catch (Exception e) {
            log.warn("[TracePersistence] failed to upsert traceId={}: {}",
                    entity.getTraceId(), e.getMessage());
        }
    }

    private static <T> String serializeList(List<T> items) {
        if (items == null || items.isEmpty()) {
            return "[]";
        }
        return JSON.toJSONString(new ArrayList<>(items));
    }

    private static <T> List<T> parseList(String json, Class<T> elementType) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<T> parsed = JSON.parseArray(json, elementType);
            return parsed != null ? new ArrayList<>(parsed) : new ArrayList<>();
        } catch (Exception e) {
            log.warn("[TracePersistence] failed to parse {} JSON: {}",
                    elementType.getSimpleName(), e.getMessage());
            return new ArrayList<>();
        }
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        return value != null && !value.isBlank() ? value : fallback;
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncatePlain(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    private static String truncateError(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen) + "...(truncated)";
    }
}
