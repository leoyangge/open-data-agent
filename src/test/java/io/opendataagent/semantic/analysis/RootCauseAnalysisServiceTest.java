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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RootCauseAnalysisServiceTest {

    @Mock
    private IDslMetaDataService metaDataService;

    @Mock
    private BusinessDataSourceRouter dataSourceRouter;

    @Mock
    private SqlExecuteTool sqlExecuteTool;

    private DslEntity wo;
    private DslDimension workshopDim;
    private DslDimension lineDim;
    private RootCauseAnalysisService service;

    @BeforeEach
    void setUp() {
        wo = new DslEntity();
        wo.setEntityCode("work_order");
        wo.setPhysicalTable("work_orders");
        wo.setPrimaryKey("id");
        wo.setDefaultTimeColumn("order_date");
        wo.setDomainCode("manufacturing");

        workshopDim = new DslDimension();
        workshopDim.setDimensionCode("workshop_name");
        workshopDim.setDimensionName("车间");
        workshopDim.setEntityCode("work_order");
        workshopDim.setPhysicalColumn("work_orders.workshop_name");
        workshopDim.setIsQueryable(true);

        lineDim = new DslDimension();
        lineDim.setDimensionCode("line_name");
        lineDim.setDimensionName("产线");
        lineDim.setEntityCode("work_order");
        lineDim.setPhysicalColumn("work_orders.line_name");
        lineDim.setIsQueryable(true);

        lenient().when(metaDataService.getAllEntities()).thenReturn(List.of(wo));
        lenient().when(metaDataService.getAllDimensions()).thenReturn(List.of(workshopDim, lineDim));
        lenient().when(metaDataService.getAllRelations()).thenReturn(List.of());
        lenient().when(dataSourceRouter.resolveTranslator("default")).thenReturn(new PostgreSqlTranslator());

        service = new RootCauseAnalysisService(
                metaDataService, new SemanticDslEnricher(metaDataService), dataSourceRouter, sqlExecuteTool);
    }

    @Test
    void additivePeriodOverPeriodAttributesDropToActualDecliningWorkshopNotSmallest() {
        DslMetric totalOutput = new DslMetric();
        totalOutput.setMetricCode("total_output");
        totalOutput.setMetricName("总产量");
        totalOutput.setEntityCode("work_order");
        totalOutput.setAggregationType("SUM");
        totalOutput.setExpression("SUM(work_orders.actual_qty)");
        totalOutput.setUnit("件");
        totalOutput.setPolarity("POSITIVE");

        DslMetricDimension md = new DslMetricDimension();
        md.setMetricCode("total_output");
        md.setDimensionCode("workshop_name");

        when(metaDataService.getMetricByCode("total_output")).thenReturn(totalOutput);
        when(metaDataService.getMetricDimensionsByMetricCode("total_output")).thenReturn(List.of(md));

        // 1: cur overall (6500), 2: prev overall (7800), 3: cur by workshop, 4: prev by workshop
        // 冲压车间 dropped 6000 -> 4500 (-1500), 总装车间 grew 1800 -> 2000 (+200)
        when(sqlExecuteTool.executeSql(anyString(), anyString(), any(), any()))
                .thenReturn(List.of(Map.of("total_output", new BigDecimal("6500"))))
                .thenReturn(List.of(Map.of("total_output", new BigDecimal("7800"))))
                .thenReturn(List.of(
                        Map.of("workshop_name", "冲压车间", "total_output", new BigDecimal("4500")),
                        Map.of("workshop_name", "总装车间", "total_output", new BigDecimal("2000"))))
                .thenReturn(List.of(
                        Map.of("workshop_name", "冲压车间", "total_output", new BigDecimal("6000")),
                        Map.of("workshop_name", "总装车间", "total_output", new BigDecimal("1800"))));

        var report = service.analyze(
                "total_output", null, "THIS_MONTH", "MOM", null, null, "2026-03-15", "manufacturing", Map.of());

        assertEquals("PERIOD_COMPARISON", report.getAnalysisMode());
        assertEquals("LOW_ANOMALY", report.getDirection());
        assertEquals(new BigDecimal("-1300.00"), report.getOverallDelta());
        assertEquals(1, report.getDrilldowns().size());

        var top = report.getDrilldowns().get(0).getTopDrivers().get(0);
        // Must blame 冲压车间 (-1500), NOT the smallest workshop 总装车间 (+200)
        assertEquals("冲压车间", top.getSegmentValue());
        assertEquals(new BigDecimal("-1500.00"), top.getDeltaFromBaseline());
        assertTrue(report.toMarkdownSummary().contains("冲压车间"));
    }

    @Test
    void ratioPeriodOverPeriodDecomposesExactRateAndMixEffectsAvoidingSmallSampleTrap() {
        DslMetric yieldRate = new DslMetric();
        yieldRate.setMetricCode("yield_rate");
        yieldRate.setMetricName("良品率");
        yieldRate.setEntityCode("work_order");
        yieldRate.setAggregationType("RATIO");
        yieldRate.setExpression("ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)");
        yieldRate.setNumeratorExpression("SUM(work_orders.good_qty)");
        yieldRate.setDenominatorExpression("SUM(work_orders.actual_qty)");
        yieldRate.setUnit("%");
        yieldRate.setPolarity("POSITIVE");

        DslMetricDimension md = new DslMetricDimension();
        md.setMetricCode("yield_rate");
        md.setDimensionCode("line_name");

        when(metaDataService.getMetricByCode("yield_rate")).thenReturn(yieldRate);
        when(metaDataService.getMetricDimensionsByMetricCode("yield_rate")).thenReturn(List.of(md));

        // Cur: MainLine 4600/5000 (92%), PilotLine 4/5 (80%) -> overall 4604/5005 = 91.99%
        // Prev: MainLine 4900/5000 (98%), PilotLine 5/5 (100%) -> overall 4905/5005 = 98.00%
        // Overall drop = -6.01pp; MainLine accounts for ~-5.99pp, PilotLine only ~-0.02pp
        when(sqlExecuteTool.executeSql(anyString(), anyString(), any(), any()))
                .thenReturn(List.of(Map.of("__rca_num", new BigDecimal("4604"), "__rca_den", new BigDecimal("5005"))))
                .thenReturn(List.of(Map.of("__rca_num", new BigDecimal("4905"), "__rca_den", new BigDecimal("5005"))))
                .thenReturn(List.of(
                        Map.of("line_name", "冲压A1主力线", "__rca_num", new BigDecimal("4600"), "__rca_den", new BigDecimal("5000")),
                        Map.of("line_name", "试制小产线", "__rca_num", new BigDecimal("4"), "__rca_den", new BigDecimal("5"))))
                .thenReturn(List.of(
                        Map.of("line_name", "冲压A1主力线", "__rca_num", new BigDecimal("4900"), "__rca_den", new BigDecimal("5000")),
                        Map.of("line_name", "试制小产线", "__rca_num", new BigDecimal("5"), "__rca_den", new BigDecimal("5"))));

        var report = service.analyze(
                "yield_rate", null, "LAST_7_DAYS", "MOM", null, null, "2026-03-05", "manufacturing", Map.of());

        assertEquals("PERIOD_COMPARISON", report.getAnalysisMode());
        assertEquals("RATIO_DECOMPOSITION", report.getAttributionMethod());
        assertEquals(new BigDecimal("-6.01"), report.getOverallDelta());

        var drivers = report.getDrilldowns().get(0).getTopDrivers();
        assertEquals(2, drivers.size());
        // Main production line MUST rank #1 ahead of tiny pilot line despite pilot line having lower absolute rate (80% < 92%)
        assertEquals("冲压A1主力线", drivers.get(0).getSegmentValue());
        assertFalse(drivers.get(0).isSmallSample());
        assertTrue(drivers.get(1).isSmallSample());

        // Exact identity check: sum of (rateEffect + mixEffect) equals overallDelta within 0.02pp rounding
        BigDecimal sumImpact = drivers.stream()
                .map(RootCauseAnalysisService.DriverItem::getDeltaFromBaseline)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertTrue(sumImpact.subtract(report.getOverallDelta()).abs().compareTo(new BigDecimal("0.02")) <= 0,
                "Expected sum of impacts " + sumImpact + " to match overallDelta " + report.getOverallDelta());
    }

    @Test
    void weightedSnapshotRatioNeutralizesSmallSampleAndPolarityDrivesNegativeMetricDirection() {
        DslMetric yieldRate = new DslMetric();
        yieldRate.setMetricCode("yield_rate");
        yieldRate.setMetricName("良品率");
        yieldRate.setEntityCode("work_order");
        yieldRate.setAggregationType("RATIO");
        yieldRate.setExpression("ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)");
        yieldRate.setUnit("%");
        yieldRate.setPolarity("POSITIVE");

        DslMetricDimension md = new DslMetricDimension();
        md.setMetricCode("yield_rate");
        md.setDimensionCode("line_name");

        when(metaDataService.getMetricByCode("yield_rate")).thenReturn(yieldRate);
        when(metaDataService.getMetricDimensionsByMetricCode("yield_rate")).thenReturn(List.of(md));

        // Overall: 1897 / 2010 = 94.38%
        // MainLineA: 900/1000 (90.0%, weight 49.75%, weighted drag = -2.18pp)
        // MainLineB: 990/1000 (99.0%, weight 49.75%, positive lift)
        // TinyLine: 7/10 (70.0%, weight 0.50%, weighted drag = -0.12pp)
        when(sqlExecuteTool.executeSql(anyString(), anyString(), any(), any()))
                .thenReturn(List.of(Map.of("__rca_num", new BigDecimal("1897"), "__rca_den", new BigDecimal("2010"))))
                .thenReturn(List.of(
                        Map.of("line_name", "焊装主力线", "__rca_num", new BigDecimal("900"), "__rca_den", new BigDecimal("1000")),
                        Map.of("line_name", "冲压主力线", "__rca_num", new BigDecimal("990"), "__rca_den", new BigDecimal("1000")),
                        Map.of("line_name", "实验小线", "__rca_num", new BigDecimal("7"), "__rca_den", new BigDecimal("10"))));

        var report = service.analyze("yield_rate", null, null, "manufacturing", Map.of());
        assertEquals("SNAPSHOT_WEIGHTED", report.getAnalysisMode());
        assertEquals("焊装主力线", report.getDrilldowns().get(0).getTopDrivers().get(0).getSegmentValue());

        // Polarity-driven direction without domain keywords (e.g. generic metric named "custom_kpi" with NEGATIVE polarity)
        DslMetric negativeMetric = new DslMetric();
        negativeMetric.setMetricCode("custom_kpi");
        negativeMetric.setMetricName("自定义指标");
        negativeMetric.setPolarity("NEGATIVE");
        assertEquals("HIGH_ANOMALY", RootCauseAnalysisService.resolveDirection(null, negativeMetric, null));
    }
}
