package io.opendataagent.agent.trace;

import io.opendataagent.config.DataAgentTraceProperties;
import io.opendataagent.mapper.trace.TraceExecutionLogMapper;
import io.opendataagent.model.entity.trace.TraceExecutionLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pure JUnit 5 + Mockito unit tests for PostgreSQL trace persistence and {@link HostTraceRecorder} integration.
 */
@ExtendWith(MockitoExtension.class)
class TracePersistenceTest {

    @Mock
    private TraceExecutionLogMapper mapper;

    @Test
    void entityAndRecordRoundTripPreservesAllChatAndMcpFields() {
        HostTraceRecord source = new HostTraceRecord();
        source.setTraceId("trace-mcp-001");
        source.setSessionId("mcp-session-42");
        source.setUserId("operator-7");
        source.setChannel(HostTraceRecord.CHANNEL_MCP);
        source.setToolName("query_business_data");
        source.setDomainCode("manufacturing");
        source.setQuestion("按车间对比本月OEE");
        source.setIntent("DIMENSION_ANALYSIS");
        source.setTier("fast");
        source.setModelName("deepseek-chat");
        source.setStatus(HostTraceRecord.STATUS_FAILED);
        source.setDslJson("{\"metrics\":[\"oee\"],\"entity\":\"work_order\",\"dimensions\":[\"workshop_name\"]}");
        source.setSql("SELECT workshops.workshop_name, ROUND(SUM(work_orders.good_qty * work_orders.ideal_cycle_seconds) * 100.0 / NULLIF(SUM(work_orders.planned_runtime_minutes) * 60.0, 0), 2) AS oee FROM work_orders LEFT JOIN workshops ON work_orders.workshop_id = workshops.id GROUP BY workshops.workshop_name");
        source.setExplainCost(128.45);
        source.setExplainPlanRows(640L);
        source.setRowCount(4);
        source.setHitlApproved(Boolean.TRUE);
        source.setFailureStage("SQL_EXECUTE");
        source.setError("statement timeout exceeded");
        source.setStartTimeMs(1_700_000_000_000L);
        source.setEndTimeMs(1_700_000_001_250L);
        source.setDurationMs(1_250L);

        HostTraceRecord.Step step = new HostTraceRecord.Step();
        step.setName("compile-dsl");
        step.setDetail("attempts=1");
        step.setTimeMs(1_700_000_000_100L);
        step.setDurationMs(85L);
        source.getSteps().add(step);

        HostTraceRecord.ToolCallRecord toolCall = new HostTraceRecord.ToolCallRecord();
        toolCall.setLayer("host");
        toolCall.setName("call_sql_agent");
        toolCall.setToolCallId("tc-1");
        toolCall.setState("SUCCESS");
        toolCall.setStartTimeMs(1_700_000_000_200L);
        toolCall.setDurationMs(310L);
        source.getToolCalls().add(toolCall);

        HostTraceRecord.LlmCallRecord llmCall = new HostTraceRecord.LlmCallRecord();
        llmCall.setLayer("sql");
        llmCall.setStartTimeMs(1_700_000_000_250L);
        llmCall.setDurationMs(420L);
        llmCall.setInputTokens(950);
        llmCall.setOutputTokens(180);
        llmCall.setTotalTokens(1130);
        source.getLlmCalls().add(llmCall);

        TraceExecutionLog entity = TracePersistenceService.toEntity(source);
        assertNotNull(entity);
        entity.setId(99L);

        assertEquals("trace-mcp-001", entity.getTraceId());
        assertEquals("mcp-session-42", entity.getSessionId());
        assertEquals("operator-7", entity.getUserId());
        assertEquals(HostTraceRecord.CHANNEL_MCP, entity.getChannel());
        assertEquals("query_business_data", entity.getToolName());
        assertEquals("manufacturing", entity.getDomainCode());
        assertEquals("DIMENSION_ANALYSIS", entity.getIntent());
        assertEquals(source.getDslJson(), entity.getDslJson());
        assertEquals(source.getSql(), entity.getCompiledSql());
        assertEquals(128.45, entity.getExplainCost());
        assertEquals(640L, entity.getExplainPlanRows());
        assertEquals(4, entity.getRowCount());
        assertEquals(Boolean.TRUE, entity.getHitlApproved());
        assertEquals("SQL_EXECUTE", entity.getFailureStage());
        assertEquals("statement timeout exceeded", entity.getErrorMessage());
        assertNotNull(entity.getStepsJson());
        assertNotNull(entity.getToolCallsJson());
        assertNotNull(entity.getLlmCallsJson());

        HostTraceRecord restored = TracePersistenceService.toRecord(entity);
        assertNotNull(restored);
        assertEquals(source.getTraceId(), restored.getTraceId());
        assertEquals(source.getSessionId(), restored.getSessionId());
        assertEquals(source.getUserId(), restored.getUserId());
        assertEquals(source.getChannel(), restored.getChannel());
        assertEquals(source.getToolName(), restored.getToolName());
        assertEquals(source.getDomainCode(), restored.getDomainCode());
        assertEquals(source.getQuestion(), restored.getQuestion());
        assertEquals(source.getIntent(), restored.getIntent());
        assertEquals(source.getTier(), restored.getTier());
        assertEquals(source.getModelName(), restored.getModelName());
        assertEquals(source.getStatus(), restored.getStatus());
        assertEquals(source.getDslJson(), restored.getDslJson());
        assertEquals(source.getSql(), restored.getSql());
        assertEquals(source.getExplainCost(), restored.getExplainCost());
        assertEquals(source.getExplainPlanRows(), restored.getExplainPlanRows());
        assertEquals(source.getRowCount(), restored.getRowCount());
        assertEquals(source.getHitlApproved(), restored.getHitlApproved());
        assertEquals(source.getFailureStage(), restored.getFailureStage());
        assertEquals(source.getError(), restored.getError());
        assertEquals(source.getStartTimeMs(), restored.getStartTimeMs());
        assertEquals(source.getEndTimeMs(), restored.getEndTimeMs());
        assertEquals(source.getDurationMs(), restored.getDurationMs());

        assertEquals(1, restored.getSteps().size());
        assertEquals("compile-dsl", restored.getSteps().get(0).getName());
        assertEquals(85L, restored.getSteps().get(0).getDurationMs());

        assertEquals(1, restored.getToolCalls().size());
        assertEquals("call_sql_agent", restored.getToolCalls().get(0).getName());
        assertEquals("tc-1", restored.getToolCalls().get(0).getToolCallId());

        assertEquals(1, restored.getLlmCalls().size());
        assertEquals(1130, restored.getLlmCalls().get(0).getTotalTokens());
    }

