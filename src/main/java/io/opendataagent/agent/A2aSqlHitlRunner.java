package io.opendataagent.agent;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.A2aHostConfirmProperties;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.QueryResultPayload;
import io.opendataagent.semantic.feedback.BadCaseService;
import io.opendataagent.semantic.pipeline.CompiledQueryPlan;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Deterministic SQL query + HITL confirmation runner invoked by Host {@code call_sql_agent}.
 * <p>
 * Executes the entire server-side pipeline via {@link SemanticQueryPipeline}:
 * <ol>
 *   <li>Query contextual rewrite ({@link io.opendataagent.memory.QueryPreprocessor})</li>
 *   <li>Intent classification, semantic metadata recall, and ambiguity clarification</li>
 *   <li>DSL generation with closed-loop server compilation retry (validate -> enrich -> translate -> AST safety -> PG EXPLAIN)</li>
 *   <li>Smart/manual HITL confirmation directly bound to the immutable {@link CompiledQueryPlan}</li>
 *   <li>Read-only JDBC execution, structured {@code [QUERY_RESULT_JSON]} emission, and Redis snapshot update</li>
 * </ol>
 */
@Slf4j
@Component
public class A2aSqlHitlRunner {

    private final SemanticQueryPipeline pipeline;
    private final A2aSqlConfirmRegistry confirmRegistry;
    private final HostTraceRecorder traceRecorder;
    private final io.opendataagent.memory.QueryPreprocessor queryPreprocessor;
    private final BadCaseService badCaseService;
    private final A2aHostConfirmProperties confirmProperties;

    public A2aSqlHitlRunner(
            SemanticQueryPipeline pipeline,
            A2aSqlConfirmRegistry confirmRegistry,
            HostTraceRecorder traceRecorder,
            io.opendataagent.memory.QueryPreprocessor queryPreprocessor) {
        this(pipeline, confirmRegistry, traceRecorder, queryPreprocessor, null, null);
    }

    @Autowired
    public A2aSqlHitlRunner(
            SemanticQueryPipeline pipeline,
            A2aSqlConfirmRegistry confirmRegistry,
            HostTraceRecorder traceRecorder,
            io.opendataagent.memory.QueryPreprocessor queryPreprocessor,
            @Autowired(required = false) BadCaseService badCaseService,
            @Autowired(required = false) A2aHostConfirmProperties confirmProperties) {
        this.pipeline = pipeline;
        this.confirmRegistry = confirmRegistry;
        this.traceRecorder = traceRecorder;
        this.queryPreprocessor = queryPreprocessor;
        this.badCaseService = badCaseService;
        this.confirmProperties = confirmProperties;
    }

