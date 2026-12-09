package io.opendataagent.semantic.security;

import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlSafetyValidatorTest {

    private final SqlSafetyValidator validator = new SqlSafetyValidator();

    @Test
    void allowsLegitimatePostgresAnalyticsQueriesAndReplaceFunction() {
        // Basic aggregate + FILTER (WHERE ...) + JOIN
        assertDoesNotThrow(() -> validator.validate(
                "SELECT workshops.workshop_name AS \"workshop_name\", "
                        + "SUM(work_orders.actual_qty) FILTER (WHERE work_orders.status = 'COMPLETED') AS \"completed_output\", "
                        + "ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2) AS \"yield_rate\" "
                        + "FROM \"work_orders\" "
                        + "LEFT JOIN \"production_lines\" ON work_orders.line_id = production_lines.id "
                        + "LEFT JOIN \"workshops\" ON production_lines.workshop_id = workshops.id "
                        + "WHERE work_orders.order_date >= ? AND work_orders.order_date < ? "
                        + "GROUP BY \"workshops\".\"workshop_name\" "
                        + "ORDER BY \"completed_output\" DESC LIMIT 50"));

        // CTE + DATE_TRUNC + INTERVAL self-join + IS NOT DISTINCT FROM
        assertDoesNotThrow(() -> validator.validate(
                "WITH base AS ("
                        + "SELECT CAST(DATE_TRUNC('month', \"work_orders\".\"order_date\") AS DATE) AS \"time_bucket\", "
                        + "SUM(work_orders.actual_qty) AS \"total_output\" "
                        + "FROM \"work_orders\" GROUP BY CAST(DATE_TRUNC('month', \"work_orders\".\"order_date\") AS DATE)"
                        + ") SELECT cur.*, prev.\"total_output\" AS \"total_output_prev\" "
                        + "FROM base cur LEFT JOIN base prev "
                        + "ON prev.\"time_bucket\" = CAST(cur.\"time_bucket\" - INTERVAL '1 month' AS DATE) "
                        + "ORDER BY cur.\"time_bucket\" ASC LIMIT 12"));

        // Window function SHARE
        assertDoesNotThrow(() -> validator.validate(
                "WITH base AS (SELECT shift, SUM(actual_qty) AS total_output FROM work_orders GROUP BY shift) "
                        + "SELECT base.*, ROUND(base.total_output * 100.0 / NULLIF(SUM(base.total_output) OVER (), 0), 2) AS share_pct "
                        + "FROM base"));

        // Legitimate REPLACE() function (previously falsely blocked by keyword blacklist)
        assertDoesNotThrow(() -> validator.validate(
                "SELECT REPLACE(work_orders.order_no, '-', '') AS clean_no FROM work_orders LIMIT 10"));

        // PostgreSQL GENERATE_SERIES calendar spine CTE for fillMissingBuckets
        assertDoesNotThrow(() -> validator.validate(
                "WITH raw_buckets AS (SELECT CAST(DATE_TRUNC('day', \"work_orders\".\"order_date\") AS DATE) AS \"time_bucket\", "
                        + "SUM(work_orders.actual_qty) AS \"total_output\" FROM \"work_orders\" "
                        + "GROUP BY CAST(DATE_TRUNC('day', \"work_orders\".\"order_date\") AS DATE)), "
                        + "calendar_spine AS (SELECT CAST(gs AS DATE) AS \"time_bucket\" "
                        + "FROM GENERATE_SERIES(CAST(DATE_TRUNC('day', CAST(? AS DATE)) AS DATE), "
                        + "CAST(DATE_TRUNC('day', CAST(? AS DATE) - INTERVAL '1 day') AS DATE), INTERVAL '1 day') AS gs) "
                        + "SELECT calendar_spine.\"time_bucket\" AS \"time_bucket\", "
                        + "COALESCE(raw_buckets.\"total_output\", 0) AS \"total_output\" "
                        + "FROM calendar_spine LEFT JOIN raw_buckets ON raw_buckets.\"time_bucket\" = calendar_spine.\"time_bucket\""));
    }

    @Test
    void blocksMultilineInjectionAndDangerousPostgresFunctions() {
        // Multiline query previously bypassed regex without (?s)
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT\n  pg_sleep(5)\nFROM work_orders"));

        // Dangerous PG functions not in whitelist
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT set_config('transaction_read_only', 'off', false)"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT pg_read_file('/etc/passwd')"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT pg_catalog.pg_sleep(5)"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM pg_ls_dir('.')"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM dblink('dbname=postgres', 'SELECT 1') AS t(a int)"));
        // Schema-prefixed generate_series or nested dangerous function inside generate_series must be blocked
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM pg_catalog.generate_series(1, 10)"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM generate_series(pg_sleep(5), CURRENT_DATE, INTERVAL '1 day')"));
        // Non-PostgreSQL functions are not in whitelist
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT DATE_FORMAT(work_orders.order_date, '%Y-%m') FROM work_orders"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT IFNULL(work_orders.actual_qty, 0) FROM work_orders"));
    }

    @Test
    void blocksSelectIntoForUpdateDmlAndSystemSchemas() {
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * INTO temp_copy FROM work_orders"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM work_orders FOR UPDATE"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "DELETE FROM work_orders WHERE id = 1"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "WITH d AS (DELETE FROM work_orders RETURNING *) SELECT * FROM d"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM data_agent.memory_session_archive"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM information_schema.tables"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM pg_shadow"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT 1; DROP TABLE work_orders"));
    }

    @Test
    void enforcesPhysicalTableWhitelistWhenEnrichedDslProvided() {
        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setMainPhysicalTable("work_orders");
        EnrichedQueryDSL.EnrichedJoin join = new EnrichedQueryDSL.EnrichedJoin();
        join.setPhysicalTable("production_lines");
        enriched.setJoins(List.of(join));

        assertDoesNotThrow(() -> validator.validate(
                "SELECT work_orders.id, production_lines.line_name FROM work_orders "
                        + "LEFT JOIN production_lines ON work_orders.line_id = production_lines.id",
                enriched));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM workshops",
                enriched));
        assertTrue(ex.getMessage().contains("未授权的物理表"));
    }

    @Test
    void enforcesPhysicalTableWhitelistAcrossDrillAcrossBranches() {
        EnrichedQueryDSL b0 = new EnrichedQueryDSL();
        b0.setMainPhysicalTable("work_orders");
        EnrichedQueryDSL b1 = new EnrichedQueryDSL();
        b1.setMainPhysicalTable("equipment_logs");

        EnrichedQueryDSL root = new EnrichedQueryDSL();
        root.setDrillAcrossBranches(List.of(b0, b1));

        assertDoesNotThrow(() -> validator.validate(
                "WITH branch_0 AS (SELECT work_orders.shift AS \"shift\", SUM(work_orders.actual_qty) AS \"output\" FROM \"work_orders\" GROUP BY \"work_orders\".\"shift\"), "
                        + "branch_1 AS (SELECT equipment_logs.shift AS \"shift\", SUM(equipment_logs.downtime_min) AS \"downtime\" FROM \"equipment_logs\" GROUP BY \"equipment_logs\".\"shift\") "
                        + "SELECT COALESCE(branch_0.\"shift\", branch_1.\"shift\") AS \"shift\", branch_0.\"output\" AS \"output\", branch_1.\"downtime\" AS \"downtime\" "
                        + "FROM branch_0 FULL OUTER JOIN branch_1 ON branch_0.\"shift\" IS NOT DISTINCT FROM branch_1.\"shift\"",
                root));

        assertThrows(IllegalArgumentException.class, () -> validator.validate(
                "SELECT * FROM secret_payroll",
                root));
    }
}