    @Test
    void recorderFinishAndFailTriggerDbPersistence() {
        DataAgentTraceProperties props = new DataAgentTraceProperties();
        TracePersistenceService persistenceService = new TracePersistenceService(mapper, props);
        HostTraceRecorder recorder = new HostTraceRecorder(props, persistenceService);
        try {
            String t1 = recorder.start(
                    "sess-1", "u1", HostTraceRecord.CHANNEL_CHAT,
                    null, "manufacturing", "各车间总产量是多少");
            recorder.channel(t1, HostTraceRecord.CHANNEL_CHAT_FAST_PATH);
            recorder.queryMeta(t1, "METRIC_QUERY", "{\"metric\":\"total_output\"}",
                    "SELECT workshop_name, SUM(actual_qty) FROM work_orders GROUP BY workshop_name",
                    42.5, 120L);
            recorder.rowCount(t1, 3);
            recorder.finish(t1, HostTraceRecord.STATUS_COMPLETED);

            String t2 = recorder.start(
                    "sess-2", "u2", HostTraceRecord.CHANNEL_MCP,
                    "query_business_data", "manufacturing", "查询未知指标");
            recorder.failureStage(t2, "DSL_VALIDATE");
            recorder.fail(t2, HostTraceRecord.STATUS_FAILED, null, "未知指标 foo");

            ArgumentCaptor<TraceExecutionLog> captor = ArgumentCaptor.forClass(TraceExecutionLog.class);
            verify(mapper, timeout(2000).times(2)).upsertTrace(captor.capture());

            List<TraceExecutionLog> saved = captor.getAllValues();
            TraceExecutionLog first = saved.stream()
                    .filter(e -> t1.equals(e.getTraceId()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(HostTraceRecord.STATUS_COMPLETED, first.getStatus());
            assertEquals(HostTraceRecord.CHANNEL_CHAT_FAST_PATH, first.getChannel());
            assertEquals("METRIC_QUERY", first.getIntent());
            assertEquals(42.5, first.getExplainCost());
            assertEquals(120L, first.getExplainPlanRows());
            assertEquals(3, first.getRowCount());
            assertNotNull(first.getEndTimeMs());

            TraceExecutionLog second = saved.stream()
                    .filter(e -> t2.equals(e.getTraceId()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(HostTraceRecord.STATUS_FAILED, second.getStatus());
            assertEquals(HostTraceRecord.CHANNEL_MCP, second.getChannel());
            assertEquals("query_business_data", second.getToolName());
            assertEquals("DSL_VALIDATE", second.getFailureStage());
            assertEquals("未知指标 foo", second.getErrorMessage());
        } finally {
            persistenceService.shutdown();
        }
    }

    @Test
    void recorderGetFallsBackToDbWhenEvictedFromMemory() {
        DataAgentTraceProperties props = new DataAgentTraceProperties();
        props.setMaxRecords(1);
        TracePersistenceService persistenceService = new TracePersistenceService(mapper, props);
        HostTraceRecorder recorder = new HostTraceRecorder(props, persistenceService);
        try {
            String evictedTraceId = recorder.start("sess-old", "老查询");
            recorder.finish(evictedTraceId, HostTraceRecord.STATUS_COMPLETED);
            // Wait for async finish upsert to complete before stubbing additional mapper methods on the same mock
            verify(mapper, timeout(1_000)).upsertTrace(any(TraceExecutionLog.class));

            // Push out of in-memory ring (maxRecords=1)
            String newerTraceId = recorder.start("sess-new", "新查询");
            assertNotNull(recorder.get(newerTraceId));

            TraceExecutionLog dbEntity = new TraceExecutionLog();
            dbEntity.setId(7L);
            dbEntity.setTraceId(evictedTraceId);
            dbEntity.setSessionId("sess-old");
            dbEntity.setChannel(HostTraceRecord.CHANNEL_CHAT);
            dbEntity.setDomainCode("default");
            dbEntity.setQuestion("老查询");
            dbEntity.setStatus(HostTraceRecord.STATUS_COMPLETED);
            dbEntity.setCompiledSql("SELECT 1");
            dbEntity.setStartTimeMs(1_700_000_000_000L);
            dbEntity.setEndTimeMs(1_700_000_000_100L);
            dbEntity.setDurationMs(100L);

            when(mapper.selectByTraceId(evictedTraceId)).thenReturn(dbEntity);
            when(mapper.selectByTraceId("sess-old")).thenReturn(null);
            when(mapper.selectLatestBySessionId("sess-old")).thenReturn(dbEntity);

            HostTraceRecord byTraceId = recorder.get(evictedTraceId);
            assertNotNull(byTraceId);
            assertEquals(evictedTraceId, byTraceId.getTraceId());
            assertEquals("SELECT 1", byTraceId.getSql());

            HostTraceRecord bySessionId = recorder.get("sess-old");
            assertNotNull(bySessionId);
            assertEquals(evictedTraceId, bySessionId.getTraceId());
        } finally {
            persistenceService.shutdown();
        }
    }

    @Test
    void listRecentMergesInMemoryAndDbDeduplicatesFiltersAndSortsDescending() {
        DataAgentTraceProperties props = new DataAgentTraceProperties();
        TracePersistenceService persistenceService = new TracePersistenceService(mapper, props);
        HostTraceRecorder recorder = new HostTraceRecorder(props, persistenceService);
        try {
            // In-memory MCP record (most recent, currently COMPLETED in memory)
            String memMcpId = recorder.start(
                    "s-mem-mcp", "u1", HostTraceRecord.CHANNEL_MCP,
                    "query_business_data", "manufacturing", "内存MCP最新请求");
            HostTraceRecord memMcp = recorder.get(memMcpId);
            memMcp.setStartTimeMs(3_000L);
            memMcp.setStatus(HostTraceRecord.STATUS_COMPLETED);

            // In-memory Chat record (different channel -> should be filtered out when channel=MCP)
            String memChatId = recorder.start(
                    "s-mem-chat", "u1", HostTraceRecord.CHANNEL_CHAT,
                    null, "manufacturing", "内存Chat请求");
            recorder.get(memChatId).setStartTimeMs(4_000L);
            recorder.get(memChatId).setStatus(HostTraceRecord.STATUS_COMPLETED);

            // DB returns a stale duplicate of memMcpId + two older historical MCP records
            TraceExecutionLog dbDuplicate = new TraceExecutionLog();
            dbDuplicate.setId(10L);
            dbDuplicate.setTraceId(memMcpId);
            dbDuplicate.setSessionId("s-mem-mcp");
            dbDuplicate.setChannel(HostTraceRecord.CHANNEL_MCP);
            dbDuplicate.setDomainCode("manufacturing");
            dbDuplicate.setQuestion("DB旧副本不应覆盖内存");
            dbDuplicate.setStatus(HostTraceRecord.STATUS_COMPLETED);
            dbDuplicate.setStartTimeMs(3_000L);

            TraceExecutionLog dbMid = new TraceExecutionLog();
            dbMid.setId(9L);
            dbMid.setTraceId("db-mcp-mid");
            dbMid.setSessionId("s-db-mid");
            dbMid.setChannel(HostTraceRecord.CHANNEL_MCP);
            dbMid.setDomainCode("manufacturing");
            dbMid.setQuestion("DB中间记录");
            dbMid.setStatus(HostTraceRecord.STATUS_COMPLETED);
            dbMid.setStartTimeMs(2_000L);

            TraceExecutionLog dbOld = new TraceExecutionLog();
            dbOld.setId(8L);
            dbOld.setTraceId("db-mcp-old");
            dbOld.setSessionId("s-db-old");
            dbOld.setChannel(HostTraceRecord.CHANNEL_MCP);
            dbOld.setDomainCode("manufacturing");
            dbOld.setQuestion("DB最老记录");
            dbOld.setStatus(HostTraceRecord.STATUS_COMPLETED);
            dbOld.setStartTimeMs(1_000L);

            when(mapper.selectRecent(
                    eq(HostTraceRecord.CHANNEL_MCP),
                    eq(HostTraceRecord.STATUS_COMPLETED),
                    eq("manufacturing"),
                    eq(2)))
                    .thenReturn(List.of(dbDuplicate, dbMid, dbOld));

            List<HostTraceRecord> result = recorder.listRecent(
                    HostTraceRecord.CHANNEL_MCP,
                    HostTraceRecord.STATUS_COMPLETED,
                    "manufacturing",
                    2);

            assertEquals(2, result.size());
            // First must be the in-memory copy (deduplicated, preferring in-memory state)
            assertEquals(memMcpId, result.get(0).getTraceId());
            assertEquals("内存MCP最新请求", result.get(0).getQuestion());
            // Second must be dbMid (descending startTimeMs, limited to 2 so dbOld is trimmed)
            assertEquals("db-mcp-mid", result.get(1).getTraceId());
        } finally {
            persistenceService.shutdown();
        }
    }

    @Test
    void persistenceServiceHandlesDbExceptionsAndDisabledModeGracefully() {
        DataAgentTraceProperties props = new DataAgentTraceProperties();
        TracePersistenceService service = new TracePersistenceService(mapper, props);
        try {
            HostTraceRecord record = new HostTraceRecord();
            record.setTraceId("trace-err-1");
            record.setSessionId("sess-err-1");
            record.setStartTimeMs(System.currentTimeMillis());

            doThrow(new RuntimeException("connection refused")).when(mapper).upsertTrace(any());
            when(mapper.selectByTraceId("trace-err-1")).thenThrow(new RuntimeException("db down"));
            when(mapper.selectRecent(isNull(), isNull(), isNull(), anyInt()))
                    .thenThrow(new RuntimeException("db down"));
            when(mapper.deleteExpiredBefore(anyInt())).thenThrow(new RuntimeException("db down"));

            assertDoesNotThrow(() -> service.persistNow(record));
            assertNull(service.findByTraceIdOrSessionId("trace-err-1"));
            assertTrue(service.listRecent(null, null, null, 20).isEmpty());
            assertDoesNotThrow(service::cleanupExpiredTraces);

            // 1-arg constructor degrades cleanly to in-memory only
            HostTraceRecorder inMemoryOnly = new HostTraceRecorder(props);
            String memOnlyId = inMemoryOnly.start("sess-mem-only", "单机无库测试");
            inMemoryOnly.finish(memOnlyId, HostTraceRecord.STATUS_COMPLETED);
            assertEquals(1, inMemoryOnly.listRecent().size());
            assertEquals(memOnlyId, inMemoryOnly.get(memOnlyId).getTraceId());

            // Disabled mode must skip mapper completely
            DataAgentTraceProperties disabledProps = new DataAgentTraceProperties();
            disabledProps.setDbEnabled(false);
            TracePersistenceService disabledService = new TracePersistenceService(mapper, disabledProps);
            try {
                assertFalse(disabledService.isEnabled());
                disabledService.persistNow(record);
                assertNull(disabledService.findByTraceIdOrSessionId("trace-disabled"));
                assertTrue(disabledService.listRecent(null, null, null, 10).isEmpty());
                disabledService.cleanupExpiredTraces();
                verify(mapper, never()).selectByTraceId("trace-disabled");
            } finally {
                disabledService.shutdown();
            }
        } finally {
            service.shutdown();
        }
    }
}
