package io.opendataagent.agent;

import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import lombok.Getter;
import reactor.core.publisher.Sinks;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-request SSE bridge and turn trace context for the Host Agent.
 */
@Getter
public class A2aHostChatContext {

    private final String sessionId;
    private final String userId;
    private final String domainCode;
    private final Map<String, String> userContext;
    private final Sinks.Many<String> sseSink;

    private final AtomicBoolean sqlCalled = new AtomicBoolean(false);
    private final AtomicBoolean externalCalled = new AtomicBoolean(false);
    private final AtomicBoolean snapshotPersisted = new AtomicBoolean(false);
    private volatile String lastEffectiveQuery;
    private volatile SemanticQueryDSL lastDsl;
    private final StringBuffer hostAnswerBuffer = new StringBuffer();

    public A2aHostChatContext(String sessionId) {
        this(sessionId, null, null, Map.of());
    }

    public A2aHostChatContext(String sessionId, String userId) {
        this(sessionId, userId, null, Map.of());
    }

    public A2aHostChatContext(String sessionId,
                              String userId,
                              String domainCode,
                              Map<String, String> userContext) {
        this.sessionId = sessionId;
        this.userId = userId;
        this.domainCode = (domainCode == null || domainCode.isBlank()) ? null : domainCode.trim();
        this.userContext = userContext == null ? Map.of() : Collections.unmodifiableMap(userContext);
        this.sseSink = Sinks.many().multicast().onBackpressureBuffer();
    }

    public void emit(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        sseSink.tryEmitNext(chunk);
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

    public void recordExternalCall() {
        externalCalled.set(true);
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
        boolean sql = sqlCalled.get();
        boolean ext = externalCalled.get();
        if (sql && ext) {
            return "MIXED";
        }
        if (sql) {
            return "SQL";
        }
        if (ext) {
            return "EXTERNAL";
        }
        return "CHITCHAT";
    }
}
