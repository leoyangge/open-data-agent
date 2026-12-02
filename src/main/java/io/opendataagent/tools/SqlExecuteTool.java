package io.opendataagent.tools;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Isolated SQL execution tool bound to {@code businessJdbcTemplate} (read-only datasource).
 * Enforces SELECT-only validation, multi-statement rejection, forbidden keyword filtering,
 * JDBC parameter binding, and PostgreSQL EXPLAIN dry-run validation.
 */
@Slf4j
@Component
public class SqlExecuteTool {

    private final JdbcTemplate jdbcTemplate;

    @Value("${dsl.explain.enabled:true}")
    private boolean explainEnabled = true;

    private static final List<String> FORBIDDEN_KEYWORDS = List.of(
            "drop", "truncate", "alter", "create", "grant", "revoke",
            "insert", "update", "delete", "merge",
            "exec", "execute", "pg_sleep", "pg_terminate_backend",
            "copy", "lo_import", "lo_export"
    );

    @Autowired
    public SqlExecuteTool(@Qualifier("businessJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public record ExplainResult(boolean passed, String detail) {
    }

    public void setExplainEnabled(boolean explainEnabled) {
        this.explainEnabled = explainEnabled;
    }

    public List<Map<String, Object>> executeSql(String sql) {
        return executeSql(sql, null);
    }

    public List<Map<String, Object>> executeSql(String sql, List<Object> params) {
        String trimmed = validateSqlSafety(sql);

        try {
            if (params != null && !params.isEmpty()) {
                return jdbcTemplate.queryForList(trimmed, params.toArray());
            }
            return jdbcTemplate.queryForList(trimmed);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("SQL execution failed: {}", e.getMessage());
            throw new RuntimeException("SQL执行失败: " + e.getMessage(), e);
        }
    }

    /**
     * PostgreSQL EXPLAIN dry-run check: verifies syntax, table/column existence, JOINs, and parameter types.
     */
    public ExplainResult explainSql(String sql, List<Object> params) {
        String trimmed;
        try {
            trimmed = validateSqlSafety(sql);
        } catch (IllegalArgumentException e) {
            return new ExplainResult(false, e.getMessage());
        }
        if (!explainEnabled) {
            return new ExplainResult(true, "explain disabled");
        }
        String explainSql = "EXPLAIN " + trimmed;
        try {
            List<Map<String, Object>> plan = (params != null && !params.isEmpty())
                    ? jdbcTemplate.queryForList(explainSql, params.toArray())
                    : jdbcTemplate.queryForList(explainSql);
            log.info("[EXPLAIN] Passed, rows={}", plan == null ? 0 : plan.size());
            return new ExplainResult(true, "ok");
        } catch (Exception e) {
            Throwable root = NestedExceptionUtils.getMostSpecificCause(e);
            String detail = root != null && root.getMessage() != null
                    ? root.getMessage()
                    : e.getMessage();
            log.warn("[EXPLAIN] Rejected: sql={}, error={}", trimmed, detail);
            return new ExplainResult(false, detail);
        }
    }

    private String validateSqlSafety(String sql) {
        String trimmed = sql == null ? "" : sql.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);

        if (!lower.startsWith("select")) {
            throw new IllegalArgumentException("只允许SELECT语句");
        }
        if (trimmed.contains(";")) {
            throw new IllegalArgumentException("不允许包含分号的多语句SQL");
        }

        for (String keyword : FORBIDDEN_KEYWORDS) {
            if (lower.matches(".*\\b" + keyword + "\\b.*")) {
                throw new IllegalArgumentException("SQL包含禁止的关键字: " + keyword);
            }
        }
        return trimmed;
    }
}