    /**
     * Runs a sub-query through the deterministic semantic pipeline + HITL gate, emitting SSE progress
     * and structured query result cards directly into {@code hostCtx}.
     *
     * @param query     sub-question from Host Agent
     * @param hostCtx   Host SSE chat context
     * @param timeoutMs reserved execution phase timeout
     * @return concise formatted tool result text for the Host Agent to synthesize the final answer
     */
    public String run(String query, A2aHostChatContext hostCtx, long timeoutMs) {
        String sid = hostCtx.getSessionId();
        String uid = (hostCtx.getUserId() != null && !hostCtx.getUserId().isBlank())
                ? hostCtx.getUserId()
                : "user_" + (sid.length() > 8 ? sid.substring(0, 8) : sid);

        String effectiveQuery = queryPreprocessor != null
                ? queryPreprocessor.preprocess(sid, uid, query)
                : query.trim();
        if (!effectiveQuery.equals(query.trim())) {
            traceRecorder.step(sid, "query-rewrite", "from: " + query.trim() + " -> to: " + effectiveQuery);
        }

        AgentSessionContext sqlSession = new AgentSessionContext();
        sqlSession.setSessionId(sid);
        sqlSession.setDomainCode(hostCtx.getDomainCode());
        sqlSession.setUserContext(hostCtx.getUserContext());
        sqlSession.setQuestion(effectiveQuery);

        // Stage 1: Intent + semantic metadata retrieval + ambiguity check
        SemanticQueryPipeline.PrepareOutcome prepared;
        try (var timer = startTimer(sid, "prepare-metadata", effectiveQuery)) {
            prepared = pipeline.prepare(effectiveQuery, hostCtx.getDomainCode(), sqlSession);
            if (timer != null) {
                timer.detail("status=" + prepared.status()
                        + (prepared.intentResult() != null ? ", intent=" + prepared.intentResult().getIntent() : ""));
            }
        } catch (Exception e) {
            log.warn("[Pipeline] 元数据检索准备失败 sessionId={}: {}", sid, e.getMessage());
            return "语义元数据准备失败: " + e.getMessage();
        }

        if (prepared.status() == SemanticQueryPipeline.PrepareStatus.NON_BUSINESS) {
            return "该问题属于非业务数据查询，无需查库，请直接用自然语言回复用户。";
        }
        if (prepared.status() == SemanticQueryPipeline.PrepareStatus.NEEDS_CLARIFICATION) {
            String clarifyMsg = prepared.formatClarificationMessage();
            traceRecorder.step(sid, "clarification-requested", clarifyMsg);
            return clarifyMsg;
        }

        // Stage 2: DSL generation + deterministic compile/validate/enrich/translate/AST/EXPLAIN with retry
        IntentResult.IntentType intentType = prepared.intentResult() != null
                ? IntentResult.parseIntentType(prepared.intentResult().getIntent())
                : IntentResult.IntentType.METRIC_QUERY;

        SemanticQueryPipeline.CompileOutcome compiled;
        try (var timer = startTimer(sid, "compile-semantic-sql", intentType.name())) {
            compiled = pipeline.compileWithRetry(
                    effectiveQuery,
                    intentType,
                    prepared.candidate(),
                    prepared.candidateContext(),
                    sqlSession);
            if (timer != null) {
                if (compiled.success()) {
                    CompiledQueryPlan plan = compiled.plan();
                    timer.detail("attempts=" + plan.getCompileAttempts()
                            + ", ds=" + plan.getDatasourceCode()
                            + ", cost=" + plan.getExplainTotalCost()
                            + ", rows=" + plan.getExplainPlanRows());
                } else {
                    timer.detail("failed@" + compiled.failureStage() + ": " + compiled.failureReason());
                }
            }
        } catch (Exception e) {
            log.warn("[Pipeline] 编译异常 sessionId={}: {}", sid, e.getMessage());
            return "语义查询编译异常: " + e.getMessage();
        }

        if (!compiled.success()) {
            return "查询编译未通过（" + compiled.failureStage() + "）: " + compiled.failureReason();
        }

        CompiledQueryPlan plan = compiled.plan();
        traceRecorder.sql(sid, plan.getSql());

        // Stage 3: Smart / manual HITL gate bound strictly to immutable CompiledQueryPlan
        boolean approved = evaluateAndAwaitConfirm(plan, hostCtx);
        if (!approved) {
            if (badCaseService != null) {
                badCaseService.recordAsync(
                        sid,
                        effectiveQuery,
                        plan.getIntent().name(),
                        plan.getDslJson(),
                        plan.getSql(),
                        "HITL_DENIED",
                        "用户拒绝或确认超时取消执行SQL");
            }
            String cancel = A2aSqlConfirmTexts.cancelledByUser();
            hostCtx.emit(cancel);
            return cancel;
        }

        // Stage 4: Execute immutable server-compiled plan on isolated read-only pool
        SemanticQueryPipeline.ExecutionOutcome exec;
        try (var timer = startTimer(sid, "execute-sql", plan.getDatasourceCode())) {
            exec = pipeline.executePlan(plan, sqlSession);
            if (timer != null) {
                timer.detail(exec.success() ? "rows=" + exec.rows().size() : "error=" + exec.error());
            }
        }

        if (!exec.success()) {
            return exec.error();
        }

        // Stage 5: Emit structured UI card and persist semantic snapshot for multi-turn follow-ups
        hostCtx.recordSqlTurn(effectiveQuery, plan.getSemanticDsl());
        QueryResultPayload payload = QueryResultPayload.fromSession(sqlSession, pipeline.getDbMaxRows());
        if (payload != null) {
            hostCtx.emit("\n" + QueryResultPayload.START_MARKER
                    + JSON.toJSONString(payload)
                    + QueryResultPayload.END_MARKER + "\n");
        }
        if (queryPreprocessor != null && plan.getSemanticDsl() != null) {
            queryPreprocessor.rememberSnapshotOnly(
                    sid, query.trim(), effectiveQuery, plan.getSemanticDsl());
            log.info("[Multi-Turn] 已更新会话语义快照 sessionId={}, dslMetrics={}",
                    sid, plan.getSemanticDsl().resolveMetrics());
        }

        return exec.llmSummaryText();
    }

