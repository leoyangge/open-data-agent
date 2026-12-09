package io.opendataagent.memory;

import io.opendataagent.config.MemoryProperties;
import io.opendataagent.model.dto.dsl.SemanticFilter;
import io.opendataagent.model.dto.dsl.SemanticHaving;
import io.opendataagent.model.dto.dsl.SemanticOrderBy;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import io.opendataagent.model.dto.dsl.SemanticTimeDimension;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryContextRewriterTest {

    private final QueryContextRewriter rewriter = new QueryContextRewriter(null, new MemoryProperties());

    @Test
    void formatsCompleteMultiTurnContextWithoutNullEqualsNull() {
        SemanticQueryDSL dsl1 = new SemanticQueryDSL();
        dsl1.setEntity("work_order");
        dsl1.setMetrics(List.of("total_output", "completed_output"));
        dsl1.setDimensions(List.of("workshop_name"));
        SemanticTimeDimension td = new SemanticTimeDimension();
        td.setField("work_order.order_date");
        td.setGranularity("MONTH");
        dsl1.setTimeDimension(td);
        dsl1.setPresetFilters(List.of("abnormal_work_order"));

        SemanticFilter attrBetween = new SemanticFilter();
        attrBetween.setAttribute("actual_qty");
        attrBetween.setOperator("BETWEEN");
        attrBetween.setValues(List.of("300", "500"));

        SemanticFilter dimIn = new SemanticFilter();
        dimIn.setDimension("shift");
        dimIn.setOperator("IN");
        dimIn.setValues(List.of("DAY", "NIGHT"));
        dsl1.setFilters(List.of(attrBetween, dimIn));

        SemanticHaving having = new SemanticHaving();
        having.setMetric("total_output");
        having.setOperator("GT");
        having.setValue("200");
        dsl1.setHaving(List.of(having));

        SemanticOrderBy orderBy = new SemanticOrderBy();
        orderBy.setField("total_output");
        orderBy.setDirection("DESC");
        dsl1.setOrderBy(List.of(orderBy));
        dsl1.setLimit(5);

        SemanticQueryDSL dsl2 = new SemanticQueryDSL();
        dsl2.setEntity("work_order");
        dsl2.setMetric("yield_rate");
        dsl2.setDimensions(List.of("line_name"));

        SemanticSessionSnapshot s1 = SemanticSessionSnapshot.builder()
                .question("按月查异常工单各车间产量")
                .effectiveQuestion("按月查异常工单各车间产量")
                .dsl(dsl1)
                .build();
        SemanticSessionSnapshot s2 = SemanticSessionSnapshot.builder()
                .question("换成看各产线良品率")
                .effectiveQuestion("按产线查看异常工单良品率")
                .dsl(dsl2)
                .build();

        String desc = rewriter.buildContextDescription(List.of(s1, s2), "{\"focusAreas\":[\"冲压车间\"]}");
        assertTrue(desc.contains("【前序第1轮】"));
        assertTrue(desc.contains("【最近一轮】"));
        assertTrue(desc.contains("时间粒度: MONTH (field=work_order.order_date)"));
        assertTrue(desc.contains("命名业务规则: abnormal_work_order"));
        assertTrue(desc.contains("actual_qty BETWEEN [300, 500]"));
        assertTrue(desc.contains("shift IN [DAY, NIGHT]"));
        assertTrue(desc.contains("HAVING条件: total_output GT 200"));
        assertTrue(desc.contains("排序: total_output DESC"));
        assertTrue(desc.contains("条数上限: 5"));
        assertFalse(desc.contains("null=null"));
    }

    @Test
    void ellipsisDetectionMatchesFollowUpsWithoutFalsePositivesOnStandaloneQueries() {
        assertTrue(rewriter.shouldRewrite("那按天看呢？"));
        assertTrue(rewriter.shouldRewrite("再对比一下冲压车间"));
        assertTrue(rewriter.shouldRewrite("改按产线统计"));
        assertTrue(rewriter.shouldRewrite("换成大批量工单"));
        assertFalse(rewriter.shouldRewrite("按车间对比总产量和良品率"));
        assertFalse(rewriter.shouldRewrite("异常工单有多少单？"));

        // English follow-up / ellipsis patterns
        assertTrue(rewriter.shouldRewrite("What about welding workshop?"));
        assertTrue(rewriter.shouldRewrite("How about last month?"));
        assertTrue(rewriter.shouldRewrite("Change to weekly trend"));
        assertTrue(rewriter.shouldRewrite("Only for night shift"));
        assertTrue(rewriter.shouldRewrite("Compare with last year"));
        assertTrue(rewriter.shouldRewrite("Show by line instead"));
        assertTrue(rewriter.shouldRewrite("Also show scrap rate"));
        assertFalse(rewriter.shouldRewrite("Show total output by workshop"));
        assertFalse(rewriter.shouldRewrite("What is the yield rate for stamping workshop?"));
    }
}
