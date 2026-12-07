package io.opendataagent.agent;

import io.opendataagent.semantic.pipeline.CompiledQueryPlan;
import lombok.Getter;

import java.util.concurrent.CompletableFuture;

/**
 * Pending HITL confirmation snapshot bound to an immutable {@link CompiledQueryPlan}.
 */
@Getter
public class PendingSqlConfirm {

    private final String sessionId;
    private final String confirmId;
    private final CompiledQueryPlan plan;
    private final CompletableFuture<Boolean> decision;
    private final long createdAtMs;

    /**
     * Constructs a pending SQL confirmation bound to the immutable server-compiled plan.
     *
     * @param sessionId session ID
     * @param confirmId confirmation ID (matches planId; echoed back by client)
     * @param plan      immutable server-compiled query plan
     */
    public PendingSqlConfirm(
            String sessionId,
            String confirmId,
            CompiledQueryPlan plan) {
        this.sessionId = sessionId;
        this.confirmId = confirmId;
        this.plan = plan;
        this.decision = new CompletableFuture<>();
        this.createdAtMs = System.currentTimeMillis();
    }
}
