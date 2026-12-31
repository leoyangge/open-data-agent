package io.opendataagent.semantic.translator;

import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.semantic.security.SqlSafetyValidator;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgreSqlTranslatorTest {

    private final PostgreSqlTranslator translator = new PostgreSqlTranslator();
    private final SqlSafetyValidator safetyValidator = new SqlSafetyValidator();

    @Test
    void translatesFullQueryWithWhereAndHavingParameterAlignment() {
        EnrichedQueryDSL dsl = new EnrichedQueryDSL();
        dsl.setMainPhysicalTable("t_score");

        EnrichedQueryDSL.SelectColumn metricCol = new EnrichedQueryDSL.SelectColumn();
        metricCol.setExpression("AVG(t_score.score)");
        metricCol.setAlias("avg_score");

        EnrichedQueryDSL.SelectColumn dimCol = new EnrichedQueryDSL.SelectColumn();
        dimCol.setExpression("t_student.grade");
        dimCol.setAlias("grade");
        dsl.setSelectColumns(List.of(metricCol, dimCol));

        EnrichedQueryDSL.EnrichedJoin join = new EnrichedQueryDSL.EnrichedJoin();
        join.setJoinType("LEFT JOIN");
        join.setPhysicalTable("t_student");
        join.setOnCondition("t_score.student_id = t_student.id");
        dsl.setJoins(List.of(join));

        EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
        where.setExpression("t_score.subject = ?");
        where.setParameters(List.of("数学"));
        dsl.setWhereConditions(List.of(where));

        dsl.setGroupBy(List.of("t_student.grade"));

        EnrichedQueryDSL.WhereColumn having = new EnrichedQueryDSL.WhereColumn();
        having.setExpression("AVG(t_score.score) > ?");
        having.setParameters(List.of(new BigDecimal("85")));
        dsl.setHavingConditions(List.of(having));

        EnrichedQueryDSL.OrderByColumn orderBy = new EnrichedQueryDSL.OrderByColumn();
        orderBy.setExpression("avg_score");
        orderBy.setDirection("DESC");
        dsl.setOrderBy(List.of(orderBy));
        dsl.setLimit(5);

        DslTranslator.TranslatedSql result = translator.translate(dsl);
        assertEquals(
                "SELECT AVG(t_score.score) AS \"avg_score\", t_student.grade AS \"grade\" "
                        + "FROM \"t_score\" LEFT JOIN \"t_student\" ON t_score.student_id = t_student.id "
                        + "WHERE t_score.subject = ? "
                        + "GROUP BY \"t_student\".\"grade\" "
                        + "HAVING AVG(t_score.score) > ? "
                        + "ORDER BY \"avg_score\" DESC LIMIT 5",
                result.sql());
        assertEquals(List.of("数学", new BigDecimal("85")), result.parameters());
    }

    @Test
    void rejectsInvalidIdentifierAndInvalidOrderDirection() {
        EnrichedQueryDSL badId = new EnrichedQueryDSL();
        badId.setMainPhysicalTable("t_score;DROP");
        EnrichedQueryDSL.SelectColumn col = new EnrichedQueryDSL.SelectColumn();
        col.setExpression("t_score.id");
        badId.setSelectColumns(List.of(col));

        assertThrows(IllegalArgumentException.class, () -> translator.translate(badId));

        EnrichedQueryDSL badDir = new EnrichedQueryDSL();
        badDir.setMainPhysicalTable("t_score");
        badDir.setSelectColumns(List.of(col));
        EnrichedQueryDSL.OrderByColumn ob = new EnrichedQueryDSL.OrderByColumn();
        ob.setExpression("t_score.id");
        ob.setDirection("DESC; DROP TABLE t_score");
        badDir.setOrderBy(List.of(ob));

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class, () -> translator.translate(badDir));
        assertTrue(ex.getMessage().contains("direction"));
    }

    @Test
    void translatesTimeBucketTrendQueryWithDateTrunc() {
        EnrichedQueryDSL dsl = new EnrichedQueryDSL();
        dsl.setMainPhysicalTable("work_orders");

        EnrichedQueryDSL.TimeBucket tb = new EnrichedQueryDSL.TimeBucket();
        tb.setPhysicalColumn("work_orders.order_date");
        tb.setGranularity("MONTH");
        tb.setAlias("time_bucket");
        dsl.setTimeBucket(tb);

        EnrichedQueryDSL.SelectColumn metricCol = new EnrichedQueryDSL.SelectColumn();
        metricCol.setExpression("SUM(work_orders.actual_qty)");
        metricCol.setAlias("total_output");
        dsl.setSelectColumns(List.of(metricCol));

        EnrichedQueryDSL.OrderByColumn orderBy = new EnrichedQueryDSL.OrderByColumn();
        orderBy.setExpression("time_bucket");
        orderBy.setDirection("ASC");
        dsl.setOrderBy(List.of(orderBy));
        dsl.setLimit(12);

        DslTranslator.TranslatedSql result = translator.translate(dsl);
        assertEquals(
                "SELECT CAST(DATE_TRUNC('month', \"work_orders\".\"order_date\") AS DATE) AS \"time_bucket\", "
                        + "SUM(work_orders.actual_qty) AS \"total_output\" "
                        + "FROM \"work_orders\" "
                        + "GROUP BY CAST(DATE_TRUNC('month', \"work_orders\".\"order_date\") AS DATE) "
                        + "ORDER BY \"time_bucket\" ASC LIMIT 12",
                result.sql());
    }

    @Test
    void translatesJoinWithOptionalTableAlias() {
        EnrichedQueryDSL dsl = new EnrichedQueryDSL();
        dsl.setMainPhysicalTable("work_orders");

        EnrichedQueryDSL.SelectColumn col = new EnrichedQueryDSL.SelectColumn();
        col.setExpression("approver.user_name");
        col.setAlias("approver_name");
        dsl.setSelectColumns(List.of(col));

        EnrichedQueryDSL.EnrichedJoin join = new EnrichedQueryDSL.EnrichedJoin();
        join.setJoinType("LEFT JOIN");
        join.setPhysicalTable("users");
        join.setTableAlias("approver");
        join.setOnCondition("work_orders.approver_id = approver.id");
        dsl.setJoins(List.of(join));

        DslTranslator.TranslatedSql pg = translator.translate(dsl);
        assertTrue(pg.sql().contains("LEFT JOIN \"users\" AS \"approver\" ON work_orders.approver_id = approver.id"));
    }

    @Test
    void translatesBucketedYoyWithCalendarIntervalSelfJoinAndPreExpandedBounds() {
        EnrichedQueryDSL dsl = new EnrichedQueryDSL();
        dsl.setMainPhysicalTable("work_orders");

        EnrichedQueryDSL.TimeBucket tb = new EnrichedQueryDSL.TimeBucket();
        tb.setPhysicalColumn("work_orders.order_date");
        tb.setGranularity("MONTH");
        tb.setAlias("time_bucket");
        dsl.setTimeBucket(tb);

        EnrichedQueryDSL.SelectColumn metricCol = new EnrichedQueryDSL.SelectColumn();
        metricCol.setExpression("SUM(work_orders.actual_qty)");
        metricCol.setAlias("total_output");
        dsl.setSelectColumns(List.of(metricCol));

        EnrichedQueryDSL.WhereColumn timeWhere = new EnrichedQueryDSL.WhereColumn();
        timeWhere.setExpression("work_orders.order_date >= ? AND work_orders.order_date < ?");
        timeWhere.setParameters(List.of(
                java.sql.Date.valueOf("2026-01-01"),
                java.sql.Date.valueOf("2027-01-01")));
        dsl.setWhereConditions(List.of(timeWhere));

        EnrichedQueryDSL.EnrichedComparison cmp = new EnrichedQueryDSL.EnrichedComparison();
        cmp.setType("YOY");
        cmp.setTargetMetricAlias("total_output");
        cmp.setDimensionAliases(List.of());
        cmp.setTimeRangeWhereIndex(0);
        cmp.setExpandedTimeRangeParams(List.of(
                java.sql.Date.valueOf("2025-01-01"),
                java.sql.Date.valueOf("2027-01-01")));
        cmp.setDisplayBucketBounds(List.of(
                java.sql.Date.valueOf("2026-01-01"),
                java.sql.Date.valueOf("2027-01-01")));
        dsl.setComparison(cmp);

        EnrichedQueryDSL.OrderByColumn ob = new EnrichedQueryDSL.OrderByColumn();
        ob.setExpression("time_bucket");
        ob.setDirection("ASC");
        dsl.setOrderBy(List.of(ob));

        DslTranslator.TranslatedSql result = translator.translate(dsl);
        assertTrue(result.sql().contains("LEFT JOIN base prev ON prev.\"time_bucket\" = CAST(cur.\"time_bucket\" - INTERVAL '1 year' AS DATE)"));
        assertTrue(result.sql().contains("WHERE cur.\"time_bucket\" >= ? AND cur.\"time_bucket\" < ?"));
        assertEquals(4, result.parameters().size());
        assertEquals(java.sql.Date.valueOf("2025-01-01"), result.parameters().get(0));
        assertEquals(java.sql.Date.valueOf("2027-01-01"), result.parameters().get(1));
        assertEquals(java.sql.Date.valueOf("2026-01-01"), result.parameters().get(2));
        assertEquals(java.sql.Date.valueOf("2027-01-01"), result.parameters().get(3));
    }

    @Test
    void translatesOffsetPaginationAndRejectsNegativeOffset() {
        EnrichedQueryDSL dsl = new EnrichedQueryDSL();
        dsl.setMainPhysicalTable("work_orders");

        EnrichedQueryDSL.SelectColumn col = new EnrichedQueryDSL.SelectColumn();
        col.setExpression("work_orders.order_no");
        col.setAlias("order_no");
        dsl.setSelectColumns(List.of(col));

        EnrichedQueryDSL.OrderByColumn ob = new EnrichedQueryDSL.OrderByColumn();
        ob.setExpression("order_no");
        ob.setDirection("ASC");
        dsl.setOrderBy(List.of(ob));
        dsl.setLimit(10);
        dsl.setOffset(20);

        DslTranslator.TranslatedSql res = translator.translate(dsl);
        assertEquals("SELECT work_orders.order_no AS \"order_no\" FROM \"work_orders\" ORDER BY \"order_no\" ASC LIMIT 10 OFFSET 20",
                res.sql());
        assertDoesNotThrow(() -> safetyValidator.validate(res.sql(), dsl));

        dsl.setOffset(-1);
        assertThrows(IllegalArgumentException.class, () -> translator.translate(dsl));
    }

    @Test
    void translatesWindowRankPerGroupTopNAndValidatesFunction() {
        EnrichedQueryDSL dsl = new EnrichedQueryDSL();
        dsl.setMainPhysicalTable("work_orders");

        EnrichedQueryDSL.SelectColumn ws = new EnrichedQueryDSL.SelectColumn();
        ws.setExpression("workshops.workshop_name");
        ws.setAlias("workshop_name");
        EnrichedQueryDSL.SelectColumn line = new EnrichedQueryDSL.SelectColumn();
        line.setExpression("production_lines.line_name");
        line.setAlias("line_name");
        EnrichedQueryDSL.SelectColumn qty = new EnrichedQueryDSL.SelectColumn();
        qty.setExpression("SUM(work_orders.actual_qty)");
        qty.setAlias("total_output");
        qty.setMetric(true);
        dsl.setSelectColumns(List.of(ws, line, qty));
        dsl.setGroupBy(List.of("workshops.workshop_name", "production_lines.line_name"));

        EnrichedQueryDSL.EnrichedJoin j1 = new EnrichedQueryDSL.EnrichedJoin();
        j1.setJoinType("LEFT JOIN");
        j1.setPhysicalTable("production_lines");
        j1.setOnCondition("work_orders.line_id = production_lines.id");
        EnrichedQueryDSL.EnrichedJoin j2 = new EnrichedQueryDSL.EnrichedJoin();
        j2.setJoinType("LEFT JOIN");
        j2.setPhysicalTable("workshops");
        j2.setOnCondition("production_lines.workshop_id = workshops.id");
        dsl.setJoins(List.of(j1, j2));

        EnrichedQueryDSL.EnrichedWindowRank wr = new EnrichedQueryDSL.EnrichedWindowRank();
        wr.setPartitionByAliases(List.of("workshop_name"));
        EnrichedQueryDSL.OrderByColumn rankOb = new EnrichedQueryDSL.OrderByColumn();
        rankOb.setExpression("total_output");
        rankOb.setDirection("DESC");
        wr.setOrderBy(List.of(rankOb));
        wr.setTopN(3);
        wr.setRankFunction("DENSE_RANK");
        wr.setRankAlias("rn");
        dsl.setWindowRank(wr);

        EnrichedQueryDSL.OrderByColumn outerOb = new EnrichedQueryDSL.OrderByColumn();
        outerOb.setExpression("workshop_name");
        outerOb.setDirection("ASC");
        dsl.setOrderBy(List.of(outerOb));
        dsl.setLimit(50);
        dsl.setOffset(5);

        DslTranslator.TranslatedSql res = translator.translate(dsl);
        assertTrue(res.sql().startsWith("WITH ranked_base AS (SELECT "));
        assertTrue(res.sql().contains("DENSE_RANK() OVER (PARTITION BY ranked_base.\"workshop_name\" ORDER BY ranked_base.\"total_output\" DESC) AS \"rn\""));
        assertTrue(res.sql().contains("SELECT ranked.* FROM ranked WHERE ranked.\"rn\" <= 3"));
        assertTrue(res.sql().endsWith("ORDER BY ranked.\"workshop_name\" ASC LIMIT 50 OFFSET 5"));
        assertDoesNotThrow(() -> safetyValidator.validate(res.sql(), dsl));

        wr.setRankFunction("NTILE");
        assertThrows(IllegalArgumentException.class, () -> translator.translate(dsl));
    }

    @Test
    void translatesFillMissingBucketsWithGenerateSeriesAndZeroCoalesce() {
        EnrichedQueryDSL dsl = new EnrichedQueryDSL();
        dsl.setMainPhysicalTable("work_orders");

        EnrichedQueryDSL.TimeBucket tb = new EnrichedQueryDSL.TimeBucket();
        tb.setPhysicalColumn("work_orders.order_date");
        tb.setGranularity("DAY");
        tb.setAlias("time_bucket");
        tb.setRangeStart(Date.valueOf("2026-03-01"));
        tb.setRangeEnd(Date.valueOf("2026-03-08"));
        dsl.setTimeBucket(tb);
        dsl.setFillMissingBuckets(true);

        EnrichedQueryDSL.SelectColumn dim = new EnrichedQueryDSL.SelectColumn();
        dim.setExpression("work_orders.shift");
        dim.setAlias("shift");
        dim.setMetric(false);

        EnrichedQueryDSL.SelectColumn metric = new EnrichedQueryDSL.SelectColumn();
        metric.setExpression("SUM(work_orders.actual_qty)");
        metric.setAlias("total_output");
        metric.setMetric(true);
        dsl.setSelectColumns(List.of(dim, metric));
        dsl.setGroupBy(List.of("work_orders.shift"));

        EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
        where.setExpression("work_orders.order_date >= ? AND work_orders.order_date < ?");
        where.setParameters(List.of(Date.valueOf("2026-03-01"), Date.valueOf("2026-03-08")));
        dsl.setWhereConditions(List.of(where));

        EnrichedQueryDSL.OrderByColumn ob = new EnrichedQueryDSL.OrderByColumn();
        ob.setExpression("time_bucket");
        ob.setDirection("ASC");
        dsl.setOrderBy(List.of(ob));

        DslTranslator.TranslatedSql res = translator.translate(dsl);
        assertTrue(res.sql().contains("WITH raw_buckets AS ("));
        assertTrue(res.sql().contains("calendar_spine AS (SELECT CAST(gs AS DATE) AS \"time_bucket\" FROM GENERATE_SERIES("));
        assertTrue(res.sql().contains("dim_keys AS (SELECT DISTINCT \"shift\" FROM raw_buckets)"));
        assertTrue(res.sql().contains("COALESCE(raw_buckets.\"total_output\", 0) AS \"total_output\""));
        assertTrue(res.sql().contains("CROSS JOIN dim_keys LEFT JOIN raw_buckets ON raw_buckets.\"time_bucket\" = calendar_spine.\"time_bucket\" AND raw_buckets.\"shift\" IS NOT DISTINCT FROM dim_keys.\"shift\""));
        assertEquals(4, res.parameters().size());
        assertEquals(Date.valueOf("2026-03-01"), res.parameters().get(0));
        assertEquals(Date.valueOf("2026-03-08"), res.parameters().get(1));
        assertEquals(Date.valueOf("2026-03-01"), res.parameters().get(2));
        assertEquals(Date.valueOf("2026-03-08"), res.parameters().get(3));
        assertDoesNotThrow(() -> safetyValidator.validate(res.sql(), dsl));
    }

    @Test
    void translatesDrillAcrossMultiFactBranchesPreservingExactParameterOrder() {
        EnrichedQueryDSL branch0 = new EnrichedQueryDSL();
        branch0.setMainPhysicalTable("work_orders");
        EnrichedQueryDSL.TimeBucket tb0 = new EnrichedQueryDSL.TimeBucket();
        tb0.setPhysicalColumn("work_orders.order_date");
        tb0.setGranularity("MONTH");
        tb0.setAlias("time_bucket");
        branch0.setTimeBucket(tb0);
        EnrichedQueryDSL.SelectColumn b0Dim = new EnrichedQueryDSL.SelectColumn();
        b0Dim.setExpression("work_orders.workshop_code");
        b0Dim.setAlias("workshop_code");
        EnrichedQueryDSL.SelectColumn b0Metric = new EnrichedQueryDSL.SelectColumn();
        b0Metric.setExpression("SUM(work_orders.actual_qty)");
        b0Metric.setAlias("total_output");
        b0Metric.setMetric(true);
        branch0.setSelectColumns(List.of(b0Dim, b0Metric));
        branch0.setGroupBy(List.of("work_orders.workshop_code"));
        EnrichedQueryDSL.WhereColumn b0Where = new EnrichedQueryDSL.WhereColumn();
        b0Where.setExpression("work_orders.status = ?");
        b0Where.setParameters(List.of("COMPLETED"));
        branch0.setWhereConditions(List.of(b0Where));

        EnrichedQueryDSL branch1 = new EnrichedQueryDSL();
        branch1.setMainPhysicalTable("equipment_downtime");
        EnrichedQueryDSL.TimeBucket tb1 = new EnrichedQueryDSL.TimeBucket();
        tb1.setPhysicalColumn("equipment_downtime.event_date");
        tb1.setGranularity("MONTH");
        tb1.setAlias("time_bucket");
        branch1.setTimeBucket(tb1);
        EnrichedQueryDSL.SelectColumn b1Dim = new EnrichedQueryDSL.SelectColumn();
        b1Dim.setExpression("equipment_downtime.workshop_code");
        b1Dim.setAlias("workshop_code");
        EnrichedQueryDSL.SelectColumn b1Metric = new EnrichedQueryDSL.SelectColumn();
        b1Metric.setExpression("SUM(equipment_downtime.downtime_min)");
        b1Metric.setAlias("total_downtime");
        b1Metric.setMetric(true);
        branch1.setSelectColumns(List.of(b1Dim, b1Metric));
        branch1.setGroupBy(List.of("equipment_downtime.workshop_code"));
        EnrichedQueryDSL.WhereColumn b1Where = new EnrichedQueryDSL.WhereColumn();
        b1Where.setExpression("equipment_downtime.severity = ?");
        b1Where.setParameters(List.of("HIGH"));
        branch1.setWhereConditions(List.of(b1Where));

        EnrichedQueryDSL root = new EnrichedQueryDSL();
        root.setTimeBucket(tb0);
        root.setSelectColumns(List.of(b0Dim, b0Metric, b1Metric));
        root.setDrillAcrossBranches(List.of(branch0, branch1));
        root.setDrillAcrossSharedDimensionAliases(List.of("workshop_code"));
        EnrichedQueryDSL.OrderByColumn ob = new EnrichedQueryDSL.OrderByColumn();
        ob.setExpression("time_bucket");
        ob.setDirection("ASC");
        root.setOrderBy(List.of(ob));
        root.setLimit(24);
        root.setOffset(0);

        DslTranslator.TranslatedSql res = translator.translate(root);
        assertTrue(res.sql().startsWith("WITH branch_0 AS ("));
        assertTrue(res.sql().contains(", branch_1 AS ("));
        assertTrue(res.sql().contains("COALESCE(branch_0.\"time_bucket\", branch_1.\"time_bucket\") AS \"time_bucket\""));
        assertTrue(res.sql().contains("COALESCE(branch_0.\"workshop_code\", branch_1.\"workshop_code\") AS \"workshop_code\""));
        assertTrue(res.sql().contains("branch_0.\"total_output\" AS \"total_output\""));
        assertTrue(res.sql().contains("branch_1.\"total_downtime\" AS \"total_downtime\""));
        assertTrue(res.sql().contains("FROM branch_0 FULL OUTER JOIN branch_1 ON branch_0.\"time_bucket\" IS NOT DISTINCT FROM branch_1.\"time_bucket\" AND branch_0.\"workshop_code\" IS NOT DISTINCT FROM branch_1.\"workshop_code\""));
        assertTrue(res.sql().endsWith("ORDER BY \"time_bucket\" ASC LIMIT 24"));
        assertEquals(List.of("COMPLETED", "HIGH"), res.parameters());
        assertDoesNotThrow(() -> safetyValidator.validate(res.sql(), root));
    }

    @Test
    void translatesDrillAcrossCombinedWithWindowRankAndOffset() {
        EnrichedQueryDSL b0 = new EnrichedQueryDSL();
        b0.setMainPhysicalTable("work_orders");
        EnrichedQueryDSL.SelectColumn b0Dim = new EnrichedQueryDSL.SelectColumn();
        b0Dim.setExpression("work_orders.shift");
        b0Dim.setAlias("shift");
        EnrichedQueryDSL.SelectColumn b0Metric = new EnrichedQueryDSL.SelectColumn();
        b0Metric.setExpression("SUM(work_orders.actual_qty)");
        b0Metric.setAlias("total_output");
        b0Metric.setMetric(true);
        b0.setSelectColumns(List.of(b0Dim, b0Metric));
        b0.setGroupBy(List.of("work_orders.shift"));
        EnrichedQueryDSL.WhereColumn w0 = new EnrichedQueryDSL.WhereColumn();
        w0.setExpression("work_orders.status = ?");
        w0.setParameters(List.of("COMPLETED"));
        b0.setWhereConditions(List.of(w0));

        EnrichedQueryDSL b1 = new EnrichedQueryDSL();
        b1.setMainPhysicalTable("downtime_logs");
        EnrichedQueryDSL.SelectColumn b1Dim = new EnrichedQueryDSL.SelectColumn();
        b1Dim.setExpression("downtime_logs.shift");
        b1Dim.setAlias("shift");
        EnrichedQueryDSL.SelectColumn b1Metric = new EnrichedQueryDSL.SelectColumn();
        b1Metric.setExpression("SUM(downtime_logs.minutes)");
        b1Metric.setAlias("total_downtime");
        b1Metric.setMetric(true);
        b1.setSelectColumns(List.of(b1Dim, b1Metric));
        b1.setGroupBy(List.of("downtime_logs.shift"));
        EnrichedQueryDSL.WhereColumn w1 = new EnrichedQueryDSL.WhereColumn();
        w1.setExpression("downtime_logs.reason = ?");
        w1.setParameters(List.of("FAILURE"));
        b1.setWhereConditions(List.of(w1));

        EnrichedQueryDSL root = new EnrichedQueryDSL();
        root.setSelectColumns(List.of(b0Dim, b0Metric, b1Metric));
        root.setDrillAcrossBranches(List.of(b0, b1));
        root.setDrillAcrossSharedDimensionAliases(List.of("shift"));
        root.setLimit(10);
        root.setOffset(2);

        EnrichedQueryDSL.EnrichedWindowRank wr = new EnrichedQueryDSL.EnrichedWindowRank();
        EnrichedQueryDSL.OrderByColumn rankOb = new EnrichedQueryDSL.OrderByColumn();
        rankOb.setExpression("total_output");
        rankOb.setDirection("DESC");
        wr.setOrderBy(List.of(rankOb));
        wr.setTopN(5);
        wr.setRankFunction("ROW_NUMBER");
        wr.setRankAlias("rn");
        root.setWindowRank(wr);

        DslTranslator.TranslatedSql res = translator.translate(root);
        assertEquals(List.of("COMPLETED", "FAILURE"), res.parameters());
        assertTrue(res.sql().contains("branch_0 AS ("));
        assertTrue(res.sql().contains("branch_1 AS ("));
        assertTrue(res.sql().contains("FULL OUTER JOIN branch_1 ON branch_0.\"shift\" IS NOT DISTINCT FROM branch_1.\"shift\""));
        assertTrue(res.sql().contains("ROW_NUMBER() OVER (ORDER BY ranked_base.\"total_output\" DESC) AS \"rn\""));
        assertTrue(res.sql().contains("WHERE ranked.\"rn\" <= 5"));
        assertTrue(res.sql().endsWith("LIMIT 10 OFFSET 2"));
        assertDoesNotThrow(() -> safetyValidator.validate(res.sql(), root));
    }

    @Test
    void preservesNativePostgresFilterClauseAndDualCteFullOuterJoin() {
        EnrichedQueryDSL dsl = new EnrichedQueryDSL();
        dsl.setMainPhysicalTable("work_orders");

        EnrichedQueryDSL.SelectColumn dim = new EnrichedQueryDSL.SelectColumn();
        dim.setExpression("work_orders.shift");
        dim.setAlias("shift");
        EnrichedQueryDSL.SelectColumn metric = new EnrichedQueryDSL.SelectColumn();
        metric.setExpression("COUNT(*) FILTER (WHERE work_orders.status = 'DELAYED')");
        metric.setAlias("delayed_count");
        metric.setMetric(true);
        dsl.setSelectColumns(List.of(dim, metric));
        dsl.setGroupBy(List.of("work_orders.shift"));

        EnrichedQueryDSL.WhereColumn timeWhere = new EnrichedQueryDSL.WhereColumn();
        timeWhere.setExpression("work_orders.order_date >= ? AND work_orders.order_date < ?");
        timeWhere.setParameters(List.of(Date.valueOf("2026-03-01"), Date.valueOf("2026-04-01")));
        dsl.setWhereConditions(List.of(timeWhere));

        EnrichedQueryDSL.EnrichedComparison cmp = new EnrichedQueryDSL.EnrichedComparison();
        cmp.setType("YOY");
        cmp.setTargetMetricAlias("delayed_count");
        cmp.setDimensionAliases(List.of("shift"));
        cmp.setTimeRangeWhereIndex(0);
        cmp.setPreviousPeriodParams(List.of(Date.valueOf("2025-03-01"), Date.valueOf("2025-04-01")));
        dsl.setComparison(cmp);

        DslTranslator.TranslatedSql res = translator.translate(dsl);
        assertTrue(res.sql().contains("COUNT(*) FILTER (WHERE work_orders.status = 'DELAYED') AS \"delayed_count\""));
        assertTrue(res.sql().contains("FROM current_period cur FULL OUTER JOIN previous_period prev ON cur.\"shift\" IS NOT DISTINCT FROM prev.\"shift\""));
        assertEquals(4, res.parameters().size());
        assertDoesNotThrow(() -> safetyValidator.validate(res.sql(), dsl));
    }

    @Test
    void translatesBucketedMomAndYoyWithFillMissingBucketsAndDimensions() {
        // 1. MoM + fillMissingBuckets=true + non-time dimension "shift"
        EnrichedQueryDSL momDsl = new EnrichedQueryDSL();
        momDsl.setMainPhysicalTable("work_orders");
        momDsl.setFillMissingBuckets(true);

        EnrichedQueryDSL.TimeBucket momTb = new EnrichedQueryDSL.TimeBucket();
        momTb.setPhysicalColumn("work_orders.order_date");
        momTb.setGranularity("MONTH");
        momTb.setAlias("time_bucket");
        momTb.setRangeStart(Date.valueOf("2026-01-01"));
        momTb.setRangeEnd(Date.valueOf("2026-04-01"));
        momDsl.setTimeBucket(momTb);

        EnrichedQueryDSL.SelectColumn dim = new EnrichedQueryDSL.SelectColumn();
        dim.setExpression("work_orders.shift");
        dim.setAlias("shift");
        dim.setMetric(false);

        EnrichedQueryDSL.SelectColumn metric = new EnrichedQueryDSL.SelectColumn();
        metric.setExpression("SUM(work_orders.actual_qty)");
        metric.setAlias("total_output");
        metric.setMetric(true);
        momDsl.setSelectColumns(List.of(dim, metric));
        momDsl.setGroupBy(List.of("work_orders.shift"));

        EnrichedQueryDSL.WhereColumn timeWhere = new EnrichedQueryDSL.WhereColumn();
        timeWhere.setExpression("work_orders.order_date >= ? AND work_orders.order_date < ?");
        timeWhere.setParameters(List.of(Date.valueOf("2026-01-01"), Date.valueOf("2026-04-01")));
        momDsl.setWhereConditions(List.of(timeWhere));

        EnrichedQueryDSL.EnrichedComparison momCmp = new EnrichedQueryDSL.EnrichedComparison();
        momCmp.setType("MOM");
        momCmp.setTargetMetricAlias("total_output");
        momCmp.setDimensionAliases(List.of("shift"));
        momCmp.setTimeRangeWhereIndex(0);
        momCmp.setExpandedTimeRangeParams(List.of(Date.valueOf("2025-12-01"), Date.valueOf("2026-04-01")));
        momCmp.setDisplayBucketBounds(List.of(Date.valueOf("2026-01-01"), Date.valueOf("2026-04-01")));
        momDsl.setComparison(momCmp);

        EnrichedQueryDSL.OrderByColumn ob = new EnrichedQueryDSL.OrderByColumn();
        ob.setExpression("time_bucket");
        ob.setDirection("ASC");
        momDsl.setOrderBy(List.of(ob));

        DslTranslator.TranslatedSql momRes = translator.translate(momDsl);
        assertTrue(momRes.sql().contains("WITH raw_buckets AS ("), momRes.sql());
        assertTrue(momRes.sql().contains("calendar_spine AS (SELECT CAST(gs AS DATE) AS \"time_bucket\" FROM GENERATE_SERIES("), momRes.sql());
        assertTrue(momRes.sql().contains("dim_keys AS (SELECT DISTINCT \"shift\" FROM raw_buckets)"), momRes.sql());
        assertTrue(momRes.sql().contains("base AS (SELECT calendar_spine.\"time_bucket\" AS \"time_bucket\""), momRes.sql());
        assertTrue(momRes.sql().contains("COALESCE(raw_buckets.\"total_output\", 0) AS \"total_output\""), momRes.sql());
        assertTrue(momRes.sql().contains(
                "FROM base cur LEFT JOIN raw_buckets prev ON prev.\"time_bucket\" = CAST(cur.\"time_bucket\" - INTERVAL '1 month' AS DATE)"
                        + " AND cur.\"shift\" IS NOT DISTINCT FROM prev.\"shift\""), momRes.sql());
        assertTrue(momRes.sql().contains("NULLIF(prev.\"total_output\", 0)"), momRes.sql());
        assertTrue(momRes.sql().contains("\"total_output_mom_pct\""), momRes.sql());
        assertEquals(List.of(
                Date.valueOf("2025-12-01"), Date.valueOf("2026-04-01"),
                Date.valueOf("2026-01-01"), Date.valueOf("2026-04-01")), momRes.parameters());
        assertDoesNotThrow(() -> safetyValidator.validate(momRes.sql(), momDsl));

        // 2. YoY + fillMissingBuckets=true without non-time dim, using displayBucketBounds fallback + windowRank
        EnrichedQueryDSL yoyDsl = new EnrichedQueryDSL();
        yoyDsl.setMainPhysicalTable("work_orders");
        yoyDsl.setFillMissingBuckets(true);

        EnrichedQueryDSL.TimeBucket yoyTb = new EnrichedQueryDSL.TimeBucket();
        yoyTb.setPhysicalColumn("work_orders.order_date");
        yoyTb.setGranularity("MONTH");
        yoyTb.setAlias("time_bucket");
        yoyDsl.setTimeBucket(yoyTb);
        yoyDsl.setSelectColumns(List.of(metric));
        yoyDsl.setWhereConditions(List.of(timeWhere));

        EnrichedQueryDSL.EnrichedComparison yoyCmp = new EnrichedQueryDSL.EnrichedComparison();
        yoyCmp.setType("YOY");
        yoyCmp.setTargetMetricAlias("total_output");
        yoyCmp.setDimensionAliases(List.of());
        yoyCmp.setTimeRangeWhereIndex(0);
        yoyCmp.setExpandedTimeRangeParams(List.of(Date.valueOf("2025-01-01"), Date.valueOf("2027-01-01")));
        yoyCmp.setDisplayBucketBounds(List.of(Date.valueOf("2026-01-01"), Date.valueOf("2027-01-01")));
        yoyDsl.setComparison(yoyCmp);

        EnrichedQueryDSL.EnrichedWindowRank wr = new EnrichedQueryDSL.EnrichedWindowRank();
        EnrichedQueryDSL.OrderByColumn rankOb = new EnrichedQueryDSL.OrderByColumn();
        rankOb.setExpression("total_output");
        rankOb.setDirection("DESC");
        wr.setOrderBy(List.of(rankOb));
        wr.setTopN(3);
        wr.setRankFunction("ROW_NUMBER");
        wr.setRankAlias("rn");
        yoyDsl.setWindowRank(wr);

        DslTranslator.TranslatedSql yoyRes = translator.translate(yoyDsl);
        assertTrue(yoyRes.sql().contains("GENERATE_SERIES("), yoyRes.sql());
        assertTrue(yoyRes.sql().contains("INTERVAL '1 year'"), yoyRes.sql());
        assertTrue(yoyRes.sql().contains("\"total_output_yoy_pct\""), yoyRes.sql());
        assertTrue(yoyRes.sql().contains("FROM base cur LEFT JOIN raw_buckets prev ON"), yoyRes.sql());
        assertTrue(yoyRes.sql().contains("ranked_base AS ("), yoyRes.sql());
        assertTrue(yoyRes.sql().contains("ranked AS ("), yoyRes.sql());
        assertTrue(yoyRes.sql().contains("WHERE ranked.\"rn\" <= 3"), yoyRes.sql());
        assertEquals(List.of(
                Date.valueOf("2025-01-01"), Date.valueOf("2027-01-01"),
                Date.valueOf("2026-01-01"), Date.valueOf("2027-01-01")), yoyRes.parameters());
        assertDoesNotThrow(() -> safetyValidator.validate(yoyRes.sql(), yoyDsl));
    }

    @Test
    void degradesCleanlyWhenFillMissingBucketsSetOnScalarMomWithoutTimeBucket() {
        EnrichedQueryDSL dsl = new EnrichedQueryDSL();
        dsl.setMainPhysicalTable("work_orders");
        dsl.setFillMissingBuckets(true);

        EnrichedQueryDSL.SelectColumn metric = new EnrichedQueryDSL.SelectColumn();
        metric.setExpression("SUM(work_orders.actual_qty)");
        metric.setAlias("total_output");
        metric.setMetric(true);
        dsl.setSelectColumns(List.of(metric));

        EnrichedQueryDSL.WhereColumn timeWhere = new EnrichedQueryDSL.WhereColumn();
        timeWhere.setExpression("work_orders.order_date >= ? AND work_orders.order_date < ?");
        timeWhere.setParameters(List.of(Date.valueOf("2026-03-01"), Date.valueOf("2026-04-01")));
        dsl.setWhereConditions(List.of(timeWhere));

        EnrichedQueryDSL.EnrichedComparison cmp = new EnrichedQueryDSL.EnrichedComparison();
        cmp.setType("MOM");
        cmp.setTargetMetricAlias("total_output");
        cmp.setDimensionAliases(List.of());
        cmp.setTimeRangeWhereIndex(0);
        cmp.setPreviousPeriodParams(List.of(Date.valueOf("2026-02-01"), Date.valueOf("2026-03-01")));
        dsl.setComparison(cmp);

        DslTranslator.TranslatedSql res = translator.translate(dsl);
        assertTrue(res.sql().contains("current_period cur FULL OUTER JOIN previous_period prev"), res.sql());
        assertTrue(!res.sql().contains("GENERATE_SERIES"), res.sql());
        assertEquals(List.of(
                Date.valueOf("2026-03-01"), Date.valueOf("2026-04-01"),
                Date.valueOf("2026-02-01"), Date.valueOf("2026-03-01")), res.parameters());
        assertDoesNotThrow(() -> safetyValidator.validate(res.sql(), dsl));
    }

    @Test
    void translatesDrillAcrossWithFillMissingBucketsAndSharedDimensions() {
        EnrichedQueryDSL branch0 = new EnrichedQueryDSL();
        branch0.setMainPhysicalTable("work_orders");
        EnrichedQueryDSL.TimeBucket tb0 = new EnrichedQueryDSL.TimeBucket();
        tb0.setPhysicalColumn("work_orders.order_date");
        tb0.setGranularity("MONTH");
        tb0.setAlias("time_bucket");
        tb0.setRangeStart(Date.valueOf("2026-01-01"));
        tb0.setRangeEnd(Date.valueOf("2026-04-01"));
        branch0.setTimeBucket(tb0);
        EnrichedQueryDSL.SelectColumn b0Dim = new EnrichedQueryDSL.SelectColumn();
        b0Dim.setExpression("work_orders.workshop_code");
        b0Dim.setAlias("workshop_code");
        EnrichedQueryDSL.SelectColumn b0Metric = new EnrichedQueryDSL.SelectColumn();
        b0Metric.setExpression("SUM(work_orders.actual_qty)");
        b0Metric.setAlias("total_output");
        b0Metric.setMetric(true);
        branch0.setSelectColumns(List.of(b0Dim, b0Metric));
        branch0.setGroupBy(List.of("work_orders.workshop_code"));
        EnrichedQueryDSL.WhereColumn b0TimeWhere = new EnrichedQueryDSL.WhereColumn();
        b0TimeWhere.setExpression("work_orders.order_date >= ? AND work_orders.order_date < ?");
        b0TimeWhere.setParameters(List.of(Date.valueOf("2026-01-01"), Date.valueOf("2026-04-01")));
        EnrichedQueryDSL.WhereColumn b0Status = new EnrichedQueryDSL.WhereColumn();
        b0Status.setExpression("work_orders.status = ?");
        b0Status.setParameters(List.of("COMPLETED"));
        branch0.setWhereConditions(List.of(b0TimeWhere, b0Status));

        EnrichedQueryDSL branch1 = new EnrichedQueryDSL();
        branch1.setMainPhysicalTable("equipment_downtime");
        EnrichedQueryDSL.TimeBucket tb1 = new EnrichedQueryDSL.TimeBucket();
        tb1.setPhysicalColumn("equipment_downtime.event_date");
        tb1.setGranularity("MONTH");
        tb1.setAlias("time_bucket");
        tb1.setRangeStart(Date.valueOf("2026-01-01"));
        tb1.setRangeEnd(Date.valueOf("2026-04-01"));
        branch1.setTimeBucket(tb1);
        EnrichedQueryDSL.SelectColumn b1Dim = new EnrichedQueryDSL.SelectColumn();
        b1Dim.setExpression("equipment_downtime.workshop_code");
        b1Dim.setAlias("workshop_code");
        EnrichedQueryDSL.SelectColumn b1Metric = new EnrichedQueryDSL.SelectColumn();
        b1Metric.setExpression("SUM(equipment_downtime.downtime_min)");
        b1Metric.setAlias("total_downtime");
        b1Metric.setMetric(true);
        branch1.setSelectColumns(List.of(b1Dim, b1Metric));
        branch1.setGroupBy(List.of("equipment_downtime.workshop_code"));
        EnrichedQueryDSL.WhereColumn b1TimeWhere = new EnrichedQueryDSL.WhereColumn();
        b1TimeWhere.setExpression("equipment_downtime.event_date >= ? AND equipment_downtime.event_date < ?");
        b1TimeWhere.setParameters(List.of(Date.valueOf("2026-01-01"), Date.valueOf("2026-04-01")));
        EnrichedQueryDSL.WhereColumn b1Sev = new EnrichedQueryDSL.WhereColumn();
        b1Sev.setExpression("equipment_downtime.severity = ?");
        b1Sev.setParameters(List.of("HIGH"));
        branch1.setWhereConditions(List.of(b1TimeWhere, b1Sev));

        EnrichedQueryDSL root = new EnrichedQueryDSL();
        root.setTimeBucket(tb0);
        root.setFillMissingBuckets(true);
        root.setSelectColumns(List.of(b0Dim, b0Metric, b1Metric));
        root.setDrillAcrossBranches(List.of(branch0, branch1));
        root.setDrillAcrossSharedDimensionAliases(List.of("workshop_code"));
        EnrichedQueryDSL.OrderByColumn ob = new EnrichedQueryDSL.OrderByColumn();
        ob.setExpression("time_bucket");
        ob.setDirection("ASC");
        root.setOrderBy(List.of(ob));

        DslTranslator.TranslatedSql res = translator.translate(root);
        assertTrue(res.sql().contains("branch_0 AS ("), res.sql());
        assertTrue(res.sql().contains("branch_1 AS ("), res.sql());
        assertTrue(res.sql().contains("calendar_spine AS (SELECT CAST(gs AS DATE) AS \"time_bucket\" FROM GENERATE_SERIES("), res.sql());
        assertTrue(res.sql().contains("dim_keys AS (SELECT \"workshop_code\" FROM branch_0 UNION SELECT \"workshop_code\" FROM branch_1)"), res.sql());
        assertTrue(res.sql().contains("COALESCE(branch_0.\"total_output\", 0) AS \"total_output\""), res.sql());
        assertTrue(res.sql().contains("COALESCE(branch_1.\"total_downtime\", 0) AS \"total_downtime\""), res.sql());
        assertTrue(res.sql().contains("FROM calendar_spine CROSS JOIN dim_keys LEFT JOIN branch_0 ON branch_0.\"time_bucket\" = calendar_spine.\"time_bucket\" AND branch_0.\"workshop_code\" IS NOT DISTINCT FROM dim_keys.\"workshop_code\" LEFT JOIN branch_1 ON branch_1.\"time_bucket\" = calendar_spine.\"time_bucket\" AND branch_1.\"workshop_code\" IS NOT DISTINCT FROM dim_keys.\"workshop_code\""), res.sql());
        assertEquals(List.of(
                Date.valueOf("2026-01-01"), Date.valueOf("2026-04-01"), "COMPLETED",
                Date.valueOf("2026-01-01"), Date.valueOf("2026-04-01"), "HIGH",
                Date.valueOf("2026-01-01"), Date.valueOf("2026-04-01")), res.parameters());
        assertDoesNotThrow(() -> safetyValidator.validate(res.sql(), root));
    }

    @Test
    void translatesDrillAcrossWithFillMissingBucketsTimeOnlyUnboundedAndRejectsComparison() {
        EnrichedQueryDSL b0 = new EnrichedQueryDSL();
        b0.setMainPhysicalTable("work_orders");
        EnrichedQueryDSL.TimeBucket tbBounded = new EnrichedQueryDSL.TimeBucket();
        tbBounded.setPhysicalColumn("work_orders.order_date");
        tbBounded.setGranularity("MONTH");
        tbBounded.setAlias("time_bucket");
        tbBounded.setRangeStart(Date.valueOf("2026-01-01"));
        tbBounded.setRangeEnd(Date.valueOf("2026-04-01"));
        b0.setTimeBucket(tbBounded);
        EnrichedQueryDSL.SelectColumn m0 = new EnrichedQueryDSL.SelectColumn();
        m0.setExpression("SUM(work_orders.actual_qty)");
        m0.setAlias("total_output");
        m0.setMetric(true);
        b0.setSelectColumns(List.of(m0));

        EnrichedQueryDSL b1 = new EnrichedQueryDSL();
        b1.setMainPhysicalTable("equipment_downtime");
        EnrichedQueryDSL.TimeBucket tb1 = new EnrichedQueryDSL.TimeBucket();
        tb1.setPhysicalColumn("equipment_downtime.event_date");
        tb1.setGranularity("MONTH");
        tb1.setAlias("time_bucket");
        b1.setTimeBucket(tb1);
        EnrichedQueryDSL.SelectColumn m1 = new EnrichedQueryDSL.SelectColumn();
        m1.setExpression("SUM(equipment_downtime.downtime_min)");
        m1.setAlias("total_downtime");
        m1.setMetric(true);
        b1.setSelectColumns(List.of(m1));

        // 1. Time-only bounded drillAcross + fillMissingBuckets=true (no dim_keys)
        EnrichedQueryDSL boundedRoot = new EnrichedQueryDSL();
        boundedRoot.setTimeBucket(tbBounded);
        boundedRoot.setFillMissingBuckets(true);
        boundedRoot.setSelectColumns(List.of(m0, m1));
        boundedRoot.setDrillAcrossBranches(List.of(b0, b1));

        DslTranslator.TranslatedSql boundedRes = translator.translate(boundedRoot);
        assertTrue(!boundedRes.sql().contains("dim_keys"), boundedRes.sql());
        assertTrue(boundedRes.sql().contains("FROM calendar_spine LEFT JOIN branch_0 ON branch_0.\"time_bucket\" = calendar_spine.\"time_bucket\" LEFT JOIN branch_1 ON branch_1.\"time_bucket\" = calendar_spine.\"time_bucket\""), boundedRes.sql());
        assertTrue(boundedRes.sql().contains("COALESCE(branch_0.\"total_output\", 0) AS \"total_output\""), boundedRes.sql());
        assertTrue(boundedRes.sql().contains("COALESCE(branch_1.\"total_downtime\", 0) AS \"total_downtime\""), boundedRes.sql());
        assertEquals(List.of(Date.valueOf("2026-01-01"), Date.valueOf("2026-04-01")), boundedRes.parameters());
        assertDoesNotThrow(() -> safetyValidator.validate(boundedRes.sql(), boundedRoot));

        // 2. Unbounded drillAcross + fillMissingBuckets=true (all_buckets UNION MIN..MAX)
        EnrichedQueryDSL.TimeBucket tbUnbounded = new EnrichedQueryDSL.TimeBucket();
        tbUnbounded.setPhysicalColumn("work_orders.order_date");
        tbUnbounded.setGranularity("MONTH");
        tbUnbounded.setAlias("time_bucket");
        b0.setTimeBucket(tbUnbounded);

        EnrichedQueryDSL unboundedRoot = new EnrichedQueryDSL();
        unboundedRoot.setTimeBucket(tbUnbounded);
        unboundedRoot.setFillMissingBuckets(true);
        unboundedRoot.setSelectColumns(List.of(m0, m1));
        unboundedRoot.setDrillAcrossBranches(List.of(b0, b1));

        DslTranslator.TranslatedSql unboundedRes = translator.translate(unboundedRoot);
        assertTrue(unboundedRes.sql().contains("all_buckets AS (SELECT \"time_bucket\" FROM branch_0 UNION SELECT \"time_bucket\" FROM branch_1)"), unboundedRes.sql());
        assertTrue(unboundedRes.sql().contains("(SELECT MIN(all_buckets.\"time_bucket\") FROM all_buckets)"), unboundedRes.sql());
        assertTrue(unboundedRes.sql().contains("(SELECT MAX(all_buckets.\"time_bucket\") FROM all_buckets)"), unboundedRes.sql());
        assertTrue(unboundedRes.parameters().isEmpty());
        assertDoesNotThrow(() -> safetyValidator.validate(unboundedRes.sql(), unboundedRoot));

        // 3. Defense-in-depth: multi-branch drillAcross rejects comparison
        EnrichedQueryDSL.EnrichedComparison cmp = new EnrichedQueryDSL.EnrichedComparison();
        cmp.setType("MOM");
        cmp.setTargetMetricAlias("total_output");
        unboundedRoot.setComparison(cmp);
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class, () -> translator.translate(unboundedRoot));
        assertTrue(ex.getMessage().contains("comparison=MOM"), ex.getMessage());
    }
}
