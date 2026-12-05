package io.opendataagent.semantic.translator;

import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgreSqlTranslatorTest {

    private final PostgreSqlTranslator translator = new PostgreSqlTranslator();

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

        DslTranslator.TranslatedSql mysql = new MySqlTranslator().translate(dsl);
        assertTrue(mysql.sql().contains("LEFT JOIN `users` AS `approver` ON work_orders.approver_id = approver.id"));
    }
}
