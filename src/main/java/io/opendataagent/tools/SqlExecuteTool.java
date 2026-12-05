package io.opendataagent.tools;

import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.enums.SqlDialect;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Isolated SQL execution tool bound to {@code businessJdbcTemplate} / {@link BusinessDataSourceRouter}.
 * Enforces SELECT-only validation, multi-statement rejection, cross-dialect forbidden keyword filtering,
 * JDBC parameter binding, and EXPLAIN dry-run validation (PostgreSQL &amp; MySQL).
 */
@Slf4j
@Component
public class SqlExecuteTool {

    private final JdbcTemplate defaultJdbcTemplate;
    private final BusinessDataSourceRouter dataSourceRouter;

    @Value("${dsl.explain.enabled:true}")
    private boolean explainEnabled = true;

    private static final List<String> COMMON_FORBIDDEN_KEYWORDS = List.of(
            "drop", "truncate", "alter", "create", "grant", "revoke",
            "insert", "update", "delete", "merge", "replace",
            "exec", "execute", "call"
    );

    private static final List<String> FORBIDDEN_KEYWORDS = buildForbiddenKeywords();

    private static List<String> buildForbiddenKeywords() {
        List<String> all = new ArrayList<>(COMMON_FORBIDDEN_KEYWORDS);
        for (SqlDialect dialect : SqlDialect.values()) {
            all.addAll(dialect.extraForbiddenKeywords());
        }
        return List.copyOf(all);
    }

    public SqlExecuteTool(JdbcTemplate defaultJdbcTemplate) {
        this(defaultJdbcTemplate, null);
    }

    @Autowired
    public SqlExecuteTool(
            @Qualifier("businessJdbcTemplate") JdbcTemplate defaultJdbcTemplate,
            BusinessDataSourceRouter dataSourceRouter) {
        this.defaultJdbcTemplate = defaultJdbcTemplate;
        this.dataSourceRouter = dataSourceRouter;
    }

    public record ExplainResult(boolean passed, String detail) {
    }

    public void setExplainEnabled(boolean explainEnabled) {
        this.explainEnabled = explainEnabled;
    }

    public List<Map<String, Object>> executeSql(String sql) {
        return executeSql(null, sql, null);
    }

    public List<Map<String, Object>> executeSql(String sql, List<Object> params) {
        return executeSql(null, sql, params);
    }

    public List<Map<String, Object>> executeSql(String datasourceCode, String sql, List<Object> params) {
        String trimmed = validateSqlSafety(sql);
        JdbcTemplate jdbcTemplate = resolveTemplate(datasourceCode);

        try {
            if (params != null && !params.isEmpty()) {
                return jdbcTemplate.queryForList(trimmed, params.toArray());
            }
            return jdbcTemplate.queryForList(trimmed);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("SQL execution failed (datasource={}): {}", datasourceCode, e.getMessage());
            throw new RuntimeException("SQL执行失败: " + e.getMessage(), e);
        }
    }

    public ExplainResult explainSql(String sql, List<Object> params) {
        return explainSql(null, sql, params);
    }

    /**
     * EXPLAIN dry-run check (PostgreSQL &amp; MySQL): verifies syntax, table/column existence, JOINs, and parameter types.
     */
    public ExplainResult explainSql(String datasourceCode, String sql, List<Object> params) {
        String trimmed;
        try {
            trimmed = validateSqlSafety(sql);
        } catch (IllegalArgumentException e) {
            return new ExplainResult(false, e.getMessage());
        }
        if (!explainEnabled) {
            return new ExplainResult(true, "explain disabled");
        }
        JdbcTemplate jdbcTemplate = resolveTemplate(datasourceCode);
        String explainSql = "EXPLAIN " + trimmed;
        try {
            List<Map<String, Object>> plan = (params != null && !params.isEmpty())
                    ? jdbcTemplate.queryForList(explainSql, params.toArray())
                    : jdbcTemplate.queryForList(explainSql);
            log.info("[EXPLAIN] Passed (datasource={}), rows={}", datasourceCode, plan == null ? 0 : plan.size());
            return new ExplainResult(true, "ok");
        } catch (Exception e) {
            Throwable root = NestedExceptionUtils.getMostSpecificCause(e);
            String detail = root != null && root.getMessage() != null
                    ? root.getMessage()
                    : e.getMessage();
            log.warn("[EXPLAIN] Rejected (datasource={}): sql={}, error={}", datasourceCode, trimmed, detail);
            return new ExplainResult(false, detail);
        }
    }

    private JdbcTemplate resolveTemplate(String datasourceCode) {
        if (dataSourceRouter != null) {
            return dataSourceRouter.resolveJdbcTemplate(datasourceCode);
        }
        return defaultJdbcTemplate;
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
