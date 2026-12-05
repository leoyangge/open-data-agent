package io.opendataagent.semantic.translator;

import io.opendataagent.enums.SqlDialect;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MySqlTranslatorTest {

    private final MySqlTranslator translator = new MySqlTranslator();

    @Test
    void translatesFullMySqlQueryWithBackticksAndTimeBucket() {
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

        EnrichedQueryDSL.SelectColumn dimCol = new EnrichedQueryDSL.SelectColumn();
        dimCol.setExpression("workshops.workshop_name");
        dimCol.setAlias("workshop_name");
        dsl.setSelectColumns(List.of(metricCol, dimCol));

        EnrichedQueryDSL.EnrichedJoin joinLine = new EnrichedQueryDSL.EnrichedJoin();
        joinLine.setJoinType("LEFT JOIN");
        joinLine.setPhysicalTable("production_lines");
        joinLine.setOnCondition("work_orders.line_id = production_lines.id");

        EnrichedQueryDSL.EnrichedJoin joinWorkshop = new EnrichedQueryDSL.EnrichedJoin();
        joinWorkshop.setJoinType("LEFT JOIN");
        joinWorkshop.setPhysicalTable("workshops");
        joinWorkshop.setOnCondition("production_lines.workshop_id = workshops.id");
        dsl.setJoins(List.of(joinLine, joinWorkshop));

        EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
        where.setExpression("work_orders.shift = ?");
        where.setParameters(List.of("DAY"));
        dsl.setWhereConditions(List.of(where));

        dsl.setGroupBy(List.of("workshops.workshop_name"));

        EnrichedQueryDSL.WhereColumn having = new EnrichedQueryDSL.WhereColumn();
        having.setExpression("SUM(work_orders.actual_qty) > ?");
        having.setParameters(List.of(new BigDecimal("500")));
        dsl.setHavingConditions(List.of(having));

        EnrichedQueryDSL.OrderByColumn orderBy = new EnrichedQueryDSL.OrderByColumn();
        orderBy.setExpression("time_bucket");
        orderBy.setDirection("ASC");
        dsl.setOrderBy(List.of(orderBy));
        dsl.setLimit(20);

        DslTranslator.TranslatedSql result = translator.translate(dsl);
        assertEquals(SqlDialect.MYSQL, translator.getDialect());
        assertEquals(
                "SELECT DATE_FORMAT(`work_orders`.`order_date`, '%Y-%m-01') AS `time_bucket`, "
                        + "SUM(work_orders.actual_qty) AS `total_output`, "
                        + "workshops.workshop_name AS `workshop_name` "
                        + "FROM `work_orders` "
                        + "LEFT JOIN `production_lines` ON work_orders.line_id = production_lines.id "
                        + "LEFT JOIN `workshops` ON production_lines.workshop_id = workshops.id "
                        + "WHERE work_orders.shift = ? "
                        + "GROUP BY DATE_FORMAT(`work_orders`.`order_date`, '%Y-%m-01'), `workshops`.`workshop_name` "
                        + "HAVING SUM(work_orders.actual_qty) > ? "
                        + "ORDER BY `time_bucket` ASC LIMIT 20",
                result.sql());
        assertEquals(List.of("DAY", new BigDecimal("500")), result.parameters());
    }

    @Test
    void supportsAllMySqlTimeGranularitiesAndRejectsBadIdentifiers() {
        assertEquals("DATE_FORMAT(`work_orders`.`order_date`, '%Y-%m-%d')",
                translator.formatTimeBucket("`work_orders`.`order_date`", "DAY"));
        assertTrue(translator.formatTimeBucket("`work_orders`.`order_date`", "WEEK")
                .contains("WEEKDAY"));
        assertTrue(translator.formatTimeBucket("`work_orders`.`order_date`", "QUARTER")
                .contains("QUARTER"));
        assertEquals("DATE_FORMAT(`work_orders`.`order_date`, '%Y-01-01')",
                translator.formatTimeBucket("`work_orders`.`order_date`", "YEAR"));

        EnrichedQueryDSL badId = new EnrichedQueryDSL();
        badId.setMainPhysicalTable("work_orders;DROP");
        EnrichedQueryDSL.SelectColumn col = new EnrichedQueryDSL.SelectColumn();
        col.setExpression("work_orders.id");
        badId.setSelectColumns(List.of(col));

        assertThrows(IllegalArgumentException.class, () -> translator.translate(badId));
    }
}
