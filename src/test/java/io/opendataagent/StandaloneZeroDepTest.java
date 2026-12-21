package io.opendataagent;

import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.state.AgentState;
import io.opendataagent.agent.DataAgentChatContext;
import io.opendataagent.agent.DataAgentFactory;
import io.opendataagent.agent.DataAgentTools;
import io.opendataagent.agent.PendingSqlConfirm;
import io.opendataagent.agent.SqlConfirmRegistry;
import io.opendataagent.agent.SqlHitlRunner;
import io.opendataagent.agent.trace.HostTraceRecord;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.DataAgentTraceProperties;
import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.config.RerankClient;
import io.opendataagent.memory.ManagedAgentStateStore;
import io.opendataagent.memory.MemoryJobLock;
import io.opendataagent.memory.impl.InMemoryAgentStateStore;
import io.opendataagent.memory.impl.InMemorySessionSnapshotStore;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
import io.opendataagent.model.entity.dsl.DslDataSource;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslSynonym;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.pipeline.CompiledQueryPlan;
import io.opendataagent.semantic.security.SqlSafetyValidator;
import io.opendataagent.semantic.translator.PostgreSqlTranslator;
import io.opendataagent.tools.DslRetriever;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies P0 & P1 engineering upgrades:
 * <ul>
 *   <li>Zero-Embedding standalone auto-disable, batch embedding &amp; lexical manufacturing recall</li>
 *   <li>Zero-Redis standalone {@link InMemoryAgentStateStore}, {@link InMemorySessionSnapshotStore}, and {@link MemoryJobLock}</li>
 *   <li>Hardened PG-only security lock in {@link BusinessDataSourceRouter}</li>
 *   <li>PostgreSQL native aggregate / statistical function alignment in {@link SqlSafetyValidator}</li>
 *   <li>Concurrent same-session trace isolation via {@code traceId} and HITL Redis pointer safety</li>
 * </ul>
 */
class StandaloneZeroDepTest {

    @Test
    void embeddingClientAutoDisablesWithoutCredentialsAndSupportsBatchCaching() {
        // Default auto mode with blank URL -> disabled (zero network calls)
        EmbeddingClient blankAuto = new EmbeddingClient("auto", "", "", "BAAI/bge-m3", "/v1/embeddings", 500, 1000);
        assertTrue(blankAuto.isDisabled());
        assertFalse(blankAuto.isEnabled());
        assertThrows(IllegalStateException.class, () -> blankAuto.embed("hello"));

        // Remote URL with blank or placeholder key -> disabled in auto mode
        EmbeddingClient remotePlaceholder = new EmbeddingClient(
                "auto", "https://api.siliconflow.cn", "your-embedding-api-key", "BAAI/bge-m3", "/v1/embeddings", 500, 1000);
        assertTrue(remotePlaceholder.isDisabled());

        // Explicit false overrides even a valid key
        EmbeddingClient explicitOff = new EmbeddingClient(
                "false", "https://api.siliconflow.cn", "real-key-123", "BAAI/bge-m3", "/v1/embeddings", 500, 1000);
        assertTrue(explicitOff.isDisabled());

        // Local Ollama/TEI endpoint works without API key in auto mode
        EmbeddingClient localOllama = new EmbeddingClient(
                "auto", "http://localhost:11434", "", "nomic-embed-text", "/v1/embeddings", 500, 1000);
        assertTrue(localOllama.isEnabled());

        // Batch embedding calls fetchEmbeddingBatch once for cache misses and serves subsequent hits from cache
        AtomicInteger batchCalls = new AtomicInteger();
        EmbeddingClient batchClient = new EmbeddingClient("http://localhost:11434", "", "bge-m3", "/v1/embeddings") {
            @Override
            protected List<float[]> fetchEmbeddingBatch(List<String> texts) {
                batchCalls.incrementAndGet();
                List<float[]> out = new ArrayList<>();
                for (int i = 0; i < texts.size(); i++) {
                    out.add(new float[]{i + 0.1f, 0.9f});
                }
                return out;
            }
        };

        List<float[]> first = batchClient.embedBatch(List.of("OEE", "MTTR", "良品率"));
        assertEquals(3, first.size());
        assertEquals(1, batchCalls.get());

        // Warm cache hit + 1 new item -> only 1 miss sent in second batch
        List<float[]> second = batchClient.embedBatch(List.of("OEE", "计划达成率"));
        assertEquals(2, second.size());
        assertArrayEquals(first.get(0), second.get(0));
        assertEquals(2, batchCalls.get());
    }

