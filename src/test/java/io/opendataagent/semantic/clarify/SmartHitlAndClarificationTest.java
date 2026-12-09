package io.opendataagent.semantic.clarify;

import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslMetric;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SmartHitlAndClarificationTest {

    @Test
    void smartHitlAutoApprovesLowCostAndBlocksHighCostOrSensitiveTables() {
        DataAgentConfirmProperties props = new DataAgentConfirmProperties();
        props.setEnabled(true);
        props.setMode("smart");
        props.setSmartCostThreshold(500.0);
        props.setSmartPlanRowsThreshold(5000L);
        props.setSmartMaxAutoJoins(2);
        props.setSmartDetailAutoLimit(50);
        props.setSensitiveTables(List.of("payroll_records"));

        EnrichedQueryDSL simpleAgg = new EnrichedQueryDSL();
        simpleAgg.setMainPhysicalTable("work_orders");
        simpleAgg.setDetailQuery(false);
        simpleAgg.setJoins(List.of());
        simpleAgg.setLimit(1000);

        // Low cost aggregate -> auto approve
        assertFalse(props.evaluate(simpleAgg, 24.5, 100L).requireConfirm());

        // High EXPLAIN cost -> require confirm
        assertTrue(props.evaluate(simpleAgg, 1200.0, 100L).requireConfirm());

        // High EXPLAIN rows -> require confirm
        assertTrue(props.evaluate(simpleAgg, 50.0, 10_000L).requireConfirm());

        // Missing EXPLAIN metrics -> fail safe confirm
        assertTrue(props.evaluate(simpleAgg, -1.0, -1L).requireConfirm());

        // Large detail query -> require confirm
        EnrichedQueryDSL bigDetail = new EnrichedQueryDSL();
        bigDetail.setMainPhysicalTable("work_orders");
        bigDetail.setDetailQuery(true);
        bigDetail.setLimit(200);
        assertTrue(props.evaluate(bigDetail, 15.0, 50L).requireConfirm());

        // Sensitive table -> always require confirm even at low cost
        EnrichedQueryDSL sensitive = new EnrichedQueryDSL();
        sensitive.setMainPhysicalTable("hr.payroll_records");
        sensitive.setDetailQuery(false);
        assertTrue(props.evaluate(sensitive, 5.0, 10L).requireConfirm());

        // Mode = always -> always require confirm
        props.setMode("always");
        assertTrue(props.evaluate(simpleAgg, 1.0, 1L).requireConfirm());

        // Disabled -> never confirm
        props.setEnabled(false);
        assertFalse(props.evaluate(sensitive, 99999.0, 999999L).requireConfirm());
    }

    @Test
    void clarificationFlagsCompetingOrUltraVagueQueriesAndAllowsSpecificOnes() {
        QueryClarificationService svc = new QueryClarificationService();

        DslMetric m1 = new DslMetric();
        m1.setMetricCode("total_output");
        m1.setMetricName("总产量");
        m1.setDescription("生产工单实际总产量");

        DslMetric m2 = new DslMetric();
        m2.setMetricCode("completed_output");
        m2.setMetricName("已完工产量");
        m2.setDescription("仅统计已完工工单实际产量");

        DslDimension dim = new DslDimension();
        dim.setDimensionCode("workshop_name");
        dim.setDimensionName("车间");

        DslCandidate cand = new DslCandidate();
        cand.setMetrics(List.of(m1, m2));
        cand.setDimensions(List.of(dim));

        // Ambiguous stem "产量" matches both 总产量 and 已完工产量 -> clarify
        var ambiguous = svc.analyze("看一下产量", cand);
        assertTrue(ambiguous.needsClarification());
        assertTrue(ambiguous.suggestedQuestions().size() >= 2);
        assertTrue(ambiguous.formatPromptHint().contains("澄清提示"));

        // Ultra-vague prompt -> clarify
        var vague = svc.analyze("帮我看看数据", cand);
        assertTrue(vague.needsClarification());

        // Specific metric named -> clear, do NOT clarify
        assertFalse(svc.analyze("按车间查总产量", cand).needsClarification());
        assertFalse(svc.analyze("列出已延期工单明细", cand).needsClarification());
    }

    @Test
    void clarificationIsDomainAgnosticAndSupportsEnglishQueries() {
        QueryClarificationService svc = new QueryClarificationService();

        DslMetric m1 = new DslMetric();
        m1.setMetricCode("total_revenue");
        m1.setMetricName("Total Revenue");
        m1.setDescription("Gross order revenue");

        DslMetric m2 = new DslMetric();
        m2.setMetricCode("net_revenue");
        m2.setMetricName("Net Revenue");
        m2.setDescription("Revenue after refunds");

        DslDimension dim = new DslDimension();
        dim.setDimensionCode("region");
        dim.setDimensionName("Region");

        DslCandidate cand = new DslCandidate();
        cand.setMetrics(List.of(m1, m2));
        cand.setDimensions(List.of(dim));

        // Ambiguous English stem "revenue" matches both Total Revenue and Net Revenue -> clarify
        assertTrue(svc.analyze("show revenue", cand).needsClarification());

        // Ultra-vague English prompt -> clarify
        assertTrue(svc.analyze("check data", cand).needsClarification());

        // Specific English metric or detail/trend intent -> do NOT clarify
        assertFalse(svc.analyze("What is Total Revenue?", cand).needsClarification());
        assertFalse(svc.analyze("List all records", cand).needsClarification());
        assertFalse(svc.analyze("monthly trend", cand).needsClarification());
    }
}
