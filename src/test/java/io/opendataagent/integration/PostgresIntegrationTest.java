package io.opendataagent.integration;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL 16 + pgvector integration test powered by Testcontainers.
 * Automatically skipped when Docker is unavailable ({@code disabledWithoutDocker = true}).
 * <p>
 * Verifies:
 * <ol>
 *   <li>Init scripts ({@code 01..03*.sql}) and idempotent {@code v0.5.0_upgrade.sql} apply cleanly.</li>
 *   <li>All 9 pgvector HNSW cosine indexes exist across {@code data_agent.dsl_*} and {@code memory_session_summary}.</li>
 *   <li>Dynamic 14-month demo dataset has rich coverage across today, yesterday, last 7/30 days, MoM, and YoY.</li>
 *   <li>{@code data_agent_reader} enforces strict read-only access on {@code demo_factory} and blocks {@code data_agent}.</li>
 *   <li>Real PostgreSQL {@code EXPLAIN (FORMAT JSON)} and dynamic date-range queries succeed end-to-end.</li>
 * </ol>
 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresIntegrationTest {

    private static final DockerImageName PGVECTOR_IMAGE = DockerImageName
            .parse("pgvector/pgvector:pg16")
            .asCompatibleSubstituteFor("postgres");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(PGVECTOR_IMAGE)
            .withDatabaseName("open_data_agent")
            .withUsername("postgres")
            .withPassword("postgres");

    private static final Path PROJECT_ROOT = Path.of("").toAbsolutePath();

    @BeforeAll
    static void initializeSchemasAndMigrations() throws Exception {
        List<Path> scripts = List.of(
                PROJECT_ROOT.resolve("docker/initdb/01_schema_metadata.sql"),
                PROJECT_ROOT.resolve("docker/initdb/02_schema_memory.sql"),
                PROJECT_ROOT.resolve("docker/initdb/03_demo_manufacturing.sql"),
                PROJECT_ROOT.resolve("docker/initdb/04_schema_trace.sql"),
                PROJECT_ROOT.resolve("docker/migrations/v0.4.0_upgrade.sql"),
                PROJECT_ROOT.resolve("docker/migrations/v0.5.0_upgrade.sql"),
                PROJECT_ROOT.resolve("docker/migrations/v0.6.0_upgrade.sql"),
                // Execute v0.5.0 & v0.6.0 upgrades a second time to assert strict idempotency
                PROJECT_ROOT.resolve("docker/migrations/v0.5.0_upgrade.sql"),
                PROJECT_ROOT.resolve("docker/migrations/v0.6.0_upgrade.sql")
        );

        try (Connection conn = openAdminConnection();
             Statement stmt = conn.createStatement()) {
            for (Path script : scripts) {
                assertTrue(Files.isRegularFile(script), "Missing SQL script: " + script);
                String sql = Files.readString(script, StandardCharsets.UTF_8);
                stmt.execute(sql);
            }
        }
    }

    @Test
    void hnswVectorIndexesExistOnAllSemanticAndMemoryTables() throws Exception {
        Set<String> hnswIndexes = new HashSet<>();
        String sql = """
                SELECT indexname
                FROM pg_indexes
                WHERE schemaname = 'data_agent'
                  AND indexdef ILIKE '%USING hnsw%'
                """;
        try (Connection conn = openAdminConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                hnswIndexes.add(rs.getString("indexname"));
            }
        }

        List<String> expected = List.of(
                "idx_dsl_entity_embedding_hnsw",
                "idx_dsl_attribute_embedding_hnsw",
                "idx_dsl_metric_embedding_hnsw",
                "idx_dsl_dimension_embedding_hnsw",
                "idx_dsl_dim_value_embedding_hnsw",
                "idx_dsl_filter_embedding_hnsw",
                "idx_dsl_synonym_embedding_hnsw",
                "idx_dsl_golden_case_embedding_hnsw",
                "idx_memory_summary_embedding_hnsw"
        );
        for (String idx : expected) {
            assertTrue(hnswIndexes.contains(idx),
                    "Expected pgvector HNSW index missing: " + idx + ", found: " + hnswIndexes);
        }
    }

    @Test
    void dynamicDemoDatasetCoversFourteenMonthsAndAllStatuses() throws Exception {
        try (Connection conn = openReaderConnection();
             Statement stmt = conn.createStatement()) {
            try (ResultSet rs = stmt.executeQuery("""
                    SELECT
                        COUNT(*) AS total_rows,
                        (MAX(order_date) - MIN(order_date)) AS span_days,
                        COUNT(*) FILTER (WHERE order_date = CURRENT_DATE) AS today_rows,
                        COUNT(*) FILTER (WHERE order_date = CURRENT_DATE - 1) AS yesterday_rows,
                        COUNT(*) FILTER (WHERE order_date >= CURRENT_DATE - 6) AS last_7d_rows,
                        COUNT(*) FILTER (WHERE order_date >= CURRENT_DATE - 29) AS last_30d_rows,
                        COUNT(*) FILTER (WHERE order_date >= CURRENT_DATE - INTERVAL '13 months'
                                           AND order_date <= CURRENT_DATE - INTERVAL '11 months') AS yoy_rows,
                        COUNT(*) FILTER (WHERE good_qty + defect_qty <> actual_qty) AS bad_math_rows
                    FROM demo_factory.work_orders
                    """)) {
                assertTrue(rs.next());
                int totalRows = rs.getInt("total_rows");
                int spanDays = rs.getInt("span_days");
                assertTrue(totalRows >= 120 && totalRows <= 180,
                        "Expected 120-180 dynamic work orders, actual: " + totalRows);
                assertTrue(spanDays >= 400,
                        "Expected >= 14 months (~400+ days) span, actual days: " + spanDays);
                assertTrue(rs.getInt("today_rows") >= 1, "Expected work orders for today");
                assertTrue(rs.getInt("yesterday_rows") >= 1, "Expected work orders for yesterday");
                assertTrue(rs.getInt("last_7d_rows") >= 8, "Expected rich last 7 days coverage");
                assertTrue(rs.getInt("last_30d_rows") >= 15, "Expected rich last 30 days coverage");
                assertTrue(rs.getInt("yoy_rows") >= 10, "Expected rich last-year same-period YoY coverage");
                assertEquals(0, rs.getInt("bad_math_rows"), "Every row must satisfy good_qty + defect_qty = actual_qty");
            }

            Set<String> statuses = new HashSet<>();
            try (ResultSet rs = stmt.executeQuery("SELECT DISTINCT status FROM demo_factory.work_orders")) {
                while (rs.next()) {
                    statuses.add(rs.getString(1));
                }
            }
            assertTrue(statuses.containsAll(Set.of("COMPLETED", "DELAYED", "IN_PROGRESS")),
                    "Expected COMPLETED, DELAYED, and IN_PROGRESS statuses, found: " + statuses);

            // Verify MES/QMS/EAM v0.6.0 tables (downtime_events, defect_records) and OEE calculation
            try (ResultSet rs = stmt.executeQuery("""
                    SELECT
                        (SELECT COUNT(*) FROM demo_factory.downtime_events) AS dt_rows,
                        (SELECT COUNT(*) FROM demo_factory.defect_records) AS df_rows,
                        ROUND(SUM(good_qty * ideal_cycle_seconds) * 100.0
                              / NULLIF(SUM(planned_runtime_minutes) * 60.0, 0), 2) AS factory_oee
                    FROM demo_factory.work_orders
                    """)) {
                assertTrue(rs.next());
                assertTrue(rs.getInt("dt_rows") >= 50, "Expected >= 50 downtime_events rows");
                assertTrue(rs.getInt("df_rows") >= 50, "Expected >= 50 defect_records rows");
                double oee = rs.getDouble("factory_oee");
                assertTrue(oee > 40.0 && oee < 100.0, "Expected realistic factory OEE (40-100%), got: " + oee);
            }
        }
    }

    @Test
    void readOnlyRoleEnforcesWriteRejectionAndBlocksMetadataSchema() throws Exception {
        try (Connection reader = openReaderConnection();
             Statement stmt = reader.createStatement()) {
            // Allowed: SELECT on demo_factory
            try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM demo_factory.workshops")) {
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
            }

            // Blocked: INSERT into demo_factory
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                    "INSERT INTO demo_factory.workshops (workshop_code, workshop_name, plant_area, manager) "
                            + "VALUES ('WS-99', '非法车间', 'EAST_PLANT', 'attacker')"));

            // Blocked: UPDATE on demo_factory
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                    "UPDATE demo_factory.workshops SET manager = 'hacked' WHERE id = 1"));

            // Blocked: DELETE on demo_factory
            assertThrows(SQLException.class, () -> stmt.executeUpdate(
                    "DELETE FROM demo_factory.work_orders WHERE order_no = 'WO-20260301'"));

            // Blocked: reading restricted metadata schema data_agent
            SQLException metaEx = assertThrows(SQLException.class, () ->
                    stmt.executeQuery("SELECT entity_code FROM data_agent.dsl_entity"));
            assertTrue(metaEx.getMessage().toLowerCase().contains("permission denied"),
                    "Expected permission denied on data_agent schema, actual: " + metaEx.getMessage());

            assertThrows(SQLException.class, () ->
                    stmt.executeQuery("SELECT datasource_code FROM data_agent.dsl_datasource"));
        }
    }

    @Test
    void realPostgresExplainJsonAndDynamicPeriodQueriesSucceed() throws Exception {
        String multiHopSql = """
                SELECT
                    workshops.workshop_name,
                    SUM(work_orders.actual_qty) AS total_output,
                    ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2) AS yield_rate
                FROM demo_factory.work_orders
                LEFT JOIN demo_factory.production_lines ON work_orders.line_id = production_lines.id
                LEFT JOIN demo_factory.workshops ON production_lines.workshop_id = workshops.id
                WHERE work_orders.order_date >= CURRENT_DATE - INTERVAL '30 days'
                GROUP BY workshops.workshop_name
                ORDER BY total_output DESC
                """;

        try (Connection reader = openReaderConnection();
             Statement stmt = reader.createStatement()) {
            // 1. Real PG EXPLAIN (FORMAT JSON)
            try (ResultSet rs = stmt.executeQuery("EXPLAIN (FORMAT JSON) " + multiHopSql)) {
                assertTrue(rs.next());
                String planJson = rs.getString(1);
                JSONArray arr = JSON.parseArray(planJson);
                assertNotNull(arr);
                assertFalse(arr.isEmpty());
                JSONObject plan = arr.getJSONObject(0).getJSONObject("Plan");
                assertNotNull(plan, "EXPLAIN JSON must contain root Plan object");
                assertNotNull(plan.getDouble("Total Cost"), "EXPLAIN Plan must report Total Cost");
                assertNotNull(plan.getLong("Plan Rows"), "EXPLAIN Plan must report Plan Rows");
            }

            // 2. Execute multi-hop query and verify all 3 workshops return positive output
            int workshopCount = 0;
            try (ResultSet rs = stmt.executeQuery(multiHopSql)) {
                while (rs.next()) {
                    workshopCount++;
                    assertTrue(rs.getLong("total_output") > 0);
                    assertTrue(rs.getDouble("yield_rate") > 0.0);
                }
            }
            assertEquals(3, workshopCount, "Expected all 3 workshops to have output within last 30 days");

            // 3. Execute calendar-interval YoY monthly comparison query
            String yoySql = """
                    WITH base AS (
                        SELECT
                            CAST(DATE_TRUNC('month', order_date) AS DATE) AS time_bucket,
                            SUM(actual_qty) AS total_output
                        FROM demo_factory.work_orders
                        WHERE order_date >= CAST(DATE_TRUNC('month', CURRENT_DATE) - INTERVAL '13 months' AS DATE)
                        GROUP BY CAST(DATE_TRUNC('month', order_date) AS DATE)
                    )
                    SELECT
                        cur.time_bucket,
                        cur.total_output,
                        prev.total_output AS total_output_prev
                    FROM base cur
                    LEFT JOIN base prev
                        ON prev.time_bucket = CAST(cur.time_bucket - INTERVAL '1 year' AS DATE)
                    WHERE cur.time_bucket = CAST(DATE_TRUNC('month', CURRENT_DATE) AS DATE)
                       OR cur.time_bucket = CAST(DATE_TRUNC('month', CURRENT_DATE) - INTERVAL '1 month' AS DATE)
                    ORDER BY cur.time_bucket ASC
                    """;
            try (PreparedStatement ps = reader.prepareStatement(yoySql);
                 ResultSet rs = ps.executeQuery()) {
                int matchedYoYRows = 0;
                while (rs.next()) {
                    assertTrue(rs.getLong("total_output") > 0);
                    if (rs.getObject("total_output_prev") != null && rs.getLong("total_output_prev") > 0) {
                        matchedYoYRows++;
                    }
                }
                assertTrue(matchedYoYRows >= 1,
                        "Expected at least 1 recent month to have non-null prior-year YoY comparison data");
            }
        }
    }

    @Test
    void persistentTraceExecutionLogTableAndIndexesWorkEndToEnd() throws Exception {
        try (Connection conn = openAdminConnection();
             Statement stmt = conn.createStatement()) {
            Set<String> traceIndexes = new HashSet<>();
            try (ResultSet rs = stmt.executeQuery("""
                    SELECT indexname
                    FROM pg_indexes
                    WHERE schemaname = 'data_agent'
                      AND tablename = 'trace_execution_log'
                    """)) {
                while (rs.next()) {
                    traceIndexes.add(rs.getString("indexname"));
                }
            }
            for (String expectedIdx : List.of(
                    "ix_trace_execution_log_session_id",
                    "ix_trace_execution_log_channel",
                    "ix_trace_execution_log_status",
                    "ix_trace_execution_log_start_time_ms",
                    "ix_trace_execution_log_created_at",
                    "ix_trace_execution_log_domain_code")) {
                assertTrue(traceIndexes.contains(expectedIdx),
                        "Missing trace index: " + expectedIdx + ", found: " + traceIndexes);
            }

            // Upsert an MCP trace and verify read-back + idempotent update
            String upsertSql = """
                    INSERT INTO data_agent.trace_execution_log (
                        trace_id, session_id, user_id, channel, tool_name, domain_code,
                        question, status, compiled_sql, row_count, start_time_ms, end_time_ms, duration_ms
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (trace_id) DO UPDATE SET
                        status = EXCLUDED.status,
                        row_count = EXCLUDED.row_count,
                        duration_ms = EXCLUDED.duration_ms
                    """;
            try (PreparedStatement ps = conn.prepareStatement(upsertSql)) {
                ps.setString(1, "it-trace-001");
                ps.setString(2, "mcp-query_business_data");
                ps.setString(3, "it-user");
                ps.setString(4, "MCP");
                ps.setString(5, "query_business_data");
                ps.setString(6, "manufacturing");
                ps.setString(7, "按车间对比OEE");
                ps.setString(8, "COMPLETED");
                ps.setString(9, "SELECT workshop_name, oee FROM work_orders");
                ps.setInt(10, 3);
                ps.setLong(11, 1700000000000L);
                ps.setLong(12, 1700000000250L);
                ps.setLong(13, 250L);
                assertEquals(1, ps.executeUpdate());
            }
            try (ResultSet rs = stmt.executeQuery(
                    "SELECT channel, tool_name, row_count, status FROM data_agent.trace_execution_log WHERE trace_id = 'it-trace-001'")) {
                assertTrue(rs.next());
                assertEquals("MCP", rs.getString("channel"));
                assertEquals("query_business_data", rs.getString("tool_name"));
                assertEquals(3, rs.getInt("row_count"));
                assertEquals("COMPLETED", rs.getString("status"));
            }
        }
    }

    private static Connection openAdminConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }

    private static Connection openReaderConnection() throws SQLException {
        Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(),
                "data_agent_reader",
                "data_agent_reader");
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY");
        }
        return conn;
    }
}
