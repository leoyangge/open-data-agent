package io.opendataagent.config;

import io.opendataagent.enums.SqlDialect;
import io.opendataagent.tools.SqlExecuteTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class DataSourceIsolationTest {

    @Mock
    private JdbcTemplate businessJdbcTemplate;

    @Test
    void businessDataSourceDefaultsEnforceReadOnlyAndGuardrails() {
        BusinessDataSourceProperties props = new BusinessDataSourceProperties();
        assertTrue(props.isReadOnly());
        assertEquals(10, props.getMaximumPoolSize());
        assertEquals(10_000, props.getStatementTimeoutMs());
        assertEquals(500, props.getMaxRows());
    }

    @Test
    void sqlExecuteToolBlocksWriteAndMultiStatementQueries() {
        SqlExecuteTool tool = new SqlExecuteTool(businessJdbcTemplate);

        assertThrows(IllegalArgumentException.class,
                () -> tool.executeSql("UPDATE demo_factory.work_orders SET status = 'DELAYED'", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> tool.executeSql("SELECT 1; DROP TABLE demo_factory.work_orders", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> tool.executeSql("SELECT pg_sleep(5)", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> tool.executeSql("SELECT pg_terminate_backend(123)", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> tool.executeSql("WITH d AS (DELETE FROM work_orders RETURNING *) SELECT * FROM d", List.of()));

        verifyNoInteractions(businessJdbcTemplate);
    }

    @Test
    void enforcesPostgresqlOnlyDialectAndGeneratesReadOnlyInitSql() {
        assertEquals(SqlDialect.POSTGRESQL,
                SqlDialect.detectFromJdbcUrl("jdbc:postgresql://127.0.0.1:5432/mes_db", SqlDialect.POSTGRESQL));
        assertEquals(SqlDialect.POSTGRESQL, SqlDialect.fromValue("pg"));
        assertEquals(SqlDialect.POSTGRESQL, SqlDialect.fromValue("postgres"));
        assertEquals(SqlDialect.POSTGRESQL, SqlDialect.fromValue("postgresql"));

        assertThrows(IllegalArgumentException.class, () -> SqlDialect.fromValue("mysql"));
        assertThrows(IllegalArgumentException.class, () -> SqlDialect.fromValue("mariadb"));
        assertThrows(IllegalArgumentException.class, () -> SqlDialect.fromValue("clickhouse"));
        assertThrows(IllegalArgumentException.class, () -> SqlDialect.fromValue("duckdb"));
        assertThrows(IllegalArgumentException.class, () -> SqlDialect.fromValue("oracle"));
        assertThrows(IllegalArgumentException.class,
                () -> SqlDialect.detectFromJdbcUrl("jdbc:mysql://127.0.0.1:3306/mes_db", SqlDialect.POSTGRESQL));
        assertThrows(IllegalArgumentException.class,
                () -> SqlDialect.detectFromJdbcUrl("jdbc:clickhouse://127.0.0.1:8123/analytics", SqlDialect.POSTGRESQL));
        assertThrows(IllegalArgumentException.class,
                () -> SqlDialect.detectFromJdbcUrl("jdbc:duckdb:/tmp/analytics.duckdb", SqlDialect.POSTGRESQL));

        String pgInit = SqlDialect.POSTGRESQL.buildConnectionInitSql(true, 8000);
        assertTrue(pgInit.contains("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY"));
        assertTrue(pgInit.contains("SET statement_timeout = 8000"));
    }
}
