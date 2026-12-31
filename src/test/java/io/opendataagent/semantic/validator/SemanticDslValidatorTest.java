package io.opendataagent.semantic.validator;

import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticComparison;
import io.opendataagent.model.dto.dsl.SemanticFilter;
import io.opendataagent.model.dto.dsl.SemanticHaving;
import io.opendataagent.model.dto.dsl.SemanticOrderBy;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticTimeDimension;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
import io.opendataagent.model.dto.dsl.SemanticWindowRank;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslMetricDimension;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SemanticDslValidatorTest {

    @Mock
    private IDslMetaDataService metaDataService;

    private SemanticDslValidator validator;

    @BeforeEach
    void setUp() {
        validator = new SemanticDslValidator(metaDataService);
    }

    @Test
    void rejectsNonQueryableDimension() {
        DslMetric metric = new DslMetric();
        metric.setMetricCode("avg_score");
        metric.setEntityCode("score");
        when(metaDataService.getMetricByCode("avg_score")).thenReturn(metric);

        DslDimension dim = new DslDimension();
        dim.setDimensionCode("secret_col");
        dim.setIsQueryable(false);
        when(metaDataService.getAllDimensions()).thenReturn(List.of(dim));

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("avg_score");
        dsl.setEntity("score");
        dsl.setDimensions(List.of("secret_col"));

        var result = validator.validate(dsl, IntentResult.IntentType.DIMENSION_ANALYSIS);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("不允许用于分组查询")));
    }

    @Test
    void enforcesRequiredMetricDimensions() {
        DslMetric metric = new DslMetric();
        metric.setMetricCode("avg_score");
        metric.setEntityCode("score");
        when(metaDataService.getMetricByCode("avg_score")).thenReturn(metric);

        DslMetricDimension req = new DslMetricDimension();
        req.setMetricCode("avg_score");
        req.setDimensionCode("exam_term");
        req.setIsRequired(true);
        when(metaDataService.getMetricDimensionsByMetricCode("avg_score"))
                .thenReturn(List.of(req));

        SemanticQueryDSL missing = new SemanticQueryDSL();
        missing.setMetric("avg_score");
        missing.setEntity("score");

        var fail = validator.validate(missing, IntentResult.IntentType.METRIC_QUERY);
        assertFalse(fail.valid());
        assertTrue(fail.errors().stream().anyMatch(e -> e.contains("缺少必选维度")));

        DslDimension termDim = new DslDimension();
        termDim.setDimensionCode("exam_term");
        termDim.setIsQueryable(true);
        when(metaDataService.getDimensionByCode("exam_term")).thenReturn(termDim);
        when(metaDataService.getDimensionValuesByCodes(List.of("exam_term"))).thenReturn(List.of());

        SemanticFilter f = new SemanticFilter();
        f.setDimension("exam_term");
        f.setValue("2026-spring");
        missing.setFilters(List.of(f));

        var ok = validator.validate(missing, IntentResult.IntentType.METRIC_QUERY);
        assertTrue(ok.valid());
    }

    @Test
    void allowsFreeValueWhenNoEnumConfiguredAndValidatesEnumWhenConfigured() {
        DslMetric metric = new DslMetric();
        metric.setMetricCode("avg_score");
        metric.setEntityCode("score");
        when(metaDataService.getMetricByCode("avg_score")).thenReturn(metric);

        DslDimension stuName = new DslDimension();
        stuName.setDimensionCode("student_name");
        when(metaDataService.getDimensionByCode("student_name")).thenReturn(stuName);
        when(metaDataService.getDimensionValuesByCodes(List.of("student_name"))).thenReturn(List.of());

        DslDimension subject = new DslDimension();
        subject.setDimensionCode("subject");
        when(metaDataService.getDimensionByCode("subject")).thenReturn(subject);

        DslDimensionValue math = new DslDimensionValue();
        math.setDimensionCode("subject");
        math.setValueCode("MATH");
        math.setValueName("数学");
        math.setPhysicalValue("数学");
        when(metaDataService.getDimensionValuesByCodes(List.of("subject"))).thenReturn(List.of(math));

        SemanticFilter freeFilter = new SemanticFilter();
        freeFilter.setDimension("student_name");
        freeFilter.setValue("张三");

        SemanticFilter badEnum = new SemanticFilter();
        badEnum.setDimension("subject");
        badEnum.setValue("UNKNOWN");

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("avg_score");
        dsl.setEntity("score");
        dsl.setFilters(List.of(freeFilter, badEnum));

        var result = validator.validate(dsl, IntentResult.IntentType.METRIC_QUERY);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().noneMatch(e -> e.contains("student_name")));
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("subject")));
    }

    @Test
    void validatesExtendedDslFieldsAndOperators() {
        DslMetric avgScore = new DslMetric();
        avgScore.setMetricCode("avg_score");
        avgScore.setEntityCode("score");
        DslMetric maxScore = new DslMetric();
        maxScore.setMetricCode("max_score");
        maxScore.setEntityCode("score");
        when(metaDataService.getMetricByCode("avg_score")).thenReturn(avgScore);
        when(metaDataService.getMetricByCode("max_score")).thenReturn(maxScore);

        DslDimension grade = new DslDimension();
        grade.setDimensionCode("grade");
        grade.setIsQueryable(true);
        when(metaDataService.getAllDimensions()).thenReturn(List.of(grade));

        DslAttribute scoreAttr = new DslAttribute();
        scoreAttr.setEntityCode("score");
        scoreAttr.setAttributeCode("score_value");
        scoreAttr.setIsQueryable(true);
        when(metaDataService.getAttributesByEntityCode("score")).thenReturn(List.of(scoreAttr));

        SemanticFilter attrFilter = new SemanticFilter();
        attrFilter.setAttribute("score_value");
        attrFilter.setOperator("BETWEEN");
        attrFilter.setValues(List.of("60", "90"));

        SemanticHaving having = new SemanticHaving();
        having.setMetric("avg_score");
        having.setOperator("GT");
        having.setValue("80");

        SemanticOrderBy orderBy = new SemanticOrderBy();
        orderBy.setField("max_score");
        orderBy.setDirection("DESC");

        SemanticQueryDSL validDsl = new SemanticQueryDSL();
        validDsl.setMetrics(List.of("avg_score", "max_score"));
        validDsl.setEntity("score");
        validDsl.setDimensions(List.of("grade"));
        validDsl.setFilters(List.of(attrFilter));
        validDsl.setHaving(List.of(having));
        validDsl.setOrderBy(List.of(orderBy));
        validDsl.setLimit(10);

        assertTrue(validator.validate(validDsl, IntentResult.IntentType.DIMENSION_ANALYSIS).valid());

        SemanticFilter badBetween = new SemanticFilter();
        badBetween.setAttribute("score_value");
        badBetween.setOperator("BETWEEN");
        badBetween.setValues(List.of("60"));

        SemanticHaving badHaving = new SemanticHaving();
        badHaving.setMetric("avg_score");
        badHaving.setOperator("GT");
        badHaving.setValue("abc");

        SemanticOrderBy badOrder = new SemanticOrderBy();
        badOrder.setField("unknown_col");
        badOrder.setDirection("SIDEWAYS");

        SemanticQueryDSL badDsl = new SemanticQueryDSL();
        badDsl.setMetrics(List.of("avg_score"));
        badDsl.setEntity("score");
        badDsl.setFilters(List.of(badBetween));
        badDsl.setHaving(List.of(badHaving));
        badDsl.setOrderBy(List.of(badOrder));
        badDsl.setLimit(0);

        var invalid = validator.validate(badDsl, IntentResult.IntentType.METRIC_QUERY);
        assertFalse(invalid.valid());
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("BETWEEN")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("HAVING")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("排序方向")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("排序字段不存在")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("limit")));
    }

    @Test
    void rejectsAmbiguousBareAttributeAndAcceptsEntityQualifiedAttribute() {
        DslEntity wo = new DslEntity();
        wo.setEntityCode("work_order");
        DslEntity eq = new DslEntity();
        eq.setEntityCode("equipment");
        when(metaDataService.getAllEntities()).thenReturn(List.of(wo, eq));

        DslAttribute woStatus = new DslAttribute();
        woStatus.setEntityCode("work_order");
        woStatus.setAttributeCode("status");
        woStatus.setIsQueryable(true);
        DslAttribute eqStatus = new DslAttribute();
        eqStatus.setEntityCode("equipment");
        eqStatus.setAttributeCode("status");
        eqStatus.setIsQueryable(true);
        when(metaDataService.getAttributesByEntityCode("work_order")).thenReturn(List.of(woStatus));
        when(metaDataService.getAttributesByEntityCode("equipment")).thenReturn(List.of(eqStatus));

        SemanticQueryDSL ambiguous = new SemanticQueryDSL();
        ambiguous.setEntity("work_order");
        ambiguous.setAttributes(List.of("status"));

        var fail = validator.validate(ambiguous, IntentResult.IntentType.DETAIL_QUERY);
        assertFalse(fail.valid());
        assertTrue(fail.errors().stream().anyMatch(e -> e.contains("跨表歧义")));

        SemanticQueryDSL qualified = new SemanticQueryDSL();
        qualified.setEntity("work_order");
        qualified.setAttributes(List.of("equipment.status"));

        var ok = validator.validate(qualified, IntentResult.IntentType.DETAIL_QUERY);
        assertTrue(ok.valid());
    }

    @Test
    void enforcesStrictMetricDimensionToggleHavingEntityAndAggregateOrderBy() {
        DslMetric totalOutput = new DslMetric();
        totalOutput.setMetricCode("total_output");
        totalOutput.setEntityCode("work_order");
        DslMetric equipCount = new DslMetric();
        equipCount.setMetricCode("equipment_count");
        equipCount.setEntityCode("equipment");
        when(metaDataService.getMetricByCode("total_output")).thenReturn(totalOutput);
        when(metaDataService.getMetricByCode("equipment_count")).thenReturn(equipCount);

        DslDimension workshop = new DslDimension();
        workshop.setDimensionCode("workshop_name");
        workshop.setIsQueryable(true);
        DslDimension shift = new DslDimension();
        shift.setDimensionCode("shift");
        shift.setIsQueryable(true);
        when(metaDataService.getAllDimensions()).thenReturn(List.of(workshop, shift));
        when(metaDataService.getDimensionByCode("shift")).thenReturn(shift);

        SemanticHaving crossEntityHaving = new SemanticHaving();
        crossEntityHaving.setMetric("equipment_count");
        crossEntityHaving.setOperator("GT");
        crossEntityHaving.setValue("2");

        SemanticOrderBy ungroupedOrder = new SemanticOrderBy();
        ungroupedOrder.setField("shift");
        ungroupedOrder.setDirection("ASC");

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("total_output");
        dsl.setEntity("work_order");
        dsl.setDimensions(List.of("workshop_name"));
        dsl.setHaving(List.of(crossEntityHaving));
        dsl.setOrderBy(List.of(ungroupedOrder));

        validator.setStrictMetricDimension(true);
        var result = validator.validate(dsl, IntentResult.IntentType.DIMENSION_ANALYSIS);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("严格模式已拦截")));
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("HAVING 指标")));
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("ORDER BY 字段")));
    }

    @Test
    void validatesTimeDimensionTrendQueries() {
        DslMetric totalOutput = new DslMetric();
        totalOutput.setMetricCode("total_output");
        totalOutput.setEntityCode("work_order");
        when(metaDataService.getMetricByCode("total_output")).thenReturn(totalOutput);

        DslAttribute orderDate = new DslAttribute();
        orderDate.setEntityCode("work_order");
        orderDate.setAttributeCode("order_date");
        orderDate.setIsQueryable(true);
        when(metaDataService.getAttributesByEntityCode("work_order")).thenReturn(List.of(orderDate));

        SemanticTimeDimension td = new SemanticTimeDimension();
        td.setField("order_date");
        td.setGranularity("MONTH");

        SemanticOrderBy orderBy = new SemanticOrderBy();
        orderBy.setField("time_bucket");
        orderBy.setDirection("ASC");

        SemanticQueryDSL validTrend = new SemanticQueryDSL();
        validTrend.setMetric("total_output");
        validTrend.setEntity("work_order");
        validTrend.setTimeDimension(td);
        validTrend.setOrderBy(List.of(orderBy));

        assertTrue(validator.validate(validTrend, IntentResult.IntentType.DIMENSION_ANALYSIS).valid());

        SemanticTimeDimension badTd = new SemanticTimeDimension();
        badTd.setField("order_date");
        badTd.setGranularity("CENTURY");
        validTrend.setTimeDimension(badTd);

        var bad = validator.validate(validTrend, IntentResult.IntentType.DIMENSION_ANALYSIS);
        assertFalse(bad.valid());
        assertTrue(bad.errors().stream().anyMatch(e -> e.contains("granularity")));
    }

    @Test
    void validatesNestedOrAndFilterGroupsAndRejectsInvalidLogicOrEmptyChildren() {
        DslMetric totalSales = new DslMetric();
        totalSales.setMetricCode("total_sales");
        totalSales.setEntityCode("order");
        when(metaDataService.getMetricByCode("total_sales")).thenReturn(totalSales);

        DslDimension region = new DslDimension();
        region.setDimensionCode("region");
        region.setIsQueryable(true);
        when(metaDataService.getDimensionByCode("region")).thenReturn(region);
        when(metaDataService.getDimensionValuesByCodes(List.of("region"))).thenReturn(List.of());

        DslAttribute amount = new DslAttribute();
        amount.setEntityCode("order");
        amount.setAttributeCode("amount");
        amount.setIsQueryable(true);
        when(metaDataService.getAttributesByEntityCode("order")).thenReturn(List.of(amount));

        SemanticFilter f1 = new SemanticFilter();
        f1.setDimension("region");
        f1.setValue("EAST");
        SemanticFilter f2 = new SemanticFilter();
        f2.setAttribute("amount");
        f2.setOperator("GTE");
        f2.setValue("1000");

        SemanticFilter orGroup = new SemanticFilter();
        orGroup.setLogic("OR");
        orGroup.setChildren(List.of(f1, f2));

        SemanticQueryDSL validDsl = new SemanticQueryDSL();
        validDsl.setMetric("total_sales");
        validDsl.setEntity("order");
        validDsl.setFilters(List.of(orGroup));

        assertTrue(validator.validate(validDsl, IntentResult.IntentType.METRIC_QUERY).valid());

        SemanticFilter badLogic = new SemanticFilter();
        badLogic.setLogic("XOR");
        badLogic.setChildren(List.of(f1));

        SemanticFilter emptyGroup = new SemanticFilter();
        emptyGroup.setLogic("OR");
        emptyGroup.setChildren(List.of());

        SemanticQueryDSL invalidDsl = new SemanticQueryDSL();
        invalidDsl.setMetric("total_sales");
        invalidDsl.setEntity("order");
        invalidDsl.setFilters(List.of(badLogic, emptyGroup));

        var invalid = validator.validate(invalidDsl, IntentResult.IntentType.METRIC_QUERY);
        assertFalse(invalid.valid());
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("逻辑组合符")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("children")));
    }

    @Test
    void validatesOffsetWindowRankAndFillMissingBuckets() {
        DslMetric totalSales = new DslMetric();
        totalSales.setMetricCode("total_sales");
        totalSales.setEntityCode("order");
        when(metaDataService.getMetricByCode("total_sales")).thenReturn(totalSales);

        DslDimension region = new DslDimension();
        region.setDimensionCode("region");
        region.setIsQueryable(true);
        DslDimension product = new DslDimension();
        product.setDimensionCode("product");
        product.setIsQueryable(true);
        when(metaDataService.getAllDimensions()).thenReturn(List.of(region, product));

        DslAttribute orderDate = new DslAttribute();
        orderDate.setEntityCode("order");
        orderDate.setAttributeCode("order_date");
        orderDate.setIsQueryable(true);
        when(metaDataService.getAttributesByEntityCode("order")).thenReturn(List.of(orderDate));

        SemanticTimeDimension td = new SemanticTimeDimension();
        td.setField("order_date");
        td.setGranularity("DAY");

        SemanticOrderBy rankOrder = new SemanticOrderBy();
        rankOrder.setField("total_sales");
        rankOrder.setDirection("DESC");

        SemanticWindowRank wr = new SemanticWindowRank();
        wr.setPartitionBy(List.of("region"));
        wr.setOrderBy(List.of(rankOrder));
        wr.setTopN(3);
        wr.setRankFunction("DENSE_RANK");
        wr.setRankAlias("sales_rank");

        SemanticQueryDSL validDsl = new SemanticQueryDSL();
        validDsl.setMetric("total_sales");
        validDsl.setEntity("order");
        validDsl.setDimensions(List.of("region", "product"));
        validDsl.setTimeDimension(td);
        validDsl.setFillMissingBuckets(true);
        validDsl.setWindowRank(wr);
        validDsl.setLimit(50);
        validDsl.setOffset(10);

        assertTrue(validator.validate(validDsl, IntentResult.IntentType.DIMENSION_ANALYSIS).valid());

        SemanticWindowRank badWr = new SemanticWindowRank();
        badWr.setPartitionBy(List.of("unselected_dim"));
        badWr.setOrderBy(List.of());
        badWr.setTopN(0);
        badWr.setRankFunction("NTILE");
        badWr.setRankAlias("1bad");

        SemanticQueryDSL badDsl = new SemanticQueryDSL();
        badDsl.setMetric("total_sales");
        badDsl.setEntity("order");
        badDsl.setDimensions(List.of("region"));
        badDsl.setFillMissingBuckets(true); // missing timeDimension
        badDsl.setWindowRank(badWr);
        badDsl.setOffset(-5);

        var invalid = validator.validate(badDsl, IntentResult.IntentType.DIMENSION_ANALYSIS);
        assertFalse(invalid.valid());
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("fillMissingBuckets")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("rankFunction")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("rankAlias")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("topN")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("windowRank.orderBy")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("windowRank.partitionBy")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("offset")));
    }

    @Test
    void allowsValidCrossFactEntityDrillAcrossAndRejectsMismatchWithoutSharedDimensions() {
        DslMetric orderRevenue = new DslMetric();
        orderRevenue.setMetricCode("order_revenue");
        orderRevenue.setEntityCode("sales_order");
        DslMetric shipmentCost = new DslMetric();
        shipmentCost.setMetricCode("shipment_cost");
        shipmentCost.setEntityCode("shipment");
        when(metaDataService.getMetricByCode("order_revenue")).thenReturn(orderRevenue);
        when(metaDataService.getMetricByCode("shipment_cost")).thenReturn(shipmentCost);

        DslDimension region = new DslDimension();
        region.setDimensionCode("region");
        region.setIsQueryable(true);
        when(metaDataService.getAllDimensions()).thenReturn(List.of(region));

        // Valid drill-across with shared dimension
        SemanticQueryDSL drillAcross = new SemanticQueryDSL();
        drillAcross.setMetrics(List.of("order_revenue", "shipment_cost"));
        drillAcross.setDimensions(List.of("region"));
        assertTrue(validator.validate(drillAcross, IntentResult.IntentType.DIMENSION_ANALYSIS).valid());

        // Invalid: cross-entity metrics WITHOUT any shared dimension or timeDimension
        SemanticQueryDSL noSharedDim = new SemanticQueryDSL();
        noSharedDim.setMetrics(List.of("order_revenue", "shipment_cost"));
        var noDimResult = validator.validate(noSharedDim, IntentResult.IntentType.METRIC_QUERY);
        assertFalse(noDimResult.valid());
        assertTrue(noDimResult.errors().stream().anyMatch(e -> e.contains("实体与指标不匹配")));

        // Invalid: single metric with mismatched explicit entity still rejected
        SemanticQueryDSL singleMismatch = new SemanticQueryDSL();
        singleMismatch.setMetric("order_revenue");
        singleMismatch.setEntity("shipment");
        var mismatchResult = validator.validate(singleMismatch, IntentResult.IntentType.METRIC_QUERY);
        assertFalse(mismatchResult.valid());
        assertTrue(mismatchResult.errors().stream().anyMatch(e -> e.contains("实体与指标不匹配")));
    }

    @Test
    void rejectsDrillAcrossCombinedWithComparison() {
        DslMetric orderRevenue = new DslMetric();
        orderRevenue.setMetricCode("order_revenue");
        orderRevenue.setEntityCode("sales_order");
        DslMetric shipmentCost = new DslMetric();
        shipmentCost.setMetricCode("shipment_cost");
        shipmentCost.setEntityCode("shipment");
        when(metaDataService.getMetricByCode("order_revenue")).thenReturn(orderRevenue);
        when(metaDataService.getMetricByCode("shipment_cost")).thenReturn(shipmentCost);

        DslDimension region = new DslDimension();
        region.setDimensionCode("region");
        region.setIsQueryable(true);
        when(metaDataService.getAllDimensions()).thenReturn(List.of(region));

        for (String type : List.of("MOM", "YOY", "SHARE")) {
            SemanticComparison cmp = new SemanticComparison();
            cmp.setType(type);
            cmp.setTargetMetric("order_revenue");

            SemanticQueryDSL dsl = new SemanticQueryDSL();
            dsl.setMetrics(List.of("order_revenue", "shipment_cost"));
            dsl.setDimensions(List.of("region"));
            dsl.setComparison(cmp);

            var result = validator.validate(dsl, IntentResult.IntentType.DIMENSION_ANALYSIS);
            assertFalse(result.valid());
            assertTrue(result.errors().stream().anyMatch(e ->
                            e.contains("comparison=" + type) && e.contains("单事实表")),
                    "Unexpected errors for " + type + ": " + result.errors());
        }
    }
}
