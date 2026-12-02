package io.opendataagent.config;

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
                () -> tool.executeSql("UPDATE demo_shop.orders SET status = 'CANCELLED'", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> tool.executeSql("SELECT 1; DROP TABLE demo_shop.orders", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> tool.executeSql("SELECT pg_sleep(5)", List.of()));

        verifyNoInteractions(businessJdbcTemplate);
    }
}