    @Test
    void dslRetrieverSkipsVectorSearchCleanlyWhenEmbeddingDisabled() {
        IDslMetaDataService meta = mock(IDslMetaDataService.class);
        RerankClient rerank = mock(RerankClient.class);
        when(rerank.isEnabled()).thenReturn(false);

        DslEntity wo = new DslEntity();
        wo.setEntityCode("work_order");
        wo.setEntityName("生产工单");
        wo.setDomainCode("manufacturing");

        DslMetric oee = new DslMetric();
        oee.setMetricCode("oee");
        oee.setMetricName("设备综合效率OEE");
        oee.setEntityCode("work_order");

        DslSynonym syn = new DslSynonym();
        syn.setSynonymText("设备综合效率");
        syn.setObjectType("METRIC");
        syn.setObjectCode("oee");

        when(meta.getAllEntities()).thenReturn(List.of(wo));
        when(meta.getAllMetrics()).thenReturn(List.of(oee));
        when(meta.getAllDimensions()).thenReturn(List.of());
        when(meta.getAllSynonyms()).thenReturn(List.of(syn));
        when(meta.getAllNamedFilters()).thenReturn(List.of());
        when(meta.getAllGoldenCases()).thenReturn(List.of());
        when(meta.getMetricsByCodes(anyList())).thenReturn(List.of(oee));
        when(meta.getDimensionsByCodes(anyList())).thenReturn(List.of());
        when(meta.getAllRelations()).thenReturn(List.of());
        when(meta.getEntitiesByCodes(anyList())).thenReturn(List.of(wo));
        when(meta.getSystemFilters("work_order")).thenReturn(List.of());
        when(meta.getRowPermissionFilters("work_order")).thenReturn(List.of());
        when(meta.getAttributesByEntityCode("work_order")).thenReturn(List.of());
        when(meta.getDimensionValuesByCodes(anyList())).thenReturn(List.of());

        EmbeddingClient disabledClient = new EmbeddingClient("false", "", "", "bge-m3", "/v1/embeddings", 500, 1000);
        DslRetriever retriever = new DslRetriever(meta, disabledClient, rerank);

        DslCandidate cand = retriever.retrieve("全厂设备综合效率是多少？", "manufacturing");
        assertEquals(1, cand.getMetrics().size());
        assertEquals("oee", cand.getMetrics().get(0).getMetricCode());
        verify(meta, never()).searchMetricsByVector(anyString(), anyInt());
    }

    @Test
    void inMemoryStateAndSnapshotStoresAndJobLockOperateWithoutRedis() {
        MemoryProperties props = new MemoryProperties();
        props.setSessionTtl(Duration.ofHours(1));
        props.setMaxStateMessages(4);
        props.setSnapshotMaxTurns(3);

        // 1. InMemoryAgentStateStore: namespacing + sliding window truncation + delete
        InMemoryAgentStateStore stateStore = new InMemoryAgentStateStore(props);
        assertEquals("memory", stateStore.storeMode());
        var agentView = stateStore.forAgent(DataAgentFactory.AGENT_NAME);

        AgentState state = AgentState.builder().sessionId("s-mem").userId("u1").build();
        state.contextMutable().add(new UserMessage("Q1"));
        state.contextMutable().add(new AssistantMessage("A1"));
        state.contextMutable().add(new UserMessage("Q2"));
        state.contextMutable().add(new AssistantMessage("A2"));
        state.contextMutable().add(new UserMessage("Q3"));
        state.contextMutable().add(new AssistantMessage("A3"));

        agentView.save("u1", "s-mem", ManagedAgentStateStore.DEFAULT_AGENT_STATE_KEY, state);
        assertTrue(agentView.exists("u1", "s-mem"));
        // 6 messages exceeded maxStateMessages=4 -> truncated to last 4 (Q2/A2/Q3/A3)
        assertEquals(4, stateStore.getContextMessageCount("s-mem", DataAgentFactory.AGENT_NAME));

        agentView.delete("u1", "s-mem");
        assertFalse(agentView.exists("u1", "s-mem"));
        assertEquals(0, stateStore.getContextMessageCount("s-mem", DataAgentFactory.AGENT_NAME));

        // 2. InMemorySessionSnapshotStore: bounded 3-turn stack + same-turn merge
        InMemorySessionSnapshotStore snapStore = new InMemorySessionSnapshotStore(props);
        SemanticQueryDSL dsl1 = new SemanticQueryDSL();
        dsl1.setEntity("work_order");
        dsl1.setMetric("oee");
        snapStore.putSnapshot("s-mem", SemanticSessionSnapshot.builder()
                .question("OEE是多少").effectiveQuestion("OEE是多少").dsl(dsl1).build());
        snapStore.putSnapshot("s-mem", SemanticSessionSnapshot.builder()
                .question("OEE是多少").effectiveQuestion("OEE是多少").dsl(dsl1).answer("78.5%").build());
        assertEquals(1, snapStore.getHistory("s-mem").size());
        assertEquals("78.5%", snapStore.get("s-mem").getAnswer());

        for (int i = 2; i <= 4; i++) {
            SemanticQueryDSL d = new SemanticQueryDSL();
            d.setEntity("work_order");
            d.setMetric("m" + i);
            snapStore.putSnapshot("s-mem", SemanticSessionSnapshot.builder()
                    .question("Q" + i).effectiveQuestion("Q" + i).dsl(d).build());
        }
        assertEquals(3, snapStore.getHistory("s-mem").size());
        assertEquals("Q4", snapStore.get("s-mem").getQuestion());

        // 3. MemoryJobLock in standalone memory mode never touches RedisTemplate
        StringRedisTemplate mockRedis = mock(StringRedisTemplate.class);
        MemoryJobLock lock = new MemoryJobLock(mockRedis, "memory");
        AtomicInteger runs = new AtomicInteger();
        assertTrue(lock.executeWithLock("summary:s1", Duration.ofMinutes(1), runs::incrementAndGet));
        assertEquals(1, runs.get());
        verifyNoInteractions(mockRedis);
    }

