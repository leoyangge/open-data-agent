package io.opendataagent.service;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.agent.DataAgentChatContext;
import io.opendataagent.agent.DataAgentFactory;
import io.opendataagent.agent.DataAgentModelRouter;
import io.opendataagent.agent.SqlConfirmRegistry;
import io.opendataagent.agent.SqlHitlRunner;
import io.opendataagent.agent.trace.HostTraceRecord;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.DataAgentTraceProperties;
import io.opendataagent.config.BusinessDataSourceProperties;
import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.config.RerankClient;
import io.opendataagent.mapper.dsl.*;
import io.opendataagent.memory.MemoryArchiveWriter;
import io.opendataagent.memory.MemoryProfileService;
import io.opendataagent.memory.QueryContextRewriter;
import io.opendataagent.memory.QueryPreprocessor;
import io.opendataagent.memory.SessionSnapshotStore;
import io.opendataagent.memory.UserKeyResolver;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.QueryResultPayload;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.*;
import io.opendataagent.semantic.clarify.QueryClarificationService;
import io.opendataagent.semantic.intent.RuleIntentClassifier;
import io.opendataagent.semantic.metadata.DslMetaDataServiceImpl;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.validator.SemanticDslValidator;
import io.opendataagent.service.impl.DataAgentServiceImpl;
import io.opendataagent.tools.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ChatFastPathOptimizationTest {

    @Mock private DslDataSourceMapper dataSourceMapper;
    @Mock private DslEntityMapper entityMapper;
    @Mock private DslAttributeMapper attributeMapper;
    @Mock private DslRelationMapper relationMapper;
    @Mock private DslMetricMapper metricMapper;
    @Mock private DslDimensionMapper dimensionMapper;
    @Mock private DslDimensionValueMapper dimensionValueMapper;
    @Mock private DslMetricDimensionMapper metricDimensionMapper;
    @Mock private DslFilterMapper filterMapper;
    @Mock private DslSynonymMapper synonymMapper;
    @Mock private DslGoldenCaseMapper goldenCaseMapper;

    @Mock private IntentTool intentTool;
    @Mock private RetrievalTool retrievalTool;
    @Mock private CandidateContextTool candidateContextTool;
    @Mock private DslGenerationTool dslGenerationTool;
    @Mock private ValidationTool validationTool;
    @Mock private EnrichmentTool enrichmentTool;
    @Mock private TranslationTool translationTool;
    @Mock private SqlExecuteTool sqlExecuteTool;

    @Test
    void metadataCacheEliminatesRepeatDbQueriesAndHonorsEviction() {
        DslEntity wo = new DslEntity();
        wo.setEntityCode("work_order");
        wo.setPhysicalTable("work_orders");
        DslMetric m = new DslMetric();
        m.setMetricCode("total_output");
        m.setEntityCode("work_order");
        DslAttribute a = new DslAttribute();
        a.setEntityCode("work_order");
        a.setAttributeCode("actual_qty");
        DslDimensionValue dv = new DslDimensionValue();
        dv.setDimensionCode("shift");
        dv.setValueCode("DAY");
        DslMetricDimension md = new DslMetricDimension();
        md.setMetricCode("total_output");
        md.setDimensionCode("shift");

        when(entityMapper.selectAll()).thenReturn(List.of(wo));
        when(metricMapper.selectAll()).thenReturn(List.of(m));
        when(attributeMapper.selectByEntityCodes(List.of("work_order"))).thenReturn(List.of(a));
        when(filterMapper.selectSystemFiltersByEntityCode("work_order")).thenReturn(List.of());
        when(dimensionValueMapper.selectByDimensionCodes(List.of("shift"))).thenReturn(List.of(dv));
        when(metricDimensionMapper.selectByMetricCode("total_output")).thenReturn(List.of(md));

        DslMetaDataServiceImpl svc = new DslMetaDataServiceImpl(
                dataSourceMapper, entityMapper, attributeMapper, relationMapper,
                metricMapper, dimensionMapper, dimensionValueMapper, metricDimensionMapper,
                filterMapper, synonymMapper, goldenCaseMapper);

        long v1 = svc.getCacheVersion();
        for (int i = 0; i < 50; i++) {
            assertEquals("work_order", svc.getEntityByCode("work_order").getEntityCode());
            assertEquals(1, svc.getEntitiesByCodes(List.of("work_order")).size());
            assertEquals("total_output", svc.getMetricByCode("total_output").getMetricCode());
            assertEquals(1, svc.getMetricsByCodes(List.of("total_output")).size());
            assertEquals(1, svc.getAttributesByEntityCode("work_order").size());
            assertTrue(svc.getSystemFilters("work_order").isEmpty());
            assertEquals(1, svc.getDimensionValuesByCodes(List.of("shift")).size());
            assertNotNull(svc.getMetricDimension("total_output", "shift"));
        }

        verify(entityMapper, times(1)).selectAll();
        verify(metricMapper, times(1)).selectAll();
        verify(attributeMapper, times(1)).selectByEntityCodes(anyList());
        verify(filterMapper, times(1)).selectSystemFiltersByEntityCode("work_order");
        verify(dimensionValueMapper, times(1)).selectByDimensionCodes(List.of("shift"));
        verify(metricDimensionMapper, times(1)).selectByMetricCode("total_output");
        verify(metricMapper, never()).selectByMetricCode(anyString());
        verify(metricMapper, never()).selectByMetricCodes(anyList());
        verify(metricDimensionMapper, never()).selectByMetricAndDimension(anyString(), anyString());

        svc.evictCache();
        assertTrue(svc.getCacheVersion() > v1);
        svc.getMetricByCode("total_output");
        verify(metricMapper, times(2)).selectAll();
    }

    @Test
    void embeddingClientCachesVectorsAndFastFailsWhenCircuitOpen() {
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean fail = new AtomicBoolean(false);
        EmbeddingClient client = new EmbeddingClient("http://localhost:1", "", "bge", "/v1/embeddings") {
            @Override
            protected float[] fetchEmbedding(String text) {
                calls.incrementAndGet();
                if (fail.get()) {
                    throw new RuntimeException("connection refused");
                }
                return new float[]{0.25f, 0.75f};
            }
        };

        // Repeat call hits LRU cache
        assertArrayEquals(new float[]{0.25f, 0.75f}, client.embed("按车间对比总产量"));
        assertArrayEquals(new float[]{0.25f, 0.75f}, client.embed("  按车间对比总产量  "));
        assertEquals(1, calls.get());

        // Failure opens circuit; subsequent uncached call fast-fails without hitting fetchEmbedding
        fail.set(true);
        assertThrows(RuntimeException.class, () -> client.embed("新问题A"));
        assertEquals(2, calls.get());
        RuntimeException openErr = assertThrows(RuntimeException.class, () -> client.embed("新问题B"));
        assertTrue(openErr.getMessage().contains("circuit open"));
        assertEquals(2, calls.get());

        // Reset circuit allows retry
        fail.set(false);
        client.resetCircuit();
        assertArrayEquals(new float[]{0.25f, 0.75f}, client.embed("新问题B"));
        assertEquals(3, calls.get());
    }

    @Test
    void queryPreprocessorSkipsRedisAndPgForStandaloneQuestions() {
        SessionSnapshotStore snapshotStore = mock(SessionSnapshotStore.class);
        MemoryProfileService profileService = mock(MemoryProfileService.class);
        MemoryArchiveWriter archiveWriter = mock(MemoryArchiveWriter.class);
        QueryContextRewriter rewriter = new QueryContextRewriter(null, new MemoryProperties());
        QueryPreprocessor preprocessor = new QueryPreprocessor(
                snapshotStore, rewriter, archiveWriter, new UserKeyResolver(), profileService);

        String out = preprocessor.preprocess("sid-1", "u1", "按车间对比总产量和良品率");
        assertEquals("按车间对比总产量和良品率", out);
        verifyNoInteractions(snapshotStore);
        verifyNoInteractions(profileService);
    }

    @Test
    void pipelineUsesGoldenCaseAndCompiledDslCacheWithZeroLlmCallsWhileEnforcingLiveRls() {
        BusinessDataSourceProperties bizProps = new BusinessDataSourceProperties();
        SemanticQueryPipeline pipeline = new SemanticQueryPipeline(
                intentTool, retrievalTool, candidateContextTool, dslGenerationTool,
                validationTool, enrichmentTool, translationTool, sqlExecuteTool,
                null, null, null, bizProps, new QueryClarificationService(), null);

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDatasourceCode("default");
        enriched.setMainEntity("work_order");
        enriched.setMainPhysicalTable("work_orders");

        when(validationTool.validate(any(SemanticQueryDSL.class), eq(IntentResult.IntentType.METRIC_QUERY)))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));
        when(enrichmentTool.enrich(any(SemanticQueryDSL.class), any(), anyMap())).thenReturn(enriched);
        when(translationTool.translate(enriched))
                .thenReturn(new DslTranslator.TranslatedSql("SELECT SUM(actual_qty) AS total_output FROM work_orders", List.of()));
        when(sqlExecuteTool.explainSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(new SqlExecuteTool.ExplainResult(true, "ok", 10.0, 1L));

        // 1. Exact Golden Case match -> 0 LLM calls
        DslGoldenCase gc = new DslGoldenCase();
        gc.setQuestion("总产量是多少？");
        gc.setDslJson("{\"metric\":\"total_output\",\"entity\":\"work_order\"}");
        DslCandidate candWithGolden = new DslCandidate();
        candWithGolden.setGoldenCases(List.of(gc));

        AgentSessionContext s1 = new AgentSessionContext();
        s1.setSessionId("s1");
        s1.setDomainCode("mfg");
        s1.setUserContext(Map.of("plantArea", "EAST"));

        var goldenOut = pipeline.compileWithRetry(
                "总产量是多少", IntentResult.IntentType.METRIC_QUERY, candWithGolden, "ctx", s1);
        assertTrue(goldenOut.success());
        assertEquals(0, goldenOut.plan().getCompileAttempts());
        verifyNoInteractions(dslGenerationTool);

        // 2. Repeat query with DIFFERENT user RLS context -> hits Compiled DSL Cache (0 LLM calls), still enriches live RLS!
        AgentSessionContext s2 = new AgentSessionContext();
        s2.setSessionId("s2");
        s2.setDomainCode("mfg");
        s2.setUserContext(Map.of("plantArea", "WEST"));

        var cachedOut = pipeline.compileWithRetry(
                "总产量是多少？", IntentResult.IntentType.METRIC_QUERY, new DslCandidate(), "ctx", s2);
        assertTrue(cachedOut.success());
        assertEquals(0, cachedOut.plan().getCompileAttempts());
        verify(enrichmentTool).enrich(any(), any(), eq(Map.of("plantArea", "EAST")));
        verify(enrichmentTool).enrich(any(), any(), eq(Map.of("plantArea", "WEST")));
        verifyNoInteractions(dslGenerationTool);
    }

    @Test
    void directChatFastPathBypassesHostLlmForStandaloneDataQueriesAndRoutesOthersToHost() {
        DataAgentFactory hostFactory = mock(DataAgentFactory.class);
        DataAgentModelRouter modelRouter = mock(DataAgentModelRouter.class);
        OpenAIChatModel mockModel = mock(OpenAIChatModel.class);
        when(mockModel.getModelName()).thenReturn("deepseek-chat");
        when(modelRouter.route(anyString())).thenReturn(new DataAgentModelRouter.ModelRoute("fast", mockModel));

        DataAgentConfirmProperties confirmProps = new DataAgentConfirmProperties();
        confirmProps.setEnabled(true);
        confirmProps.setMode("smart");
        SqlConfirmRegistry confirmRegistry = new SqlConfirmRegistry(confirmProps);
        HostTraceRecorder traceRecorder = new HostTraceRecorder(new DataAgentTraceProperties());
        QueryPreprocessor queryPreprocessor = mock(QueryPreprocessor.class);
        when(queryPreprocessor.preprocess(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(2));

        BusinessDataSourceProperties bizProps = new BusinessDataSourceProperties();
        SemanticQueryPipeline pipeline = new SemanticQueryPipeline(
                intentTool, retrievalTool, candidateContextTool, dslGenerationTool,
                validationTool, enrichmentTool, translationTool, sqlExecuteTool,
                null, null, null, bizProps, new QueryClarificationService(), null);

        DslMetric totalOutput = new DslMetric();
        totalOutput.setMetricCode("total_output");
        totalOutput.setMetricName("总产量");
        totalOutput.setUnit("件");
        DslGoldenCase gc = new DslGoldenCase();
        gc.setQuestion("按车间对比总产量");
        gc.setDslJson("{\"metric\":\"total_output\",\"entity\":\"work_order\",\"dimensions\":[\"workshop_name\"]}");
        DslCandidate cand = new DslCandidate();
        cand.setMetrics(List.of(totalOutput));
        cand.setGoldenCases(List.of(gc));

        IntentResult dimIntent = new IntentResult();
        dimIntent.setIntent("DIMENSION_ANALYSIS");
        when(intentTool.classify("按车间对比总产量")).thenReturn(dimIntent);
        when(retrievalTool.retrieve("按车间对比总产量", "mfg")).thenReturn(cand);
        when(candidateContextTool.buildCandidateContext(cand)).thenReturn("ctx");
        when(validationTool.validate(any(), eq(IntentResult.IntentType.DIMENSION_ANALYSIS)))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDatasourceCode("default");
        enriched.setMainEntity("work_order");
        enriched.setMainPhysicalTable("work_orders");
        when(enrichmentTool.enrich(any(), eq(cand), anyMap())).thenReturn(enriched);
        when(translationTool.translate(enriched))
                .thenReturn(new DslTranslator.TranslatedSql("SELECT workshop_name, SUM(actual_qty) AS total_output FROM work_orders GROUP BY workshop_name", List.of()));
        when(sqlExecuteTool.explainSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(new SqlExecuteTool.ExplainResult(true, "ok", 14.0, 2L));

        Map<String, Object> r1 = new LinkedHashMap<>();
        r1.put("workshop_name", "冲压车间");
        r1.put("total_output", 12000);
        Map<String, Object> r2 = new LinkedHashMap<>();
        r2.put("workshop_name", "涂装车间");
        r2.put("total_output", 8500);
        when(sqlExecuteTool.executeSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(List.of(r1, r2));

        SqlHitlRunner runner = new SqlHitlRunner(
                pipeline, confirmRegistry, traceRecorder, queryPreprocessor, null, confirmProps);
        RuleIntentClassifier ruleClassifier = new RuleIntentClassifier();
        QueryContextRewriter rewriter = new QueryContextRewriter(null, new MemoryProperties());

        DataAgentServiceImpl service = new DataAgentServiceImpl(
                hostFactory, modelRouter, confirmRegistry, traceRecorder,
                null, queryPreprocessor, runner, ruleClassifier, rewriter, null);

        // Eligibility checks: clear data queries -> fast-path; chitchat/root-cause/compound/follow-up/meta -> Host
        assertTrue(service.isEligibleForDirectSqlFastPath("总产量是多少？"));
        assertTrue(service.isEligibleForDirectSqlFastPath("按车间对比总产量"));
        assertTrue(service.isEligibleForDirectSqlFastPath("列出已延期的工单明细"));
        assertFalse(service.isEligibleForDirectSqlFastPath("你好"));
        assertFalse(service.isEligibleForDirectSqlFastPath("为什么冲压车间良品率偏低？"));
        assertFalse(service.isEligibleForDirectSqlFastPath("总产量是多少？良品率是多少？"));
        assertFalse(service.isEligibleForDirectSqlFastPath("那焊装车间呢？"));
        assertFalse(service.isEligibleForDirectSqlFastPath("刚才那个指标怎么算的？"));
        // English root-cause / compound / follow-up / meta queries must bypass fast-path to Host
        assertFalse(service.isEligibleForDirectSqlFastPath("Why did yield rate drop last week?"));
        assertFalse(service.isEligibleForDirectSqlFastPath("What about welding workshop?"));
        assertFalse(service.isEligibleForDirectSqlFastPath("How about by month?"));
        assertFalse(service.isEligibleForDirectSqlFastPath("Change to last 30 days"));
        assertFalse(service.isEligibleForDirectSqlFastPath("Only for night shift"));
        assertFalse(service.isEligibleForDirectSqlFastPath("Show total output and also list scrap rate"));
        assertFalse(service.isEligibleForDirectSqlFastPath("Compare with last quarter"));
        assertFalse(service.isEligibleForDirectSqlFastPath("Explain how yield rate is calculated"));

        // Execute end-to-end SSE stream with ZERO Host LLM & ZERO DSL LLM calls!
        List<String> chunks = service.chat("sid-fast", "u1", "按车间对比总产量", "mfg", Map.of())
                .collectList()
                .block();
        assertNotNull(chunks);
        String fullSse = String.join("", chunks);

        assertTrue(fullSse.startsWith("sessionId: sid-fast\n"));
        assertTrue(fullSse.contains("[SQL智能放行]"));
        assertTrue(fullSse.contains(QueryResultPayload.START_MARKER));
        assertTrue(fullSse.contains("冲压车间"));
        assertTrue(fullSse.contains("涂装车间"));
        assertTrue(fullSse.contains("最高 冲压车间 (12000件)"));
        assertTrue(fullSse.contains("最低 涂装车间 (8500件)"));

        // Host ReActAgent factory and DSL LLM were NEVER invoked!
        verifyNoInteractions(hostFactory);
        verifyNoInteractions(dslGenerationTool);
        verify(queryPreprocessor).rememberTurn(
                eq("sid-fast"), eq("u1"), eq("mfg"), eq("按车间对比总产量"), eq("按车间对比总产量"),
                any(), anyString(), eq("SQL"), eq(true));

        HostTraceRecord trace = traceRecorder.get("sid-fast");
        assertNotNull(trace);
        assertEquals(HostTraceRecord.STATUS_COMPLETED, trace.getStatus());
        assertNotNull(trace.getSql());
        assertTrue(fullSse.contains(DataAgentChatContext.STEP_PROGRESS_START));
        assertTrue(fullSse.contains("\"step\":\"prepare\""));
        assertTrue(fullSse.contains("\"step\":\"compile\""));
        assertTrue(fullSse.contains("\"step\":\"confirm\""));
        assertTrue(fullSse.contains("\"step\":\"execute\""));
    }

    @Test
    void fastPathStreamsLlmSummaryIncrementallyAndFallsBackCleanlyOnStreamError() {
        DataAgentFactory hostFactory = mock(DataAgentFactory.class);
        DataAgentModelRouter modelRouter = mock(DataAgentModelRouter.class);
        OpenAIChatModel mockModel = mock(OpenAIChatModel.class);
        when(mockModel.getModelName()).thenReturn("deepseek-chat");
        when(modelRouter.route(anyString())).thenReturn(new DataAgentModelRouter.ModelRoute("fast", mockModel));

        ChatResponse c1 = ChatResponse.builder().content(List.of(TextBlock.builder().text("总产量为 ").build())).build();
        ChatResponse c2 = ChatResponse.builder().content(List.of(TextBlock.builder().text("12000件，").build())).build();
        ChatResponse c3 = ChatResponse.builder().content(List.of(TextBlock.builder().text("表现稳健。").build())).build();
        when(mockModel.stream(anyList(), anyList(), any()))
                .thenReturn(Flux.just(c1, c2, c3))
                .thenReturn(Flux.error(new RuntimeException("stream reset")));

        DataAgentConfirmProperties confirmProps = new DataAgentConfirmProperties();
        confirmProps.setEnabled(true);
        confirmProps.setMode("smart");
        SqlConfirmRegistry confirmRegistry = new SqlConfirmRegistry(confirmProps);
        HostTraceRecorder traceRecorder = new HostTraceRecorder(new DataAgentTraceProperties());
        QueryPreprocessor queryPreprocessor = mock(QueryPreprocessor.class);
        when(queryPreprocessor.preprocess(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(2));

        BusinessDataSourceProperties bizProps = new BusinessDataSourceProperties();
        SemanticQueryPipeline pipeline = new SemanticQueryPipeline(
                intentTool, retrievalTool, candidateContextTool, dslGenerationTool,
                validationTool, enrichmentTool, translationTool, sqlExecuteTool,
                null, null, null, bizProps, new QueryClarificationService(), null);

        DslMetric totalOutput = new DslMetric();
        totalOutput.setMetricCode("total_output");
        totalOutput.setMetricName("总产量");
        totalOutput.setUnit("件");
        DslGoldenCase gc = new DslGoldenCase();
        gc.setQuestion("总产量是多少？");
        gc.setDslJson("{\"metric\":\"total_output\",\"entity\":\"work_order\"}");
        DslCandidate cand = new DslCandidate();
        cand.setMetrics(List.of(totalOutput));
        cand.setGoldenCases(List.of(gc));

        IntentResult metricIntent = new IntentResult();
        metricIntent.setIntent("METRIC_QUERY");
        when(intentTool.classify("总产量是多少？")).thenReturn(metricIntent);
        when(retrievalTool.retrieve("总产量是多少？", "mfg")).thenReturn(cand);
        when(candidateContextTool.buildCandidateContext(cand)).thenReturn("ctx");
        when(validationTool.validate(any(), eq(IntentResult.IntentType.METRIC_QUERY)))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDatasourceCode("default");
        enriched.setMainEntity("work_order");
        enriched.setMainPhysicalTable("work_orders");
        when(enrichmentTool.enrich(any(), eq(cand), anyMap())).thenReturn(enriched);
        when(translationTool.translate(enriched))
                .thenReturn(new DslTranslator.TranslatedSql("SELECT SUM(actual_qty) AS total_output FROM work_orders", List.of()));
        when(sqlExecuteTool.explainSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(new SqlExecuteTool.ExplainResult(true, "ok", 8.0, 1L));
        when(sqlExecuteTool.executeSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(List.of(Map.of("total_output", 12000)));

        SqlHitlRunner runner = new SqlHitlRunner(
                pipeline, confirmRegistry, traceRecorder, queryPreprocessor, null, confirmProps);
        DataAgentServiceImpl service = new DataAgentServiceImpl(
                hostFactory, modelRouter, confirmRegistry, traceRecorder,
                null, queryPreprocessor, runner, new RuleIntentClassifier(),
                new QueryContextRewriter(null, new MemoryProperties()), null);
        service.setFastPathLlmSummary(true);

        // 1. Single-row KPI also streams incrementally token-by-token when fastPathLlmSummary=true
        List<String> streamedChunks = service.chat("sid-stream-1", "u1", "总产量是多少？", "mfg", Map.of())
                .collectList()
                .block();
        assertNotNull(streamedChunks);
        assertTrue(streamedChunks.contains("总产量为 "));
        assertTrue(streamedChunks.contains("12000件，"));
        assertTrue(streamedChunks.contains("表现稳健。"));
        String combined = String.join("", streamedChunks);
        assertTrue(combined.contains("\"step\":\"summary\""));
        verify(queryPreprocessor).rememberTurn(
                eq("sid-stream-1"), eq("u1"), eq("mfg"), eq("总产量是多少？"), eq("总产量是多少？"),
                any(), eq("总产量为 12000件，表现稳健。"), eq("SQL"), eq(true));

        // 2. Mid-stream LLM error gracefully falls back to deterministic summary (never fails after SQL succeeded)
        List<String> fallbackChunks = service.chat("sid-stream-2", "u1", "总产量是多少？", "mfg", Map.of())
                .collectList()
                .block();
        assertNotNull(fallbackChunks);
        String fallbackCombined = String.join("", fallbackChunks);
        assertTrue(fallbackCombined.contains("总产量：12000 件"));
    }

    @Test
    void metadataCacheLoadsAttributesLazilyPerEntityAndRefreshesStaleCatalogWithoutBlocking() throws Exception {
        DslEntity mes = new DslEntity();
        mes.setEntityCode("mes_order");
        mes.setDomainCode("mes");
        DslEntity wms = new DslEntity();
        wms.setEntityCode("wms_stock");
        wms.setDomainCode("wms");
        DslAttribute mesAttr = new DslAttribute();
        mesAttr.setEntityCode("mes_order");
        mesAttr.setAttributeCode("good_qty");

        DslMetric m1 = new DslMetric();
        m1.setMetricCode("oee");
        m1.setMetricName("OEE-V1");
        m1.setEntityCode("mes_order");
        DslMetric m2 = new DslMetric();
        m2.setMetricCode("oee");
        m2.setMetricName("OEE-V2");
        m2.setEntityCode("mes_order");

        CountDownLatch refreshStarted = new CountDownLatch(1);
        CountDownLatch allowRefreshFinish = new CountDownLatch(1);
        AtomicInteger metricLoadCount = new AtomicInteger();

        when(attributeMapper.selectByEntityCodes(List.of("mes_order"))).thenReturn(List.of(mesAttr));
        when(metricMapper.selectAll()).thenAnswer(inv -> {
            int call = metricLoadCount.incrementAndGet();
            if (call == 1) {
                return List.of(m1);
            }
            refreshStarted.countDown();
            allowRefreshFinish.await(3, TimeUnit.SECONDS);
            return List.of(m2);
        });

        DslMetaDataServiceImpl svc = new DslMetaDataServiceImpl(
                dataSourceMapper, entityMapper, attributeMapper, relationMapper,
                metricMapper, dimensionMapper, dimensionValueMapper, metricDimensionMapper,
                filterMapper, synonymMapper, goldenCaseMapper);
        svc.setCacheTtlMs(25L);

        // 1. Per-entity lazy attribute load: ONLY queries requested entity ("mes_order"), NEVER pulls full entity catalog
        assertEquals(1, svc.getAttributesByEntityCode("mes_order").size());
        assertEquals(1, svc.getAttributesByEntityCode("mes_order").size());
        verify(attributeMapper, times(1)).selectByEntityCodes(List.of("mes_order"));
        verify(entityMapper, never()).selectAll();
        @SuppressWarnings("unchecked")
        Map<String, Object> attrStats = (Map<String, Object>) svc.getCacheStats().get("attributes");
        assertEquals(1L, attrStats.get("missCount"), "Cold miss must be counted exactly once (no double miss)");
        assertEquals(1L, attrStats.get("hitCount"));

        // 2. Stale-While-Revalidate: after TTL expires, reader returns stale V1 immediately without blocking
        assertEquals("OEE-V1", svc.getMetricByCode("oee").getMetricName());
        long versionBefore = svc.getCacheVersion();
        Thread.sleep(40L);

        long t0 = System.nanoTime();
        DslMetric staleButInstant = svc.getMetricByCode("oee");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertEquals("OEE-V1", staleButInstant.getMetricName());
        assertTrue(elapsedMs < 500, "SWR must serve stale value immediately without blocking on refresh");
        assertTrue(refreshStarted.await(2, TimeUnit.SECONDS), "Background SWR refresh should start asynchronously");

        // Release slow background refresh and wait for atomic swap
        allowRefreshFinish.countDown();
        long deadline = System.currentTimeMillis() + 2000L;
        while (svc.getCacheVersion() == versionBefore && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue(svc.getCacheVersion() > versionBefore);
        assertEquals("OEE-V2", svc.getMetricByCode("oee").getMetricName());
        assertEquals(2, metricLoadCount.get());
        assertNotNull(svc.getCacheStats().get("catalog"));
    }

    @Test
    void retrieverPartitionsLexicalIndexByDomainSoUnrelatedDomainDimensionValuesAreNeverLoaded() {
        DslEntity mesEntity = new DslEntity();
        mesEntity.setEntityCode("work_order");
        mesEntity.setEntityName("工单");
        mesEntity.setDomainCode("mes");
        DslEntity wmsEntity = new DslEntity();
        wmsEntity.setEntityCode("warehouse_stock");
        wmsEntity.setEntityName("库存");
        wmsEntity.setDomainCode("wms");

        DslMetric mesMetric = new DslMetric();
        mesMetric.setMetricCode("mes_output");
        mesMetric.setMetricName("生产产量");
        mesMetric.setEntityCode("work_order");
        DslMetric wmsMetric = new DslMetric();
        wmsMetric.setMetricCode("wms_qty");
        wmsMetric.setMetricName("库存数量");
        wmsMetric.setEntityCode("warehouse_stock");

        DslDimension mesDim = new DslDimension();
        mesDim.setDimensionCode("mes_shift");
        mesDim.setDimensionName("班次");
        mesDim.setEntityCode("work_order");
        DslDimension wmsDim = new DslDimension();
        wmsDim.setDimensionCode("wms_bin");
        wmsDim.setDimensionName("库位");
        wmsDim.setEntityCode("warehouse_stock");

        when(entityMapper.selectAll()).thenReturn(List.of(mesEntity, wmsEntity));
        when(metricMapper.selectAll()).thenReturn(List.of(mesMetric, wmsMetric));
        when(dimensionMapper.selectAll()).thenReturn(List.of(mesDim, wmsDim));
        when(dimensionValueMapper.selectByDimensionCodes(List.of("mes_shift"))).thenReturn(List.of());
        when(relationMapper.selectAll()).thenReturn(List.of());
        when(synonymMapper.selectAll()).thenReturn(List.of());
        when(filterMapper.selectAllNamedFilters()).thenReturn(List.of());
        when(goldenCaseMapper.selectAll()).thenReturn(List.of());
        when(attributeMapper.selectByEntityCodes(List.of("work_order"))).thenReturn(List.of());
        when(filterMapper.selectSystemFiltersByEntityCode("work_order")).thenReturn(List.of());
        when(filterMapper.selectRowPermissionFiltersByEntityCode("work_order")).thenReturn(List.of());

        DslMetaDataServiceImpl metaSvc = new DslMetaDataServiceImpl(
                dataSourceMapper, entityMapper, attributeMapper, relationMapper,
                metricMapper, dimensionMapper, dimensionValueMapper, metricDimensionMapper,
                filterMapper, synonymMapper, goldenCaseMapper);
        EmbeddingClient disabledEmbed = new EmbeddingClient("false", "", "", "bge", "/v1/embeddings", 500, 500);
        RerankClient disabledRerank = new RerankClient(false, "", "", "");
        DslRetriever retriever = new DslRetriever(metaSvc, disabledEmbed, disabledRerank);

        DslCandidate mesCand = retriever.retrieve("查询各班次生产产量", "mes");
        assertEquals(List.of("mes_output"), mesCand.getMetrics().stream().map(DslMetric::getMetricCode).toList());
        verify(dimensionValueMapper, times(1)).selectByDimensionCodes(List.of("mes_shift"));
        verify(dimensionValueMapper, never()).selectByDimensionCodes(argThat(list -> list != null && list.contains("wms_bin")));
    }
}
