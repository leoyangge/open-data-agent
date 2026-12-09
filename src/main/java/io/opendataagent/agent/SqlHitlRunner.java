package io.opendataagent.agent;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.QueryResultPayload;
import io.opendataagent.semantic.feedback.BadCaseService;
import io.opendataagent.semantic.pipeline.CompiledQueryPlan;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Deterministic SQL query + HITL confirmation runner invoked by Open Data Agent {@code call_sql_agent}
 * and Direct SQL Fast-Path.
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
public class SqlHitlRunner {

    private final SemanticQueryPipeline pipeline;
    private final SqlConfirmRegistry confirmRegistry;
    private final HostTraceRecorder traceRecorder;
    private final io.opendataagent.memory.QueryPreprocessor queryPreprocessor;
    private final BadCaseService badCaseService;
    private final DataAgentConfirmProperties confirmProperties;

    public SqlHitlRunner(
            SemanticQueryPipeline pipeline,
            SqlConfirmRegistry confirmRegistry,
            HostTraceRecorder traceRecorder,
            io.opendataagent.memory.QueryPreprocessor queryPreprocessor) {
        this(pipeline, confirmRegistry, traceRecorder, queryPreprocessor, null, null);
    }

    @Autowired
    public SqlHitlRunner(
            SemanticQueryPipeline pipeline,
            SqlConfirmRegistry confirmRegistry,
            HostTraceRecorder traceRecorder,
            io.opendataagent.memory.QueryPreprocessor queryPreprocessor,
            @Autowired(required = false) BadCaseService badCaseService,
            @Autowired(required = false) DataAgentConfirmProperties confirmProperties) {
        this.pipeline = pipeline;
        this.confirmRegistry = confirmRegistry;
        this.traceRecorder = traceRecorder;
        this.queryPreprocessor = queryPreprocessor;
        this.badCaseService = badCaseService;
        this.confirmProperties = confirmProperties;
    }

    public enum RunStatus {
        SUCCESS,
        CLARIFICATION,
        NON_BUSINESS,
        DENIED,
        FAILED
    }

    public record RunResult(
            RunStatus status,
            String llmText,
            String userSummary,
            QueryResultPayload payload,
            CompiledQueryPlan plan) {
    }

    /**
     * Runs a sub-query through the deterministic semantic pipeline + HITL gate, emitting SSE progress
     * and structured query result cards directly into {@code chatCtx}.
     */
    public String run(String query, DataAgentChatContext chatCtx) {
        return runDetailed(query, chatCtx).llmText();
    }

    public String run(String query, DataAgentChatContext chatCtx, long timeoutMs) {
        return runDetailed(query, chatCtx, timeoutMs).llmText();
    }

    /**
     * Local non-interactive execution fallback when no SSE HITL context is attached.
     */
    public String runNonInteractive(String query) {
        if (query == null || query.isBlank()) {
            return "SQL Agent 调用失败: query 为空";
        }
        return pipeline.runNonInteractive(query.trim(), null, confirmProperties);
    }

    /**
     * Detailed execution entry point used by both Host tool dispatch and Direct Fast-Path.
     */
    public RunResult runDetailed(String query, DataAgentChatContext chatCtx) {
        return runDetailed(query, chatCtx, 0L);
    }

    /**
     * Detailed execution entry point used by both Host tool dispatch and Direct Fast-Path.
     */
    public RunResult runDetailed(String query, DataAgentChatContext chatCtx, long timeoutMs) {
        String sid = chatCtx.getSessionId();
        String uid = (chatCtx.getUserId() != null && !chatCtx.getUserId().isBlank())
                ? chatCtx.getUserId()
                : "user_" + (sid.length() > 8 ? sid.substring(0, 8) : sid);

        String effectiveQuery = queryPreprocessor != null
                ? queryPreprocessor.preprocess(sid, uid, query)
                : query.trim();
        if (!effectiveQuery.equals(query.trim())) {
            traceRecorder.step(sid, "query-rewrite", "from: " + query.trim() + " -> to: " + effectiveQuery);
        }

        AgentSessionContext sqlSession = new AgentSessionContext();
        sqlSession.setSessionId(sid);
        sqlSession.setDomainCode(chatCtx.getDomainCode());
        sqlSession.setUserContext(chatCtx.getUserContext());
        sqlSession.setQuestion(effectiveQuery);

        // Stage 1: Intent + semantic metadata retrieval + ambiguity check
        SemanticQueryPipeline.PrepareOutcome prepared;
        try (var timer = startTimer(sid, "prepare-metadata", effectiveQuery)) {
            prepared = pipeline.prepare(effectiveQuery, chatCtx.getDomainCode(), sqlSession);
            if (timer != null) {
                timer.detail("status=" + prepared.status()
                        + (prepared.intentResult() != null ? ", intent=" + prepared.intentResult().getIntent() : ""));
            }
        } catch (Exception e) {
            log.warn("[Pipeline] 元数据检索准备失败 sessionId={}: {}", sid, e.getMessage());
            String msg = "语义元数据准备失败: " + e.getMessage();
            return new RunResult(RunStatus.FAILED, msg, msg, null, null);
        }

        if (prepared.status() == SemanticQueryPipeline.PrepareStatus.NON_BUSINESS) {
            String msg = "该问题属于非业务数据查询，无需查库，请直接用自然语言回复用户。";
            return new RunResult(RunStatus.NON_BUSINESS, msg, msg, null, null);
        }
        if (prepared.status() == SemanticQueryPipeline.PrepareStatus.NEEDS_CLARIFICATION) {
            String clarifyMsg = prepared.formatClarificationMessage();
            traceRecorder.step(sid, "clarification-requested", clarifyMsg);
            return new RunResult(RunStatus.CLARIFICATION, clarifyMsg, clarifyMsg, null, null);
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
            String msg = "语义查询编译异常: " + e.getMessage();
            return new RunResult(RunStatus.FAILED, msg, msg, null, null);
        }

        if (!compiled.success()) {
            String msg = "查询编译未通过（" + compiled.failureStage() + "）: " + compiled.failureReason();
            return new RunResult(RunStatus.FAILED, msg, msg, null, null);
        }

        CompiledQueryPlan plan = compiled.plan();
        traceRecorder.sql(sid, plan.getSql());

        // Stage 3: Smart / manual HITL gate bound strictly to immutable CompiledQueryPlan
        long effectiveTimeoutMs = timeoutMs > 0 ? timeoutMs : confirmRegistry.getTimeoutMs();
        boolean approved = evaluateAndAwaitConfirm(plan, chatCtx, effectiveTimeoutMs);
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
            String cancel = SqlConfirmTexts.cancelledByUser();
            chatCtx.emit(cancel);
            return new RunResult(RunStatus.DENIED, cancel, cancel, null, plan);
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
            return new RunResult(RunStatus.FAILED, exec.error(), exec.error(), null, plan);
        }

