package io.opendataagent.distributed;

import io.opendataagent.agent.PendingSqlConfirm;
import io.opendataagent.agent.SqlConfirmRegistry;
import io.opendataagent.config.BusinessDataSourceProperties;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.mapper.dsl.*;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.semantic.clarify.QueryClarificationService;
import io.opendataagent.semantic.metadata.DslMetaDataServiceImpl;
import io.opendataagent.semantic.pipeline.CompiledQueryPlan;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.validator.SemanticDslValidator;
import io.opendataagent.tools.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DistributedSyncTest {

    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOps;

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
    void sqlConfirmRegistryPropagatesDecisionAcrossNodesViaRedisPubSub() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.hasKey(SqlConfirmRegistry.HITL_PENDING_KEY_PREFIX + "confirm-1")).thenReturn(true);

        DataAgentConfirmProperties props = new DataAgentConfirmProperties();
        props.setTimeoutMs(30_000L);

        SqlConfirmRegistry nodeA = new SqlConfirmRegistry(props, redisTemplate, null, true);
        SqlConfirmRegistry nodeB = new SqlConfirmRegistry(props, redisTemplate, null, true);

        CompiledQueryPlan plan = new CompiledQueryPlan(
                "sess-x", "q", IntentResult.IntentType.METRIC_QUERY,
                null, "{}", null, "default", "SELECT 1", List.of(), 1.0, 1L, 1);
        PendingSqlConfirm pending = new PendingSqlConfirm("sess-x", "confirm-1", plan);

        // Node A registers pending HITL confirmation -> persists metadata key with TTL in Redis
        nodeA.put(pending);
        verify(valueOps).set(
                eq(SqlConfirmRegistry.HITL_PENDING_KEY_PREFIX + "confirm-1"),
                contains("confirm-1"),
                eq(Duration.ofMillis(30_000L)));
        verify(valueOps).set(
                eq(SqlConfirmRegistry.HITL_SESSION_KEY_PREFIX + "sess-x"),
                eq("confirm-1"),
                eq(Duration.ofMillis(30_000L)));

        // Node B receives POST /api/v1/chat/confirm (not local on Node B) -> publishes decision to Redis channel
        assertTrue(nodeB.completeByConfirmId("confirm-1", true));
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).convertAndSend(eq(SqlConfirmRegistry.HITL_DECISION_CHANNEL), payloadCaptor.capture());

        // Redis Pub/Sub delivers message to Node A -> wakes up Node A's waiting CompletableFuture!
        assertFalse(pending.getDecision().isDone());
        nodeA.onRedisDecisionMessage(payloadCaptor.getValue());
        assertTrue(pending.getDecision().isDone());
        assertTrue(pending.getDecision().get(1, TimeUnit.SECONDS));
    }

    @Test
    void sqlConfirmRegistryPropagatesSessionDecisionAndDegradesGracefullyWithoutRedis() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(SqlConfirmRegistry.HITL_SESSION_KEY_PREFIX + "sess-2")).thenReturn("confirm-2");
        when(redisTemplate.hasKey(SqlConfirmRegistry.HITL_PENDING_KEY_PREFIX + "confirm-2")).thenReturn(true);

        DataAgentConfirmProperties props = new DataAgentConfirmProperties();
        props.setTimeoutMs(30_000L);

        SqlConfirmRegistry nodeA = new SqlConfirmRegistry(props, redisTemplate, null, true);
        SqlConfirmRegistry nodeB = new SqlConfirmRegistry(props, redisTemplate, null, true);

        CompiledQueryPlan plan = new CompiledQueryPlan(
                "sess-2", "q", IntentResult.IntentType.METRIC_QUERY,
                null, "{}", null, "default", "SELECT 1", List.of(), 1.0, 1L, 1);
        PendingSqlConfirm pending = new PendingSqlConfirm("sess-2", "confirm-2", plan);
        nodeA.put(pending);

        assertTrue(nodeB.completeBySession("sess-2", false));
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).convertAndSend(eq(SqlConfirmRegistry.HITL_DECISION_CHANNEL), payloadCaptor.capture());

        nodeA.onRedisDecisionMessage(payloadCaptor.getValue());
        assertFalse(pending.getDecision().get(1, TimeUnit.SECONDS));

        // Local-only fallback without Redis works cleanly
        SqlConfirmRegistry localOnly = new SqlConfirmRegistry(props);
        PendingSqlConfirm localPending = new PendingSqlConfirm("sess-local", "c-local", plan);
        localOnly.put(localPending);
        assertTrue(localOnly.completeByConfirmId("c-local", true));
        assertTrue(localPending.getDecision().get(1, TimeUnit.SECONDS));
        assertFalse(localOnly.completeByConfirmId("nonexistent", true));
    }

    @Test
    void metadataEvictionBroadcastsViaRedisAndClearsRemoteMetadataAndPipelineDslCache() {
        DslMetric m = new DslMetric();
        m.setMetricCode("total_output");
        m.setEntityCode("work_order");
        when(metricMapper.selectAll()).thenReturn(List.of(m));

        DslMetaDataServiceImpl nodeA = new DslMetaDataServiceImpl(
                dataSourceMapper, entityMapper, attributeMapper, relationMapper,
                metricMapper, dimensionMapper, dimensionValueMapper, metricDimensionMapper,
                filterMapper, synonymMapper, goldenCaseMapper,
                redisTemplate, null, true);
        DslMetaDataServiceImpl nodeB = new DslMetaDataServiceImpl(
                dataSourceMapper, entityMapper, attributeMapper, relationMapper,
                metricMapper, dimensionMapper, dimensionValueMapper, metricDimensionMapper,
                filterMapper, synonymMapper, goldenCaseMapper,
                redisTemplate, null, true);

        // Attach SemanticQueryPipeline to Node B so remote eviction clears Node B's dslCache
        SemanticQueryPipeline pipelineB = new SemanticQueryPipeline(
                intentTool, retrievalTool, candidateContextTool, dslGenerationTool,
                validationTool, enrichmentTool, translationTool, sqlExecuteTool,
                null, null, null, new BusinessDataSourceProperties(),
                new QueryClarificationService(), nodeB);

        // Warm Node B metadata cache & compiled DSL cache
        assertNotNull(nodeB.getMetricByCode("total_output"));
        long versionB1 = nodeB.getCacheVersion();

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDatasourceCode("default");
        enriched.setMainEntity("work_order");
        enriched.setMainPhysicalTable("work_orders");
        when(validationTool.validate(any(SemanticQueryDSL.class), eq(IntentResult.IntentType.METRIC_QUERY)))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));
        when(enrichmentTool.enrich(any(SemanticQueryDSL.class), any(), anyMap())).thenReturn(enriched);
        when(translationTool.translate(enriched))
                .thenReturn(new DslTranslator.TranslatedSql("SELECT 1", List.of()));
        when(sqlExecuteTool.explainSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(new SqlExecuteTool.ExplainResult(true, "ok", 1.0, 1L));

        DslGoldenCase gc = new DslGoldenCase();
        gc.setQuestion("总产量是多少");
        gc.setDslJson("{\"metric\":\"total_output\",\"entity\":\"work_order\"}");
        DslCandidate cand = new DslCandidate();
        cand.setGoldenCases(List.of(gc));
        AgentSessionContext sess = new AgentSessionContext();
        sess.setSessionId("s-cache");

        assertTrue(pipelineB.compileWithRetry("总产量是多少", IntentResult.IntentType.METRIC_QUERY, cand, "ctx", sess).success());
        assertEquals(1, pipelineB.getDslCacheSize());

        // Node A evicts metadata -> broadcasts to Redis Pub/Sub
        nodeA.evictCache();
        ArgumentCaptor<String> evictMsgCaptor = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).convertAndSend(eq(DslMetaDataServiceImpl.METADATA_EVICT_CHANNEL), evictMsgCaptor.capture());
        String broadcastMsg = evictMsgCaptor.getValue();

        // Self-echo on Node A is ignored
        long versionAAfterEvict = nodeA.getCacheVersion();
        nodeA.onRedisEvictMessage(broadcastMsg);
        assertEquals(versionAAfterEvict, nodeA.getCacheVersion());

        // Remote delivery on Node B increments cache version AND clears Node B's pipeline dslCache!
        nodeB.onRedisEvictMessage(broadcastMsg);
        assertTrue(nodeB.getCacheVersion() > versionB1);
        assertEquals(0, pipelineB.getDslCacheSize());
    }
}
