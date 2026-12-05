package io.opendataagent.semantic.analysis;

import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslMetricDimension;
import io.opendataagent.semantic.enricher.SemanticDslEnricher;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.translator.PostgreSqlTranslator;
import io.opendataagent.tools.SqlExecuteTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RootCauseAnalysisServiceTest {

    @Mock
    private IDslMetaDataService metaDataService;

    @Mock
    private BusinessDataSourceRouter dataSourceRouter;

    @Mock
    private SqlExecuteTool sqlExecuteTool;

    @Test
    void drillsDownAcrossCompatibleDimensionsAndComputesBaselineDeviations() {
        DslEntity wo = new DslEntity();
        wo.setEntityCode("work_order");
        wo.setPhysicalTable("work_orders");
        wo.setPrimaryKey("id");
        wo.setDomainCode("manufacturing");

        DslMetric yieldRate = new DslMetric();
        yieldRate.setMetricCode("yield_rate");
        yieldRate.setMetricName("良品率");
        yieldRate.setEntityCode("work_order");
        yieldRate.setExpression("ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)");

        DslDimension shift = new DslDimension();
        shift.setDimensionCode("shift");
        shift.setDimensionName("班次");
        shift.setEntityCode("work_order");
        shift.setPhysicalColumn("shift");
        shift.setIsQueryable(true);

        DslMetricDimension md = new DslMetricDimension();
        md.setMetricCode("yield_rate");
        md.setDimensionCode("shift");

        when(metaDataService.getMetricByCode("yield_rate")).thenReturn(yieldRate);
        when(metaDataService.getAllEntities()).thenReturn(List.of(wo));
        when(metaDataService.getAllDimensions()).thenReturn(List.of(shift));
        when(metaDataService.getAllRelations()).thenReturn(List.of());
        when(metaDataService.getMetricDimensionsByMetricCode("yield_rate")).thenReturn(List.of(md));
        when(dataSourceRouter.resolveTranslator("default")).thenReturn(new PostgreSqlTranslator());

        // 1st call = baseline, 2nd call = shift breakdown
        when(sqlExecuteTool.executeSql(anyString(), anyString(), any()))
                .thenReturn(List.of(Map.of("yield_rate", new BigDecimal("96.50"))))
                .thenReturn(List.of(
                        Map.of("shift", "NIGHT", "yield_rate", new BigDecimal("91.20")),
                        Map.of("shift", "DAY", "yield_rate", new BigDecimal("98.10"))));

        RootCauseAnalysisService service = new RootCauseAnalysisService(
                metaDataService, new SemanticDslEnricher(metaDataService), dataSourceRouter, sqlExecuteTool);

        var report = service.analyze("yield_rate", null, null, "manufacturing", Map.of());
        assertEquals("LOW_ANOMALY", report.getDirection());
        assertEquals(new BigDecimal("96.50"), report.getBaselineValue());
        assertEquals(1, report.getDrilldowns().size());
        assertEquals("NIGHT", report.getDrilldowns().get(0).getTopDrivers().get(0).getSegmentValue());
        assertEquals(new BigDecimal("-5.30"),
                report.getDrilldowns().get(0).getTopDrivers().get(0).getDeltaFromBaseline());
        assertTrue(report.toMarkdownSummary().contains("相对基线 -5.30"));
    }
}