        // Stage 5: Emit structured UI card and persist semantic snapshot for multi-turn follow-ups
        chatCtx.recordSqlTurn(effectiveQuery, plan.getSemanticDsl());
        QueryResultPayload payload = QueryResultPayload.fromSession(sqlSession, pipeline.getDbMaxRows());
        if (payload != null) {
            chatCtx.emit("\n" + QueryResultPayload.START_MARKER
                    + JSON.toJSONString(payload)
                    + QueryResultPayload.END_MARKER + "\n");
        }
        if (queryPreprocessor != null && plan.getSemanticDsl() != null) {
            queryPreprocessor.rememberSnapshotOnly(
                    sid, query.trim(), effectiveQuery, plan.getSemanticDsl());
            chatCtx.markSnapshotPersisted();
            log.info("[Multi-Turn] 已更新会话语义快照 sessionId={}, dslMetrics={}",
                    sid, plan.getSemanticDsl().resolveMetrics());
        }

        String summary = formatDeterministicSummary(payload, plan);
        return new RunResult(RunStatus.SUCCESS, exec.llmSummaryText(), summary, payload, plan);
    }

    /**
     * Produces a concise, zero-hallucination Chinese summary directly from executed rows and metadata
     * for instant fast-path replies (0ms, 0 LLM tokens; frontend renders full charts/tables/formulas).
     */
    static String formatDeterministicSummary(QueryResultPayload payload, CompiledQueryPlan plan) {
        if (payload == null || payload.getRowCount() == 0) {
            return "查询完成，当前条件下暂无匹配数据。";
        }
        List<String> cols = payload.getColumns() == null ? List.of() : payload.getColumns();
        List<Map<String, Object>> rows = payload.getRows() == null ? List.of() : payload.getRows();

        Map<String, QueryResultPayload.MetricFormulaCard> metricMeta = new HashMap<>();
        if (payload.getMetricDefinitions() != null) {
            for (var card : payload.getMetricDefinitions()) {
                if (card != null && card.getMetricCode() != null) {
                    metricMeta.put(card.getMetricCode(), card);
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        boolean isDetail = plan != null && plan.getEnrichedDsl() != null && plan.getEnrichedDsl().isDetailQuery();

        if (rows.size() == 1 && !isDetail) {
            sb.append("查询完成，结果如下：\n");
            Map<String, Object> row = rows.get(0);
            for (String col : cols) {
                var card = metricMeta.get(col);
                String label = (card != null && card.getMetricName() != null && !card.getMetricName().isBlank())
                        ? card.getMetricName() : col;
                String unit = (card != null && card.getUnit() != null && !card.getUnit().isBlank())
                        ? " " + card.getUnit().trim() : "";
                Object val = row.get(col);
                sb.append("- ").append(label).append("：").append(val == null ? "-" : val).append(unit).append("\n");
            }
            return sb.toString().trim();
        }

        if (isDetail) {
            sb.append("查询完成，共返回 ").append(payload.getRowCount()).append(" 条明细记录。");
            if (payload.getTruncationNotice() != null && !payload.getTruncationNotice().isBlank()) {
                sb.append("\n注意：").append(payload.getTruncationNotice());
            }
            sb.append("\n（完整明细表格与 CSV 导出请查看下方数据卡片）");
            return sb.toString();
        }

        sb.append("查询完成，共返回 ").append(payload.getRowCount()).append(" 条分组数据：");
        String labelCol = cols.isEmpty() ? null : cols.get(0);
        int summarizedMetrics = 0;
        for (int cIdx = (cols.size() > 1 ? 1 : 0); cIdx < cols.size() && summarizedMetrics < 3; cIdx++) {
            String col = cols.get(cIdx);
            BigDecimal maxVal = null;
            BigDecimal minVal = null;
            String maxLabel = null;
            String minLabel = null;
            for (Map<String, Object> r : rows) {
                BigDecimal num = toBigDecimal(r.get(col));
                if (num == null) {
                    continue;
                }
                String seg = labelCol != null ? String.valueOf(r.get(labelCol)) : "";
                if (maxVal == null || num.compareTo(maxVal) > 0) {
                    maxVal = num;
                    maxLabel = seg;
                }
                if (minVal == null || num.compareTo(minVal) < 0) {
                    minVal = num;
                    minLabel = seg;
                }
            }
            if (maxVal != null) {
                var card = metricMeta.get(col);
                String label = (card != null && card.getMetricName() != null && !card.getMetricName().isBlank())
                        ? card.getMetricName() : col;
                String unit = (card != null && card.getUnit() != null && !card.getUnit().isBlank())
                        ? card.getUnit().trim() : "";
                sb.append("\n- ").append(label).append("：最高 ")
                        .append(maxLabel).append(" (").append(maxVal.stripTrailingZeros().toPlainString()).append(unit).append(")")
                        .append("，最低 ")
                        .append(minLabel).append(" (").append(minVal.stripTrailingZeros().toPlainString()).append(unit).append(")");
                summarizedMetrics++;
            }
        }
        if (payload.getTruncationNotice() != null && !payload.getTruncationNotice().isBlank()) {
            sb.append("\n注意：").append(payload.getTruncationNotice());
        }
        sb.append("\n（详细图表、计算口径与可排序表格请查看下方数据卡片）");
        return sb.toString();
    }

    private static BigDecimal toBigDecimal(Object val) {
        if (val == null) {
            return null;
        }
        if (val instanceof BigDecimal bd) {
            return bd;
        }
        if (val instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        try {
            String s = String.valueOf(val).trim();
            return s.isEmpty() ? null : new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean evaluateAndAwaitConfirm(CompiledQueryPlan plan, DataAgentChatContext chatCtx, long timeoutMs) {
        String sid = chatCtx.getSessionId();
        DataAgentConfirmProperties.SmartHitlDecision decision = confirmProperties != null
                ? confirmProperties.evaluate(
                        plan.getEnrichedDsl(),
                        plan.getExplainTotalCost(),
                        plan.getExplainPlanRows())
                : new DataAgentConfirmProperties.SmartHitlDecision(false, "默认自动放行");

        if (!decision.requireConfirm()) {
            log.info("[HITL-Smart] 自动放行 sessionId={}, planId={}, reason={}",
                    sid, plan.getPlanId(), decision.reason());
            traceRecorder.step(sid, "hitl-smart-pass", decision.reason());
            chatCtx.emit("\n========== [SQL智能放行] " + decision.reason() + " ==========\n");
            return true;
        }

        String confirmId = plan.getPlanId();
        chatCtx.emit(SqlConfirmTexts.formatPending(sid, confirmId, plan.getSql()));

        PendingSqlConfirm pending = new PendingSqlConfirm(sid, confirmId, plan);
        confirmRegistry.put(pending);
        try {
            long effectiveTimeoutMs = timeoutMs > 0 ? timeoutMs : confirmRegistry.getTimeoutMs();
            return waitDecision(pending, chatCtx, effectiveTimeoutMs);
        } finally {
            confirmRegistry.remove(confirmId);
        }
    }

    /**
     * Blocks awaiting user approval; timeout or interruption is treated as denial.
     */
    boolean waitDecision(PendingSqlConfirm pending, DataAgentChatContext chatCtx, long timeoutMs) {
        HostTraceRecorder.TimedStep timer = startTimer(chatCtx.getSessionId(), "hitl-wait", null);
        try {
            boolean approved = pending.getDecision().get(timeoutMs, TimeUnit.MILLISECONDS);
            if (timer != null) {
                timer.detail(approved ? "approved" : "user denied");
            }
            traceRecorder.hitl(chatCtx.getSessionId(), approved, approved ? null : "user denied");
            chatCtx.emit(SqlConfirmTexts.formatResult(approved, approved ? null : "user denied"));
            return approved;
        } catch (TimeoutException e) {
            if (timer != null) {
                timer.detail("timeout");
            }
            pending.getDecision().complete(false);
            traceRecorder.hitl(chatCtx.getSessionId(), false, "timeout");
            chatCtx.emit(SqlConfirmTexts.formatResult(false, "timeout"));
            return false;
        } catch (Exception e) {
            if (timer != null) {
                timer.detail("error: " + e.getMessage());
            }
            pending.getDecision().complete(false);
            traceRecorder.hitl(chatCtx.getSessionId(), false, e.getMessage());
            chatCtx.emit(SqlConfirmTexts.formatResult(false, e.getMessage()));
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
