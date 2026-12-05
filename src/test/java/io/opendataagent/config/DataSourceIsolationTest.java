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
                () -> tool.executeSql("SELECT SLEEP(5)", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> tool.executeSql("SELECT * FROM work_orders INTO OUTFILE '/tmp/x'", List.of()));

        verifyNoInteractions(businessJdbcTemplate);
    }

    @Test
    void detectsDialectAndGeneratesDialectSpecificReadOnlyInitSql() {
        assertEquals(SqlDialect.MYSQL,
                SqlDialect.detectFromJdbcUrl("jdbc:mysql://127.0.0.1:3306/mes_db", SqlDialect.POSTGRESQL));
        assertEquals(SqlDialect.POSTGRESQL,
                SqlDialect.detectFromJdbcUrl("jdbc:postgresql://127.0.0.1:5432/mes_db", SqlDialect.MYSQL));
        assertTrue(SqlDialect.MYSQL.buildConnectionInitSql(true, 8000)
                .contains("SET SESSION TRANSACTION READ ONLY"));
        assertTrue(SqlDialect.MYSQL.buildConnectionInitSql(true, 8000)
                .contains("max_execution_time = 8000"));
        assertTrue(SqlDialect.POSTGRESQL.buildConnectionInitSql(true, 8000)
                .contains("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY"));
    }
}
