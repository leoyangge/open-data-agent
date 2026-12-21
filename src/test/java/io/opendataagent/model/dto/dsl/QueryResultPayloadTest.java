package io.opendataagent.model.dto.dsl;

import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryResultPayloadTest {

    @Test
    void buildsStructuredPayloadWithChartHintsAndMetricTransparencyCards() {
        AgentSessionContext session = new AgentSessionContext();
        session.setQuestion("按天对比总产量和已完工产量");
        session.setDatasourceCode("default");
        session.setSql("SELECT ...");
        session.setParams(List.of());
        session.setExplainTotalCost(18.5);
        session.setExplainPlanRows(5L);

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetrics(List.of("total_output", "completed_output"));
        dsl.setPresetFilters(List.of("abnormal_work_order"));
        SemanticTimeRange tr = new SemanticTimeRange();
        tr.setPreset("LAST_7_DAYS");
        dsl.setTimeRange(tr);
        session.setDsl(dsl);

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDetailQuery(false);
        EnrichedQueryDSL.TimeBucket tb = new EnrichedQueryDSL.TimeBucket();
        tb.setAlias("time_bucket");
        tb.setGranularity("DAY");
        enriched.setTimeBucket(tb);
        session.setEnrichedDsl(enriched);

        DslMetric m1 = new DslMetric();
        m1.setMetricCode("total_output");
        m1.setMetricName("总产量");
        m1.setExpression("SUM(work_orders.actual_qty)");
        DslMetric m2 = new DslMetric();
        m2.setMetricCode("completed_output");
        m2.setMetricName("已完工产量");
        m2.setExpression("SUM(work_orders.actual_qty)");
        m2.setFilterExpression("work_orders.status = 'COMPLETED'");
        DslFilter nf = new DslFilter();
        nf.setFilterCode("abnormal_work_order");
        nf.setFilterName("异常工单");

        DslCandidate cand = new DslCandidate();
        cand.setMetrics(List.of(m1, m2));
        cand.setNamedFilters(List.of(nf));
        session.setCandidate(cand);

        Map<String, Object> r1 = new LinkedHashMap<>();
        r1.put("time_bucket", "2026-03-01");
        r1.put("total_output", 965);
        r1.put("completed_output", 965);
        Map<String, Object> r2 = new LinkedHashMap<>();
        r2.put("time_bucket", "2026-03-02");
        r2.put("total_output", 803);
        r2.put("completed_output", 803);
        session.setQueryResult(List.of(r1, r2));

        QueryResultPayload payload = QueryResultPayload.fromSession(session);
        assertNotNull(payload);
        assertEquals("LINE", payload.getChartHint());
        assertEquals(2, payload.getRowCount());
        assertEquals(List.of("time_bucket", "total_output", "completed_output"), payload.getColumns());
        assertEquals(2, payload.getMetricDefinitions().size());
        assertEquals("work_orders.status = 'COMPLETED'", payload.getMetricDefinitions().get(1).getFilterExpression());
        assertTrue(payload.getAppliedFilters().stream().anyMatch(f -> f.contains("LAST_7_DAYS")));
        assertTrue(payload.getAppliedFilters().stream().anyMatch(f -> f.contains("异常工单")));
    }

    @Test
    void boundsLlmToolResultSampleAndFlagsSafetyRowCapTruncation() {
        List<Map<String, Object>> bigRows = new java.util.ArrayList<>();
        for (int i = 1; i <= 500; i++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("order_no", "WO-" + i);
            r.put("actual_qty", i * 10);
            bigRows.add(r);
        }

        // 1. LLM tool result truncates serialized JSON to first 30 rows & includes safety cap warning
        String llmText = io.opendataagent.semantic.pipeline.SemanticQueryPipeline.formatToolResultForLlm(bigRows, 30, 500);
        assertTrue(llmText.contains("返回 500 行数据"));
        assertTrue(llmText.contains("已触达安全返回行数上限（500 行）"));
        assertTrue(llmText.contains("仅向模型展示前 30 行样本"));
        assertTrue(llmText.contains("\"WO-30\""));
        assertTrue(!llmText.contains("\"WO-31\""));

        // 2. Frontend payload caps UI rows at 200 and surfaces explicit truncation notice
        AgentSessionContext session = new AgentSessionContext();
        session.setQueryResult(bigRows);
        QueryResultPayload payload = QueryResultPayload.fromSession(session, 500);
        assertNotNull(payload);
        assertEquals(500, payload.getRowCount());
        assertEquals(200, payload.getRows().size());
        assertTrue(payload.isTruncated());
        assertTrue(payload.isHitSafetyLimit());
        assertNotNull(payload.getTruncationNotice());
        assertTrue(payload.getTruncationNotice().contains("500 行"));
    }
}
