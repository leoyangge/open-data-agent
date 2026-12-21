package io.opendataagent.agent;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import lombok.Getter;
import reactor.core.publisher.Sinks;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-request SSE bridge and turn trace context for Open Data Agent.
 */
@Getter
public class DataAgentChatContext {

    public static final String STEP_PROGRESS_START = "[STEP_PROGRESS]";
    public static final String STEP_PROGRESS_END = "[/STEP_PROGRESS]";

    private final String sessionId;
    private final String userId;
    private final String domainCode;
    private final Map<String, String> userContext;
    private final Sinks.Many<String> sseSink;

    private final AtomicBoolean sqlCalled = new AtomicBoolean(false);
    private final AtomicBoolean snapshotPersisted = new AtomicBoolean(false);
    private volatile String traceId;
    private volatile String lastEffectiveQuery;
    private volatile SemanticQueryDSL lastDsl;
    private final StringBuffer hostAnswerBuffer = new StringBuffer();

    public DataAgentChatContext(String sessionId) {
        this(sessionId, null, null, Map.of());
    }

    public DataAgentChatContext(String sessionId, String userId) {
        this(sessionId, userId, null, Map.of());
    }

    public DataAgentChatContext(String sessionId,
                                String userId,
                                String domainCode,
                                Map<String, String> userContext) {
        this.sessionId = sessionId;
        this.userId = userId;
        this.domainCode = (domainCode == null || domainCode.isBlank()) ? null : domainCode.trim();
        this.userContext = userContext == null ? Map.of() : Collections.unmodifiableMap(userContext);
        this.sseSink = Sinks.many().multicast().onBackpressureBuffer();
    }

    public void setTraceId(String traceId) {
        if (traceId != null && !traceId.isBlank()) {
            this.traceId = traceId.trim();
        }
    }

    /**
     * Returns the exact per-turn {@code traceId} when bound, falling back to {@code sessionId}.
     */
    public String resolveTraceKey() {
        return (traceId != null && !traceId.isBlank()) ? traceId : sessionId;
    }

    public void emit(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        sseSink.tryEmitNext(chunk);
    }

    /**
     * Emits a structured live execution-progress event over SSE without polluting the persisted answer text.
     */
    public void emitStep(String step, String status, String label, String detail) {
        if (step == null || step.isBlank()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("step", step);
        payload.put("status", status != null ? status : "running");
        payload.put("label", label != null ? label : step);
        if (detail != null && !detail.isBlank()) {
            payload.put("detail", detail);
        }
        payload.put("ts", System.currentTimeMillis());
        emit("\n" + STEP_PROGRESS_START + JSON.toJSONString(payload) + STEP_PROGRESS_END + "\n");
    }

    public void complete() {
        sseSink.tryEmitComplete();
    }

    public void recordSqlTurn(String effectiveQuery, SemanticQueryDSL dsl) {
        sqlCalled.set(true);
        if (effectiveQuery != null && !effectiveQuery.isBlank()) {
            this.lastEffectiveQuery = effectiveQuery.trim();
        }
        if (dsl != null) {
            this.lastDsl = dsl;
        }
    }

    public void markSnapshotPersisted() {
        snapshotPersisted.set(true);
    }

    public boolean isSnapshotPersisted() {
        return snapshotPersisted.get();
    }

    public void appendHostAnswer(String delta) {
        if (delta != null && !delta.isEmpty()) {
            hostAnswerBuffer.append(delta);
        }
    }

    public String getHostAnswer() {
        return hostAnswerBuffer.toString().trim();
    }

    public String getLastEffectiveQueryOrDefault(String defaultQuery) {
        return (lastEffectiveQuery != null && !lastEffectiveQuery.isBlank())
                ? lastEffectiveQuery
                : defaultQuery;
    }

    public String resolveTurnType() {
        return sqlCalled.get() ? "SQL" : "CHITCHAT";
    }
}
