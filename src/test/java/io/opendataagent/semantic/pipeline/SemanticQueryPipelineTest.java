package io.opendataagent.semantic.pipeline;

import io.opendataagent.agent.DataAgentChatContext;
import io.opendataagent.agent.SqlConfirmRegistry;
import io.opendataagent.agent.SqlHitlRunner;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.DataAgentTraceProperties;
import io.opendataagent.config.BusinessDataSourceProperties;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.semantic.clarify.QueryClarificationService;
import io.opendataagent.semantic.feedback.BadCaseService;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.validator.SemanticDslValidator;
import io.opendataagent.tools.CandidateContextTool;
import io.opendataagent.tools.DslGenerationTool;
import io.opendataagent.tools.EnrichmentTool;
import io.opendataagent.tools.IntentTool;
import io.opendataagent.tools.RetrievalTool;
import io.opendataagent.tools.SqlExecuteTool;
import io.opendataagent.tools.TranslationTool;
import io.opendataagent.tools.ValidationTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SemanticQueryPipelineTest {

    @Mock private IntentTool intentTool;
    @Mock private RetrievalTool retrievalTool;
    @Mock private CandidateContextTool candidateContextTool;
    @Mock private DslGenerationTool dslGenerationTool;
    @Mock private ValidationTool validationTool;
    @Mock private EnrichmentTool enrichmentTool;
    @Mock private TranslationTool translationTool;
    @Mock private SqlExecuteTool sqlExecuteTool;
    @Mock private BadCaseService badCaseService;

    private HostTraceRecorder traceRecorder;
    private SemanticQueryPipeline pipeline;

    @BeforeEach
    void setUp() {
        traceRecorder = new HostTraceRecorder(new DataAgentTraceProperties());
        BusinessDataSourceProperties bizProps = new BusinessDataSourceProperties();
        bizProps.setMaxRows(500);
        pipeline = new SemanticQueryPipeline(
                intentTool,
                retrievalTool,
                candidateContextTool,
                dslGenerationTool,
                validationTool,
                enrichmentTool,
                translationTool,
                sqlExecuteTool,
                null,
                badCaseService,
                null,
                bizProps,
                new QueryClarificationService());
    }

    @Test
    void compileRetriesWithFeedbackAndExecutesImmutablePlanOnce() {
        SemanticQueryDSL badDsl = new SemanticQueryDSL();
        badDsl.setEntity("work_order");
        badDsl.setMetric("wrong_metric");

        SemanticQueryDSL goodDsl = new SemanticQueryDSL();
        goodDsl.setEntity("work_order");
        goodDsl.setMetric("total_output");

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDatasourceCode("default");
        enriched.setMainEntity("work_order");
        enriched.setMainPhysicalTable("work_orders");

        when(dslGenerationTool.generateWithFeedback(anyString(), eq(IntentResult.IntentType.METRIC_QUERY), anyString(), anyList()))
                .thenReturn(badDsl)
                .thenReturn(goodDsl);
        when(validationTool.validate(badDsl, IntentResult.IntentType.METRIC_QUERY))
                .thenReturn(new SemanticDslValidator.ValidationResult(false, List.of("指标不存在: wrong_metric")));
        when(validationTool.validate(goodDsl, IntentResult.IntentType.METRIC_QUERY))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));
        when(enrichmentTool.enrich(eq(goodDsl), any(), anyMap())).thenReturn(enriched);
        when(translationTool.translate(enriched))
                .thenReturn(new DslTranslator.TranslatedSql("SELECT SUM(work_orders.actual_qty) AS \"total_output\" FROM \"work_orders\"", List.of()));
        when(sqlExecuteTool.explainSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(new SqlExecuteTool.ExplainResult(true, "ok", 18.5, 1L));
        when(sqlExecuteTool.executeSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(List.of(Map.of("total_output", 12500)));

        AgentSessionContext session = new AgentSessionContext();
        session.setSessionId("sess-retry");
        session.setQuestion("总产量是多少？");

        var compile = pipeline.compileWithRetry(
                "总产量是多少？", IntentResult.IntentType.METRIC_QUERY, new DslCandidate(), "candidate-ctx", session);

        assertTrue(compile.success());
        CompiledQueryPlan plan = compile.plan();
        assertNotNull(plan);
        assertEquals(2, plan.getCompileAttempts());
        assertEquals(18.5, plan.getExplainTotalCost(), 0.01);

        // Verify feedback from 1st failed attempt was fed into 2nd generation call
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DslGenerationTool.AttemptFeedback>> fbCaptor = ArgumentCaptor.forClass(List.class);
        verify(dslGenerationTool, times(2))
                .generateWithFeedback(eq("总产量是多少？"), eq(IntentResult.IntentType.METRIC_QUERY), eq("candidate-ctx"), fbCaptor.capture());
        assertEquals(1, fbCaptor.getAllValues().get(1).size());
        assertEquals("VALIDATE_DSL_FAILED", fbCaptor.getAllValues().get(1).get(0).stage());

        // First execution succeeds
        var exec1 = pipeline.executePlan(plan, session);
        assertTrue(exec1.success());
        assertEquals(1, exec1.rows().size());
        assertTrue(exec1.llmSummaryText().contains("12500"));

        // Second execution of same plan is blocked by CAS single-use guard
        var exec2 = pipeline.executePlan(plan, session);
        assertFalse(exec2.success());
        assertTrue(exec2.error().contains("已被消费"));
        verify(sqlExecuteTool, times(1)).executeSql(anyString(), anyString(), anyList(), any());
    }

    @Test
    void prepareShortCircuitsNonBusinessAndAmbiguousQuestions() {
        IntentResult chatIntent = new IntentResult();
        chatIntent.setIntent("NON_BUSINESS");
        when(intentTool.classify("你好")).thenReturn(chatIntent);

        var nonBiz = pipeline.prepare("你好", "manufacturing", new AgentSessionContext());
        assertEquals(SemanticQueryPipeline.PrepareStatus.NON_BUSINESS, nonBiz.status());
        verify(retrievalTool, never()).retrieve(anyString(), any());

        // Ambiguous "查产量" matching multiple competing metrics triggers clarification
        IntentResult metricIntent = new IntentResult();
        metricIntent.setIntent("METRIC_QUERY");
        when(intentTool.classify("查产量")).thenReturn(metricIntent);

        DslMetric m1 = new DslMetric();
        m1.setMetricCode("total_output");
        m1.setMetricName("总产量");
        DslMetric m2 = new DslMetric();
        m2.setMetricCode("good_output");
        m2.setMetricName("良品产量");
        DslCandidate cand = new DslCandidate();
        cand.setMetrics(List.of(m1, m2));
        when(retrievalTool.retrieve("查产量", "manufacturing")).thenReturn(cand);
        when(candidateContextTool.buildCandidateContext(cand)).thenReturn("ctx");

        var clarify = pipeline.prepare("查产量", "manufacturing", new AgentSessionContext());
        assertEquals(SemanticQueryPipeline.PrepareStatus.NEEDS_CLARIFICATION, clarify.status());
        assertTrue(clarify.formatClarificationMessage().contains("总产量"));
        assertTrue(clarify.formatClarificationMessage().contains("良品产量"));
    }

    @Test
    void hitlRunnerSmartPassesLowCostPlanAndEmitsStructuredResultCard() {
        IntentResult metricIntent = new IntentResult();
        metricIntent.setIntent("METRIC_QUERY");
        when(intentTool.classify("总产量是多少？")).thenReturn(metricIntent);

        DslMetric totalOutput = new DslMetric();
        totalOutput.setMetricCode("total_output");
        totalOutput.setMetricName("总产量");
        DslCandidate cand = new DslCandidate();
        cand.setMetrics(List.of(totalOutput));

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity("work_order");
        dsl.setMetric("total_output");

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDatasourceCode("default");
        enriched.setMainEntity("work_order");
        enriched.setMainPhysicalTable("work_orders");

        when(retrievalTool.retrieve("总产量是多少？", "manufacturing")).thenReturn(cand);
        when(candidateContextTool.buildCandidateContext(cand)).thenReturn("ctx");
        when(dslGenerationTool.generateWithFeedback(anyString(), any(), anyString(), anyList())).thenReturn(dsl);
        when(validationTool.validate(dsl, IntentResult.IntentType.METRIC_QUERY))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));
        when(enrichmentTool.enrich(eq(dsl), eq(cand), anyMap())).thenReturn(enriched);
        when(translationTool.translate(enriched))
                .thenReturn(new DslTranslator.TranslatedSql("SELECT SUM(work_orders.actual_qty) AS \"total_output\" FROM \"work_orders\"", List.of()));
        when(sqlExecuteTool.explainSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(new SqlExecuteTool.ExplainResult(true, "ok", 12.0, 1L));
        when(sqlExecuteTool.executeSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(List.of(Map.of("total_output", 9900)));

        DataAgentConfirmProperties confirmProps = new DataAgentConfirmProperties();
        confirmProps.setEnabled(true);
        confirmProps.setMode("smart");

        SqlHitlRunner runner = new SqlHitlRunner(
                pipeline,
                new SqlConfirmRegistry(confirmProps),
                traceRecorder,
                null,
                badCaseService,
                confirmProps);

        DataAgentChatContext hostCtx = new DataAgentChatContext("sid-1", "u1", "manufacturing", Map.of());
        traceRecorder.start("sid-1", "总产量是多少？");
        String result = runner.run("总产量是多少？", hostCtx, 30_000L);

        assertTrue(result.contains("9900"));
        assertEquals(dsl, hostCtx.getLastDsl());
        assertEquals("SELECT SUM(work_orders.actual_qty) AS \"total_output\" FROM \"work_orders\"",
                traceRecorder.get("sid-1").getSql());
    }

    @Test
    void hitlRunnerBlocksHighCostPlanUntilManualDecisionAndHonorsDenial() throws Exception {
        IntentResult detailIntent = new IntentResult();
        detailIntent.setIntent("DETAIL_QUERY");
        when(intentTool.classify("列出全部工单明细")).thenReturn(detailIntent);

        DslCandidate cand = new DslCandidate();
        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity("work_order");
        dsl.setLimit(500);

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDatasourceCode("default");
        enriched.setMainEntity("work_order");
        enriched.setMainPhysicalTable("work_orders");
        enriched.setDetailQuery(true);
        enriched.setLimit(500);

        when(retrievalTool.retrieve("列出全部工单明细", "manufacturing")).thenReturn(cand);
        when(candidateContextTool.buildCandidateContext(cand)).thenReturn("ctx");
        when(dslGenerationTool.generateWithFeedback(anyString(), any(), anyString(), anyList())).thenReturn(dsl);
        when(validationTool.validate(dsl, IntentResult.IntentType.DETAIL_QUERY))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));
        when(enrichmentTool.enrich(eq(dsl), eq(cand), anyMap())).thenReturn(enriched);
        when(translationTool.translate(enriched))
                .thenReturn(new DslTranslator.TranslatedSql("SELECT work_orders.order_no FROM \"work_orders\" LIMIT 500", List.of()));
        when(sqlExecuteTool.explainSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(new SqlExecuteTool.ExplainResult(true, "ok", 950.0, 8000L));

        DataAgentConfirmProperties confirmProps = new DataAgentConfirmProperties();
        confirmProps.setEnabled(true);
        confirmProps.setMode("smart");
        confirmProps.setTimeoutMs(5_000L);

        SqlConfirmRegistry registry = new SqlConfirmRegistry(confirmProps);
        SqlHitlRunner runner = new SqlHitlRunner(
                pipeline, registry, traceRecorder, null, badCaseService, confirmProps);

        DataAgentChatContext hostCtx = new DataAgentChatContext("sid-deny", "u1", "manufacturing", Map.of());
        traceRecorder.start("sid-deny", "列出全部工单明细");

        // Simulate user rejecting confirmation asynchronously
        Thread denier = new Thread(() -> {
            for (int i = 0; i < 40; i++) {
                if (registry.completeBySession("sid-deny", false)) {
                    return;
                }
                try {
                    Thread.sleep(25);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        });
        denier.start();

        String result = runner.run("列出全部工单明细", hostCtx, 30_000L);
        denier.join(2_000L);

        assertTrue(result.contains("已拒绝"));
        verify(sqlExecuteTool, never()).executeSql(anyString(), anyString(), anyList(), any());
        verify(badCaseService).recordAsync(eq("sid-deny"), anyString(), anyString(), anyString(), anyString(), eq("HITL_DENIED"), anyString());
    }

    @Test
    void hitlRunnerHonorsExplicitTimeoutMsInsteadOfIgnoringParameter() {
        IntentResult detailIntent = new IntentResult();
        detailIntent.setIntent("DETAIL_QUERY");
        when(intentTool.classify("列出全部工单")).thenReturn(detailIntent);

        DslCandidate cand = new DslCandidate();
        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity("work_order");
        dsl.setLimit(500);

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDatasourceCode("default");
        enriched.setMainEntity("work_order");
        enriched.setMainPhysicalTable("work_orders");
        enriched.setDetailQuery(true);
        enriched.setLimit(500);

        when(retrievalTool.retrieve("列出全部工单", "manufacturing")).thenReturn(cand);
        when(candidateContextTool.buildCandidateContext(cand)).thenReturn("ctx");
        when(dslGenerationTool.generateWithFeedback(anyString(), any(), anyString(), anyList())).thenReturn(dsl);
        when(validationTool.validate(dsl, IntentResult.IntentType.DETAIL_QUERY))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));
        when(enrichmentTool.enrich(eq(dsl), eq(cand), anyMap())).thenReturn(enriched);
        when(translationTool.translate(enriched))
                .thenReturn(new DslTranslator.TranslatedSql("SELECT work_orders.order_no FROM \"work_orders\" LIMIT 500", List.of()));
        when(sqlExecuteTool.explainSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(new SqlExecuteTool.ExplainResult(true, "ok", 950.0, 8000L));

        DataAgentConfirmProperties confirmProps = new DataAgentConfirmProperties();
        confirmProps.setEnabled(true);
        confirmProps.setMode("always");
        confirmProps.setTimeoutMs(30_000L);

        SqlConfirmRegistry registry = new SqlConfirmRegistry(confirmProps);
        SqlHitlRunner runner = new SqlHitlRunner(
                pipeline, registry, traceRecorder, null, badCaseService, confirmProps);

        DataAgentChatContext hostCtx = new DataAgentChatContext("sid-timeout", "u1", "manufacturing", Map.of());
        traceRecorder.start("sid-timeout", "列出全部工单");

        long startMs = System.currentTimeMillis();
        SqlHitlRunner.RunResult res = runner.runDetailed("列出全部工单", hostCtx, 120L);
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertEquals(SqlHitlRunner.RunStatus.DENIED, res.status());
        assertTrue(elapsedMs < 3_000L, "Explicit timeoutMs=120ms must take effect instead of 30000ms default, took " + elapsedMs + "ms");
        verify(sqlExecuteTool, never()).executeSql(anyString(), anyString(), anyList(), any());
    }

    @Test
    void hostTraceRecorderPreservesMultiTurnTracesByTraceIdAndResolvesLatestBySessionId() {
        HostTraceRecorder recorder = new HostTraceRecorder(new DataAgentTraceProperties());

        String t1 = recorder.start("same-session", "第一轮问题");
        recorder.sql(t1, "SELECT 1");
        recorder.finish(t1, "COMPLETED");

        String t2 = recorder.start("same-session", "第二轮问题");
        recorder.sql(t2, "SELECT 2");
        recorder.finish(t2, "COMPLETED");

        assertNotNull(t1);
        assertNotNull(t2);
        assertFalse(t1.equals(t2));

        // Exact lookup by traceId preserves both turns
        assertEquals("第一轮问题", recorder.get(t1).getQuestion());
        assertEquals("SELECT 1", recorder.get(t1).getSql());
        assertEquals("第二轮问题", recorder.get(t2).getQuestion());
        assertEquals("SELECT 2", recorder.get(t2).getSql());

        // Lookup by sessionId returns the latest turn
        assertEquals(t2, recorder.get("same-session").getTraceId());
        assertEquals("第二轮问题", recorder.get("same-session").getQuestion());

        // listRecent preserves both turns without overwriting
        assertEquals(2, recorder.listRecent().size());
    }
}
