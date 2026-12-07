package io.opendataagent.semantic.pipeline;

import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Immutable server-compiled SQL execution plan produced exclusively by {@link SemanticQueryPipeline}.
 * <p>
 * Guarantees strict separation between LLM output ({@link SemanticQueryDSL}) and executable SQL:
 * the exact SQL, bound JDBC parameters, datasource code, and EXPLAIN cost/rows shown during HITL
 * approval are the exact immutable artifact executed on the isolated read-only pool (TOCTOU-free,
 * single-use via CAS {@link #tryConsume()}).
 */
@Getter
public final class CompiledQueryPlan {

    private final String planId;
    private final String sessionId;
    private final String question;
    private final IntentResult.IntentType intent;
    private final SemanticQueryDSL semanticDsl;
    private final String dslJson;
    private final EnrichedQueryDSL enrichedDsl;
    private final String datasourceCode;
    private final String sql;
    private final List<Object> params;
    private final double explainTotalCost;
    private final long explainPlanRows;
    private final int compileAttempts;
    private final long createdAtMs;
    private final AtomicBoolean consumed = new AtomicBoolean(false);

    public CompiledQueryPlan(
            String sessionId,
            String question,
            IntentResult.IntentType intent,
            SemanticQueryDSL semanticDsl,
            String dslJson,
            EnrichedQueryDSL enrichedDsl,
            String datasourceCode,
            String sql,
            List<Object> params,
            double explainTotalCost,
            long explainPlanRows,
            int compileAttempts) {
        this.planId = UUID.randomUUID().toString();
        this.sessionId = sessionId;
        this.question = question;
        this.intent = intent;
        this.semanticDsl = semanticDsl;
        this.dslJson = dslJson;
        this.enrichedDsl = enrichedDsl;
        this.datasourceCode = datasourceCode;
        this.sql = sql;
        this.params = params == null
                ? List.of()
                : Collections.unmodifiableList(new ArrayList<>(params));
        this.explainTotalCost = explainTotalCost;
        this.explainPlanRows = explainPlanRows;
        this.compileAttempts = compileAttempts;
        this.createdAtMs = System.currentTimeMillis();
    }

    /**
     * Atomically claims this plan for execution. Prevents duplicate execution or replay.
     *
     * @return {@code true} if this caller claimed the plan; {@code false} if already executed
     */
    public boolean tryConsume() {
        return consumed.compareAndSet(false, true);
    }

    public boolean isConsumed() {
        return consumed.get();
    }
}
