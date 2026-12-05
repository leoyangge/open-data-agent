package io.opendataagent.semantic.enricher;

import io.opendataagent.exception.DataAgentException;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticFilter;
import io.opendataagent.model.dto.dsl.SemanticHaving;
import io.opendataagent.model.dto.dsl.SemanticOrderBy;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticTimeDimension;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslRelation;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SemanticDslEnricherTest {

    @Mock
    private IDslMetaDataService metaDataService;

    private SemanticDslEnricher enricher;

    @BeforeEach
    void setUp() {
        enricher = new SemanticDslEnricher(metaDataService);
    }

    @Test
    void throwsWhenJoinPathMissing() {
        DslEntity score = entity("score", "t_score");
        DslEntity orphan = entity("orphan", "t_orphan");
        DslMetric avgScore = metric("avg_score", "score", "AVG", "t_score.score");
        DslDimension orphanDim = dimension("orphan_dim", "orphan", "col_x");

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(score, orphan));
        candidate.setMetrics(List.of(avgScore));
        candidate.setDimensions(List.of(orphanDim));
        candidate.setRelations(List.of());

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("avg_score");
        dsl.setEntity("score");
        dsl.setDimensions(List.of("orphan_dim"));

        DataAgentException ex = assertThrows(
                DataAgentException.class, () -> enricher.enrich(dsl, candidate));
        assertTrue(ex.getMessage().contains("JOIN路径"));
    }

    @Test
    void blocksFanOutJoinForSumButAllowsForMax() {
        DslEntity student = entity("student", "t_student");
        DslEntity score = entity("score", "t_score");
        DslRelation oneToMany = relation(
                "rel_stu_score", "student", "score",
                "ONE_TO_MANY", "LEFT JOIN", "t_student.id = t_score.student_id", 10);

        DslMetric sumStudent = metric("student_total", "student", "SUM", "t_student.credits");
        DslMetric maxStudent = metric("student_max", "student", "MAX", "t_student.credits");
        DslDimension subject = dimension("subject", "score", "subject");

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(student, score));
        candidate.setMetrics(List.of(sumStudent, maxStudent));
        candidate.setDimensions(List.of(subject));
        candidate.setRelations(List.of(oneToMany));

        SemanticQueryDSL sumDsl = new SemanticQueryDSL();
        sumDsl.setMetric("student_total");
        sumDsl.setEntity("student");
        sumDsl.setDimensions(List.of("subject"));

        DataAgentException ex = assertThrows(
                DataAgentException.class, () -> enricher.enrich(sumDsl, candidate));
        assertTrue(ex.getMessage().contains("扇出"));

        SemanticQueryDSL maxDsl = new SemanticQueryDSL();
        maxDsl.setMetric("student_max");
        maxDsl.setEntity("student");
        maxDsl.setDimensions(List.of("subject"));

        EnrichedQueryDSL enriched = enricher.enrich(maxDsl, candidate);
        assertEquals(1, enriched.getJoins().size());
        assertEquals("t_score", enriched.getJoins().get(0).getPhysicalTable());
    }

    @Test
    void prefersHigherPriorityRelationWhenMultiplePathsExist() {
        DslEntity score = entity("score", "t_score");
        DslEntity student = entity("student", "t_student");
        DslEntity classEntity = entity("clazz", "t_class");

        DslRelation lowPrio = relation(
                "rel_low", "score", "clazz",
                "MANY_TO_ONE", "LEFT JOIN", "t_score.old_class_id = t_class.id", 1);
        DslRelation highPrio = relation(
                "rel_high", "score", "clazz",
                "MANY_TO_ONE", "LEFT JOIN", "t_score.class_id = t_class.id", 100);

        DslMetric avgScore = metric("avg_score", "score", "AVG", "t_score.score");
        DslDimension className = dimension("class_name", "clazz", "class_name");

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(score, student, classEntity));
        candidate.setMetrics(List.of(avgScore));
        candidate.setDimensions(List.of(className));
        candidate.setRelations(List.of(lowPrio, highPrio));

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("avg_score");
        dsl.setEntity("score");
        dsl.setDimensions(List.of("class_name"));

        EnrichedQueryDSL enriched = enricher.enrich(dsl, candidate);
        assertEquals(1, enriched.getJoins().size());
        assertEquals("t_score.class_id = t_class.id",
                enriched.getJoins().get(0).getOnCondition());
    }

    @Test
    void attachesSystemFiltersForAllJoinedEntitiesAndCoercesFilterTypes() {
        DslEntity score = entity("score", "t_score");
        DslEntity student = entity("student", "t_student");
        DslRelation rel = relation(
                "rel_score_stu", "score", "student",
                "MANY_TO_ONE", "LEFT JOIN", "t_score.student_id = t_student.id", 10);

        DslMetric avgScore = metric("avg_score", "score", "AVG", "ROUND(AVG(t_score.score), 2)");
        DslDimension grade = dimension("grade", "student", "grade_num");
        grade.setAttributeCode("grade_attr");

        DslAttribute gradeAttr = new DslAttribute();
        gradeAttr.setEntityCode("student");
        gradeAttr.setAttributeCode("grade_attr");
        gradeAttr.setPhysicalColumn("grade_num");
        gradeAttr.setDataType("int4");

        DslDimensionValue gradeVal = new DslDimensionValue();
        gradeVal.setDimensionCode("grade");
        gradeVal.setValueCode("grade_4");
        gradeVal.setValueName("四年级");
        gradeVal.setPhysicalValue("4");

        DslFilter scoreSys = new DslFilter();
        scoreSys.setEntityCode("score");
        scoreSys.setIsSystem(true);
        scoreSys.setExpression("t_score.is_deleted = false");

        DslFilter studentSys = new DslFilter();
        studentSys.setEntityCode("student");
        studentSys.setIsSystem(true);
        studentSys.setExpression("t_student.is_deleted = false");

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(score, student));
        candidate.setMetrics(List.of(avgScore));
        candidate.setDimensions(List.of(grade));
        candidate.setAttributes(List.of(gradeAttr));
        candidate.setDimensionValues(List.of(gradeVal));
        candidate.setRelations(List.of(rel));
        candidate.setSystemFilters(List.of(scoreSys, studentSys));

        SemanticFilter f = new SemanticFilter();
        f.setDimension("grade");
        f.setValue("grade_4");

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("avg_score");
        dsl.setEntity("score");
        dsl.setDimensions(List.of("grade"));
        dsl.setFilters(List.of(f));

        EnrichedQueryDSL enriched = enricher.enrich(dsl, candidate);
        assertEquals("ROUND(AVG(t_score.score), 2)",
                enriched.getSelectColumns().get(0).getExpression());
        assertEquals(3, enriched.getWhereConditions().size());
        assertEquals(4, enriched.getWhereConditions().get(0).getParameters().get(0));
        assertTrue(enriched.getWhereConditions().stream()
                .anyMatch(w -> w.isSystemFilter()
                        && "t_score.is_deleted = false".equals(w.getExpression())));
        assertTrue(enriched.getWhereConditions().stream()
                .anyMatch(w -> w.isSystemFilter()
                        && "t_student.is_deleted = false".equals(w.getExpression())));
    }

    @Test
    void addsMetricCrossTableJoinAndSupportsRateMetricWithoutWrapping() {
        DslEntity score = entity("score", "t_score");
        DslEntity student = entity("student", "t_student");
        DslRelation rel = relation(
                "rel_score_stu", "score", "student",
                "MANY_TO_ONE", "LEFT JOIN", "t_score.student_id = t_student.id", 10);

        DslMetric rate = metric(
                "avg_per_stu", "score", "RATE",
                "SUM(t_score.score) * 1.0 / NULLIF(COUNT(DISTINCT t_student.id), 0)");
        rate.setDependentEntities("student");

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(score, student));
        candidate.setMetrics(List.of(rate));
        candidate.setRelations(List.of(rel));

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("avg_per_stu");
        dsl.setEntity("score");

        EnrichedQueryDSL enriched = enricher.enrich(dsl, candidate);
        assertEquals("SUM(t_score.score) * 1.0 / NULLIF(COUNT(DISTINCT t_student.id), 0)",
                enriched.getSelectColumns().get(0).getExpression());
        assertEquals(1, enriched.getJoins().size());
        assertEquals("t_student", enriched.getJoins().get(0).getPhysicalTable());
    }

    @Test
    void supportsMultiMetricsHavingOrderByAndDynamicLimitClamping() {
        DslEntity score = entity("score", "t_score");
        DslMetric avgScore = metric("avg_score", "score", "AVG", "t_score.score");
        DslMetric maxScore = metric("max_score", "score", "MAX", "t_score.score");
        DslDimension classDim = dimension("class_name", "score", "class_name");

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(score));
        candidate.setMetrics(List.of(avgScore, maxScore));
        candidate.setDimensions(List.of(classDim));

        SemanticHaving having = new SemanticHaving();
        having.setMetric("avg_score");
        having.setOperator("GTE");
        having.setValue("85.5");

        SemanticOrderBy orderBy = new SemanticOrderBy();
        orderBy.setField("avg_score");
        orderBy.setDirection("DESC");

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetrics(List.of("avg_score", "max_score"));
        dsl.setEntity("score");
        dsl.setDimensions(List.of("class_name"));
        dsl.setHaving(List.of(having));
        dsl.setOrderBy(List.of(orderBy));
        dsl.setLimit(5000);

        EnrichedQueryDSL enriched = enricher.enrich(dsl, candidate);
        assertFalse(enriched.isDetailQuery());
        assertEquals(3, enriched.getSelectColumns().size());
        assertEquals(1, enriched.getGroupBy().size());
        assertEquals(1, enriched.getHavingConditions().size());
        assertEquals("AVG(t_score.score) >= ?",
                enriched.getHavingConditions().get(0).getExpression());
        assertEquals(new BigDecimal("85.5"),
                enriched.getHavingConditions().get(0).getParameters().get(0));
        assertEquals("avg_score", enriched.getOrderBy().get(0).getExpression());
        assertEquals("DESC", enriched.getOrderBy().get(0).getDirection());
        assertEquals(500, enriched.getLimit());
    }

    @Test
    void supportsAllFilterOperatorsAndDetailQueryWithoutGroupBy() {
        DslEntity score = entity("score", "t_score");
        DslAttribute stuName = attribute("score", "student_name", "student_name", "varchar", true);
        DslAttribute scoreVal = attribute("score", "score_value", "score_value", "int4", true);
        DslAttribute remark = attribute("score", "remark", "remark", "varchar", true);

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(score));
        candidate.setAttributes(List.of(stuName, scoreVal, remark));

        SemanticFilter between = new SemanticFilter();
        between.setAttribute("score_value");
        between.setOperator("BETWEEN");
        between.setValues(List.of("80", "95"));

        SemanticFilter like = new SemanticFilter();
        like.setAttribute("student_name");
        like.setOperator("LIKE");
        like.setValue("张");

        SemanticFilter notIn = new SemanticFilter();
        notIn.setAttribute("student_name");
        notIn.setOperator("NOT_IN");
        notIn.setValues(List.of("李四", "王五"));

        SemanticFilter isNull = new SemanticFilter();
        isNull.setAttribute("remark");
        isNull.setOperator("IS_NULL");

        SemanticQueryDSL detailDsl = new SemanticQueryDSL();
        detailDsl.setEntity("score");
        detailDsl.setFilters(List.of(between, like, notIn, isNull));
        detailDsl.setLimit(20);

        EnrichedQueryDSL enriched = enricher.enrich(detailDsl, candidate);
        assertTrue(enriched.isDetailQuery());
        assertTrue(enriched.getGroupBy().isEmpty());
        assertEquals(3, enriched.getSelectColumns().size());
        assertEquals(20, enriched.getLimit());
        assertEquals("t_score.score_value BETWEEN ? AND ?",
                enriched.getWhereConditions().get(0).getExpression());
        assertEquals(List.of(80, 95),
                enriched.getWhereConditions().get(0).getParameters());
        assertEquals("t_score.student_name LIKE ?",
                enriched.getWhereConditions().get(1).getExpression());
        assertEquals(List.of("%张%"),
                enriched.getWhereConditions().get(1).getParameters());
        assertEquals("t_score.student_name NOT IN (?, ?)",
                enriched.getWhereConditions().get(2).getExpression());
        assertEquals("t_score.remark IS NULL",
                enriched.getWhereConditions().get(3).getExpression());
    }

    @Test
    void enforcesEntityQualificationOnDuplicateAttributesAndSupportsTimeBucketTrend() {
        DslEntity wo = entity("work_order", "work_orders");
        DslEntity line = entity("production_line", "production_lines");
        DslRelation rel = relation(
                "rel_wo_line", "work_order", "production_line",
                "MANY_TO_ONE", "LEFT JOIN", "work_orders.line_id = production_lines.id", 10);

        DslAttribute woStatus = attribute("work_order", "status", "status", "varchar", true);
        DslAttribute lineStatus = attribute("production_line", "status", "status", "varchar", true);
        DslAttribute orderDate = attribute("work_order", "order_date", "order_date", "date", true);
        DslMetric totalOutput = metric("total_output", "work_order", "SUM", "work_orders.actual_qty");

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(wo, line));
        candidate.setAttributes(List.of(woStatus, lineStatus, orderDate));
        candidate.setMetrics(List.of(totalOutput));
        candidate.setRelations(List.of(rel));

        SemanticFilter ambiguousFilter = new SemanticFilter();
        ambiguousFilter.setAttribute("status");
        ambiguousFilter.setValue("ACTIVE");

        SemanticQueryDSL ambiguousDsl = new SemanticQueryDSL();
        ambiguousDsl.setMetric("total_output");
        ambiguousDsl.setEntity("work_order");
        ambiguousDsl.setFilters(List.of(ambiguousFilter));

        DataAgentException ambiguousEx = assertThrows(
                DataAgentException.class, () -> enricher.enrich(ambiguousDsl, candidate));
        assertTrue(ambiguousEx.getMessage().contains("跨表歧义"));

        SemanticFilter qualifiedFilter = new SemanticFilter();
        qualifiedFilter.setAttribute("production_line.status");
        qualifiedFilter.setValue("ACTIVE");

        SemanticTimeDimension td = new SemanticTimeDimension();
        td.setField("work_order.order_date");
        td.setGranularity("MONTH");

        SemanticOrderBy orderBy = new SemanticOrderBy();
        orderBy.setField("time_bucket");
        orderBy.setDirection("ASC");

        SemanticQueryDSL trendDsl = new SemanticQueryDSL();
        trendDsl.setMetric("total_output");
        trendDsl.setEntity("work_order");
        trendDsl.setTimeDimension(td);
        trendDsl.setFilters(List.of(qualifiedFilter));
        trendDsl.setOrderBy(List.of(orderBy));

        EnrichedQueryDSL enriched = enricher.enrich(trendDsl, candidate);
        assertEquals("work_orders.order_date", enriched.getTimeBucket().getPhysicalColumn());
        assertEquals("MONTH", enriched.getTimeBucket().getGranularity());
        assertEquals("time_bucket", enriched.getTimeBucket().getAlias());
        assertEquals(1, enriched.getJoins().size());
        assertEquals("production_lines", enriched.getJoins().get(0).getPhysicalTable());
        assertEquals("production_lines.status = ?", enriched.getWhereConditions().get(0).getExpression());
        assertEquals("time_bucket", enriched.getOrderBy().get(0).getExpression());
        assertEquals("ASC", enriched.getOrderBy().get(0).getDirection());
    }

    @Test
    void ensuresHavingMetricJoinsAndRejectsUngroupedAggregateOrderBy() {
        DslEntity wo = entity("work_order", "work_orders");
        DslEntity line = entity("production_line", "production_lines");
        DslRelation rel = relation(
                "rel_wo_line", "work_order", "production_line",
                "MANY_TO_ONE", "LEFT JOIN", "work_orders.line_id = production_lines.id", 10);

        DslMetric totalOutput = metric("total_output", "work_order", "SUM", "work_orders.actual_qty");
        DslMetric lineAwareMetric = metric("line_ratio", "work_order", "RATIO",
                "SUM(work_orders.actual_qty) * 1.0 / NULLIF(COUNT(DISTINCT production_lines.id), 0)");
        DslDimension lineName = dimension("line_name", "production_line", "line_name");

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(wo, line));
        candidate.setMetrics(List.of(totalOutput, lineAwareMetric));
        candidate.setDimensions(List.of(lineName));
        candidate.setRelations(List.of(rel));

        SemanticHaving having = new SemanticHaving();
        having.setMetric("line_ratio");
        having.setOperator("GT");
        having.setValue("100");

        SemanticQueryDSL havingDsl = new SemanticQueryDSL();
        havingDsl.setMetric("total_output");
        havingDsl.setEntity("work_order");
        havingDsl.setHaving(List.of(having));

        EnrichedQueryDSL enriched = enricher.enrich(havingDsl, candidate);
        assertEquals(1, enriched.getJoins().size());
        assertEquals("production_lines", enriched.getJoins().get(0).getPhysicalTable());

        SemanticOrderBy ungrouped = new SemanticOrderBy();
        ungrouped.setField("line_name");
        ungrouped.setDirection("ASC");
        havingDsl.setOrderBy(List.of(ungrouped));

        DataAgentException ex = assertThrows(
                DataAgentException.class, () -> enricher.enrich(havingDsl, candidate));
        assertTrue(ex.getMessage().contains("GROUP BY"));
    }

    @Test
    void supportsMetricFilterExpressionDefaultTimeColumnNamedFilterRlsAndBlocksCrossDatasourceJoin() {
        DslEntity wo = entity("work_order", "work_orders");
        wo.setDatasourceCode("mes_pg");
        wo.setDefaultTimeColumn("order_date");
        DslEntity erpOrder = entity("erp_order", "erp_orders");
        erpOrder.setDatasourceCode("erp_pg");

        DslRelation crossDsRel = relation(
                "rel_wo_erp", "work_order", "erp_order",
                "MANY_TO_ONE", "LEFT JOIN", "work_orders.order_no = erp_orders.order_no", 10);

        DslMetric totalOutput = metric("total_output", "work_order", "SUM", "SUM(work_orders.actual_qty)");
        DslMetric completedOutput = metric("completed_output", "work_order", "SUM", "SUM(work_orders.actual_qty)");
        completedOutput.setFilterExpression("work_orders.status = 'COMPLETED'");

        DslFilter abnormalRule = new DslFilter();
        abnormalRule.setFilterCode("abnormal_work_order");
        abnormalRule.setEntityCode("work_order");
        abnormalRule.setFilterScope(DslFilter.SCOPE_NAMED);
        abnormalRule.setExpression("work_orders.status = 'DELAYED' OR work_orders.downtime_minutes >= 60");

        DslFilter rlsFilter = new DslFilter();
        rlsFilter.setFilterCode("rls_tenant");
        rlsFilter.setEntityCode("work_order");
        rlsFilter.setFilterScope(DslFilter.SCOPE_ROW_PERMISSION);
        rlsFilter.setExpression("work_orders.tenant_id = :user.tenantId");

        DslDimension erpDim = dimension("erp_customer", "erp_order", "customer_name");

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(List.of(wo, erpOrder));
        candidate.setMetrics(List.of(totalOutput, completedOutput));
        candidate.setDimensions(List.of(erpDim));
        candidate.setRelations(List.of(crossDsRel));
        candidate.setNamedFilters(List.of(abnormalRule));
        candidate.setRowPermissionFilters(List.of(rlsFilter));

        SemanticTimeDimension defaultTd = new SemanticTimeDimension();
        defaultTd.setGranularity("MONTH"); // field omitted -> falls back to default_time_column

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetrics(List.of("total_output", "completed_output"));
        dsl.setEntity("work_order");
        dsl.setTimeDimension(defaultTd);
        dsl.setPresetFilters(List.of("abnormal_work_order"));

        // 1. Fail-closed when RLS user context is missing
        DataAgentException missingRls = assertThrows(
                DataAgentException.class, () -> enricher.enrich(dsl, candidate, Map.of()));
        assertTrue(missingRls.getMessage().contains("user.tenantId"));

        // 2. Succeeds when RLS context provided; rewrites metric filter as PG native FILTER (WHERE ...)
        EnrichedQueryDSL enriched = enricher.enrich(dsl, candidate, Map.of("tenantId", "T-001"));
        assertEquals("mes_pg", enriched.getDatasourceCode());
        assertEquals("work_orders.order_date", enriched.getTimeBucket().getPhysicalColumn());
        assertEquals("SUM(work_orders.actual_qty)", enriched.getSelectColumns().get(0).getExpression());
        assertEquals("SUM(work_orders.actual_qty) FILTER (WHERE work_orders.status = 'COMPLETED')",
                enriched.getSelectColumns().get(1).getExpression());
        assertTrue(enriched.getWhereConditions().stream()
                .anyMatch(w -> w.getExpression().contains("downtime_minutes >= 60")));
        assertTrue(enriched.getWhereConditions().stream()
                .anyMatch(w -> "(work_orders.tenant_id = ?)".equals(w.getExpression())
                        && List.of("T-001").equals(w.getParameters())));

        // 3. Cross-datasource JOIN blocked upfront
        SemanticQueryDSL crossDsDsl = new SemanticQueryDSL();
        crossDsDsl.setMetric("total_output");
        crossDsDsl.setEntity("work_order");
        crossDsDsl.setDimensions(List.of("erp_customer"));
        DataAgentException crossDsEx = assertThrows(
                DataAgentException.class, () -> enricher.enrich(crossDsDsl, candidate, Map.of("tenantId", "T-001")));
        assertTrue(crossDsEx.getMessage().contains("不同数据源"));
    }

    @Test
    void injectsPostgresNativeFilterClauseForCountStarDistinctAndCompoundRatios() {
        assertEquals(
                "COUNT(*) FILTER (WHERE work_orders.status = 'DELAYED')",
                SemanticDslEnricher.injectPgFilterClause("COUNT(*)", "work_orders.status = 'DELAYED'"));
        assertEquals(
                "COUNT(DISTINCT work_orders.line_id) FILTER (WHERE work_orders.status = 'COMPLETED')",
                SemanticDslEnricher.injectPgFilterClause(
                        "COUNT(DISTINCT work_orders.line_id)", "work_orders.status = 'COMPLETED'"));
        assertEquals(
                "ROUND(SUM(work_orders.good_qty) FILTER (WHERE work_orders.shift = 'DAY') * 100.0"
                        + " / NULLIF(SUM(work_orders.actual_qty) FILTER (WHERE work_orders.shift = 'DAY'), 0), 2)",
                SemanticDslEnricher.injectPgFilterClause(
                        "ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)",
                        "work_orders.shift = 'DAY'"));
    }

    private static DslAttribute attribute(
            String entityCode, String code, String col, String dataType, boolean queryable) {
        DslAttribute a = new DslAttribute();
        a.setEntityCode(entityCode);
        a.setAttributeCode(code);
        a.setPhysicalColumn(col);
        a.setDataType(dataType);
        a.setIsQueryable(queryable);
        return a;
    }

    private static DslEntity entity(String code, String table) {
        DslEntity e = new DslEntity();
        e.setEntityCode(code);
        e.setPhysicalTable(table);
        e.setPrimaryKey("id");
        return e;
    }

    private static DslMetric metric(String code, String entityCode, String agg, String expr) {
        DslMetric m = new DslMetric();
        m.setMetricCode(code);
        m.setEntityCode(entityCode);
        m.setAggregationType(agg);
        m.setExpression(expr);
        return m;
    }

    private static DslDimension dimension(String code, String entityCode, String col) {
        DslDimension d = new DslDimension();
        d.setDimensionCode(code);
        d.setEntityCode(entityCode);
        d.setPhysicalColumn(col);
        return d;
    }

    private static DslRelation relation(String code, String src, String tgt,
                                        String relType, String joinType,
                                        String on, int priority) {
        DslRelation r = new DslRelation();
        r.setRelationCode(code);
        r.setSourceEntity(src);
        r.setTargetEntity(tgt);
        r.setRelationType(relType);
        r.setJoinType(joinType);
        r.setJoinCondition(on);
        r.setPriority(priority);
        r.setIsDeleted(false);
        return r;
    }
}
