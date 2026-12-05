package io.opendataagent.tools;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SqlExecuteToolExplainTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    private SqlExecuteTool sqlExecuteTool;

    @BeforeEach
    void setUp() {
        sqlExecuteTool = new SqlExecuteTool(jdbcTemplate);
    }

    @Test
    void explainSqlPassesWithParameterizedQueryAndParsesJsonMetrics() {
        String pgJsonPlan = "[{\"Plan\":{\"Node Type\":\"Aggregate\",\"Total Cost\":28.75,\"Plan Rows\":12}}]";
        when(jdbcTemplate.queryForList(
                "EXPLAIN (FORMAT JSON) SELECT AVG(score) FROM t_score WHERE subject = ?",
                new Object[]{"数学"}))
                .thenReturn(List.of(Map.of("QUERY PLAN", pgJsonPlan)));

        var result = sqlExecuteTool.explainSql(
                "SELECT AVG(score) FROM t_score WHERE subject = ?",
                List.of("数学"));

        assertTrue(result.passed());
        assertEquals(28.75, result.totalCost(), 0.001);
        assertEquals(12L, result.planRows());
        verify(jdbcTemplate).queryForList(
                "EXPLAIN (FORMAT JSON) SELECT AVG(score) FROM t_score WHERE subject = ?",
                new Object[]{"数学"});
    }

    @Test
    void explainSqlRejectsUnsafeSqlWithoutCallingDb() {
        var result = sqlExecuteTool.explainSql("DELETE FROM t_score", List.of());
        assertFalse(result.passed());
        assertTrue(result.detail().contains("只允许SELECT或只读WITH CTE查询语句"));
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void explainSqlReturnsRootCauseDetailOnPostgresError() {
        SQLException pgErr = new SQLException("ERROR: column \"bad_col\" does not exist");
        when(jdbcTemplate.queryForList("EXPLAIN (FORMAT JSON) SELECT bad_col FROM t_score"))
                .thenThrow(new BadSqlGrammarException("explain", "EXPLAIN ...", pgErr));

        var result = sqlExecuteTool.explainSql("SELECT bad_col FROM t_score", List.of());

        assertFalse(result.passed());
        assertEquals("ERROR: column \"bad_col\" does not exist", result.detail());
    }
}