    private boolean evaluateAndAwaitConfirm(CompiledQueryPlan plan, A2aHostChatContext hostCtx) {
        String sid = hostCtx.getSessionId();
        A2aHostConfirmProperties.SmartHitlDecision decision = confirmProperties != null
                ? confirmProperties.evaluate(
                        plan.getEnrichedDsl(),
                        plan.getExplainTotalCost(),
                        plan.getExplainPlanRows())
                : new A2aHostConfirmProperties.SmartHitlDecision(false, "默认自动放行");

        if (!decision.requireConfirm()) {
            log.info("[HITL-Smart] 自动放行 sessionId={}, planId={}, reason={}",
                    sid, plan.getPlanId(), decision.reason());
            traceRecorder.step(sid, "hitl-smart-pass", decision.reason());
            hostCtx.emit("\n========== [SQL智能放行] " + decision.reason() + " ==========\n");
            return true;
        }

        String confirmId = plan.getPlanId();
        hostCtx.emit(A2aSqlConfirmTexts.formatPending(sid, confirmId, plan.getSql()));

        PendingSqlConfirm pending = new PendingSqlConfirm(sid, confirmId, plan);
        confirmRegistry.put(pending);
        try {
            return waitDecision(pending, hostCtx, confirmRegistry.getTimeoutMs());
        } finally {
            confirmRegistry.remove(confirmId);
        }
    }

    /**
     * Blocks awaiting user approval; timeout or interruption is treated as denial.
     */
    boolean waitDecision(PendingSqlConfirm pending, A2aHostChatContext hostCtx, long timeoutMs) {
        HostTraceRecorder.TimedStep timer = startTimer(hostCtx.getSessionId(), "hitl-wait", null);
        try {
            boolean approved = pending.getDecision().get(timeoutMs, TimeUnit.MILLISECONDS);
            if (timer != null) {
                timer.detail(approved ? "approved" : "user denied");
            }
            traceRecorder.hitl(hostCtx.getSessionId(), approved, approved ? null : "user denied");
            hostCtx.emit(A2aSqlConfirmTexts.formatResult(approved, approved ? null : "user denied"));
            return approved;
        } catch (TimeoutException e) {
            if (timer != null) {
                timer.detail("timeout");
            }
            pending.getDecision().complete(false);
            traceRecorder.hitl(hostCtx.getSessionId(), false, "timeout");
            hostCtx.emit(A2aSqlConfirmTexts.formatResult(false, "timeout"));
            return false;
        } catch (Exception e) {
            if (timer != null) {
                timer.detail("error: " + e.getMessage());
            }
            pending.getDecision().complete(false);
            traceRecorder.hitl(hostCtx.getSessionId(), false, e.getMessage());
            hostCtx.emit(A2aSqlConfirmTexts.formatResult(false, e.getMessage()));
            return false;
        } finally {
            if (timer != null) {
                timer.close();
            }
        }
    }

    private HostTraceRecorder.TimedStep startTimer(String sid, String name, String detail) {
        return traceRecorder != null ? traceRecorder.timedStep(sid, name, detail) : null;
    }
}