    @Test
    void businessDataSourceRouterLocksPostgresDriverAndReadOnlyPolicy() {
        JdbcTemplate defaultBizJdbc = mock(JdbcTemplate.class);
        IDslMetaDataService meta = mock(IDslMetaDataService.class);

        DslDataSource badDriverDs = new DslDataSource();
        badDriverDs.setDatasourceCode("rogue_ds");
        badDriverDs.setDialect("postgresql");
        badDriverDs.setJdbcUrl("jdbc:postgresql://127.0.0.1:5432/mes");
        badDriverDs.setDriverClassName("com.mysql.cj.jdbc.Driver");
        badDriverDs.setReadOnly(false);

        when(meta.getDataSourceByCode("rogue_ds")).thenReturn(badDriverDs);
        when(meta.getAllEnabledDataSources()).thenReturn(List.of(badDriverDs));

        BusinessDataSourceRouter router = new BusinessDataSourceRouter(
                defaultBizJdbc, new PostgreSqlTranslator(), meta, new MockEnvironment());

        // Listed metadata always reports readOnly=true
        List<Map<String, Object>> list = router.listConfiguredDataSources();
        assertEquals(true, list.get(1).get("readOnly"));

        // Non-PostgreSQL driver class name is rejected loudly
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> router.resolveJdbcTemplate("rogue_ds"));
        assertTrue(ex.getMessage().contains("org.postgresql.Driver"));
    }

    @Test
    void sqlSafetyValidatorAllowsPostgresNativeAggregatesAndPercentilesWhileBlockingAbuse() {
        SqlSafetyValidator validator = new SqlSafetyValidator();

        // PG native aggregates recognized by SemanticDslEnricher
        assertDoesNotThrow(() -> validator.validate(
                "SELECT workshops.workshop_name, STRING_AGG(work_orders.order_no, ',') AS orders, "
                        + "BOOL_AND(downtime_events.is_planned) AS all_planned, "
                        + "STDDEV(downtime_events.duration_minutes) AS dt_stddev "
                        + "FROM downtime_events "
                        + "LEFT JOIN production_lines ON downtime_events.line_id = production_lines.id "
                        + "LEFT JOIN workshops ON production_lines.workshop_id = workshops.id "
                        + "LEFT JOIN work_orders ON downtime_events.work_order_id = work_orders.id "
                        + "GROUP BY workshops.workshop_name"));

        // PG ordered-set statistical percentile (P95 MTTR)
        assertDoesNotThrow(() -> validator.validate(
                "SELECT fault_category, "
                        + "PERCENTILE_CONT(0.95) WITHIN GROUP (ORDER BY duration_minutes) AS p95_mttr "
                        + "FROM downtime_events GROUP BY fault_category"));

        // Hourly DATE_TRUNC + GENERATE_SERIES
        assertDoesNotThrow(() -> validator.validate(
                "WITH raw_buckets AS (SELECT DATE_TRUNC('hour', \"downtime_events\".\"start_time\") AS \"time_bucket\", "
                        + "SUM(downtime_events.duration_minutes) AS \"equipment_downtime\" FROM \"downtime_events\" "
                        + "GROUP BY DATE_TRUNC('hour', \"downtime_events\".\"start_time\")), "
                        + "calendar_spine AS (SELECT gs AS \"time_bucket\" FROM GENERATE_SERIES("
                        + "DATE_TRUNC('hour', CAST(? AS TIMESTAMP)), "
                        + "DATE_TRUNC('hour', CAST(? AS TIMESTAMP) - INTERVAL '1 hour'), INTERVAL '1 hour') AS gs) "
                        + "SELECT calendar_spine.\"time_bucket\", COALESCE(raw_buckets.\"equipment_downtime\", 0) "
                        + "FROM calendar_spine LEFT JOIN raw_buckets ON raw_buckets.\"time_bucket\" = calendar_spine.\"time_bucket\""));

        // Dangerous function nested inside allowed aggregate must still be blocked
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT STRING_AGG(pg_read_file('/etc/passwd'), ',') FROM downtime_events"));
    }

    @Test
    void concurrentTurnsOnSameSessionKeepIsolatedTracesAndHitlSessionPointer() {
        // 1. Concurrent trace isolation via traceId on DataAgentChatContext
        HostTraceRecorder recorder = new HostTraceRecorder(new DataAgentTraceProperties());
        String t1 = recorder.start("same-sid", "查冲压车间OEE");
        String t2 = recorder.start("same-sid", "查焊装车间停机");

        DataAgentChatContext ctx1 = new DataAgentChatContext("same-sid", "u1");
        ctx1.setTraceId(t1);
        DataAgentChatContext ctx2 = new DataAgentChatContext("same-sid", "u1");
        ctx2.setTraceId(t2);

        SqlHitlRunner runner = mock(SqlHitlRunner.class);
        when(runner.run(anyString(), any())).thenReturn("ok");
        DataAgentTools tools = new DataAgentTools(runner, recorder, null);

        tools.callSqlAgent("查冲压车间OEE", ctx1);
        tools.callSqlAgent("查焊装车间停机", ctx2);

        HostTraceRecord r1 = recorder.get(t1);
        HostTraceRecord r2 = recorder.get(t2);
        assertEquals(1, r1.getSteps().size());
        assertEquals("查冲压车间OEE", r1.getSteps().get(0).getDetail());
        assertEquals(1, r2.getSteps().size());
        assertEquals("查焊装车间停机", r2.getSteps().get(0).getDetail());

        // 2. Completing an older confirmId must NOT delete a newer confirmId's Redis session pointer
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(SqlConfirmRegistry.HITL_SESSION_KEY_PREFIX + "sess-multi")).thenReturn("confirm-new");

        DataAgentConfirmProperties props = new DataAgentConfirmProperties();
        SqlConfirmRegistry registry = new SqlConfirmRegistry(props, redis, null, true);

        CompiledQueryPlan plan = new CompiledQueryPlan(
                "sess-multi", "q", IntentResult.IntentType.METRIC_QUERY,
                null, "{}", null, "default", "SELECT 1", List.of(), 1.0, 1L, 1);
        registry.put(new PendingSqlConfirm("sess-multi", "confirm-old", plan));
        registry.put(new PendingSqlConfirm("sess-multi", "confirm-new", plan));

        assertTrue(registry.completeByConfirmId("confirm-old", true));
        verify(redis).delete(SqlConfirmRegistry.HITL_PENDING_KEY_PREFIX + "confirm-old");
        verify(redis, never()).delete(SqlConfirmRegistry.HITL_SESSION_KEY_PREFIX + "sess-multi");
    }

    @Test
    void hourlyTimeRangePresetsResolveDeterministicTimestampBounds() {
        SemanticTimeRange tr24 = new SemanticTimeRange();
        tr24.setPreset("LAST_24_HOURS");
        tr24.setAnchorDate("2026-03-05");
        assertTrue(tr24.isHourlyPreset());
        var b24 = tr24.resolveTimestampBounds();
        assertEquals(24 * 3600_000L, b24.endExclusive().getTime() - b24.startInclusive().getTime());

        SemanticTimeRange tr48 = new SemanticTimeRange();
        tr48.setPreset("LAST_48_HOURS");
        tr48.setAnchorDate("2026-03-05");
        var b48 = tr48.resolveTimestampBounds();
        assertEquals(48 * 3600_000L, b48.endExclusive().getTime() - b48.startInclusive().getTime());
    }
}
