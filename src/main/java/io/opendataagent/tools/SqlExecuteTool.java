package io.opendataagent.tools;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.semantic.security.SqlSafetyValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Isolated SQL execution tool bound to {@code businessJdbcTemplate} / {@link BusinessDataSourceRouter}.
 * Enforces JSqlParser AST read-only validation (single-statement SELECT/CTE, function &amp; table whitelist),
 * JDBC parameter binding, and EXPLAIN dry-run validation.
 */
@Slf4j
@Component
public class SqlExecuteTool {

    private final JdbcTemplate defaultJdbcTemplate;
    private final BusinessDataSourceRouter dataSourceRouter;
    private final SqlSafetyValidator safetyValidator;

    @Value("${dsl.explain.enabled:true}")
    private boolean explainEnabled = true;

    public SqlExecuteTool(JdbcTemplate defaultJdbcTemplate) {
        this(defaultJdbcTemplate, null, new SqlSafetyValidator());
    }

    public SqlExecuteTool(JdbcTemplate defaultJdbcTemplate,
                          BusinessDataSourceRouter dataSourceRouter) {
        this(defaultJdbcTemplate, dataSourceRouter, new SqlSafetyValidator());
    }

    @Autowired
    public SqlExecuteTool(
            @Qualifier("businessJdbcTemplate") JdbcTemplate defaultJdbcTemplate,
            BusinessDataSourceRouter dataSourceRouter,
            SqlSafetyValidator safetyValidator) {
        this.defaultJdbcTemplate = defaultJdbcTemplate;
        this.dataSourceRouter = dataSourceRouter;
        this.safetyValidator = safetyValidator != null ? safetyValidator : new SqlSafetyValidator();
    }

    public record ExplainResult(boolean passed, String detail, double totalCost, long planRows) {
        public ExplainResult(boolean passed, String detail) {
            this(passed, detail, -1.0, -1L);
        }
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
        return executeSql(datasourceCode, sql, params, null);
    }

    public List<Map<String, Object>> executeSql(
            String datasourceCode, String sql, List<Object> params, EnrichedQueryDSL enriched) {
        String trimmed = validateSqlSafety(sql, enriched);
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

    public ExplainResult explainSql(String datasourceCode, String sql, List<Object> params) {
        return explainSql(datasourceCode, sql, params, null);
    }

    /**
     * PostgreSQL EXPLAIN dry-run check: verifies AST safety, syntax, table/column existence, JOINs, and parameter types.
     */
    public ExplainResult explainSql(
            String datasourceCode, String sql, List<Object> params, EnrichedQueryDSL enriched) {
        String trimmed;
        try {
            trimmed = validateSqlSafety(sql, enriched);
        } catch (IllegalArgumentException e) {
            return new ExplainResult(false, e.getMessage());
        }
        if (!explainEnabled) {
            return new ExplainResult(true, "explain disabled");
        }
        JdbcTemplate jdbcTemplate = resolveTemplate(datasourceCode);
        String explainSql = "EXPLAIN (FORMAT JSON) " + trimmed;
        try {
            List<Map<String, Object>> plan = (params != null && !params.isEmpty())
                    ? jdbcTemplate.queryForList(explainSql, params.toArray())
                    : jdbcTemplate.queryForList(explainSql);
            double[] parsed = extractExplainMetrics(plan);
            double totalCost = parsed[0];
            long planRows = (long) parsed[1];
            log.info("[EXPLAIN] Passed (datasource={}), cost={}, planRows={}",
                    datasourceCode, totalCost, planRows);
            return new ExplainResult(true, "ok", totalCost, planRows);
        } catch (Exception e) {
            Throwable root = NestedExceptionUtils.getMostSpecificCause(e);
            String detail = root != null && root.getMessage() != null
                    ? root.getMessage()
                    : e.getMessage();
            log.warn("[EXPLAIN] Rejected (datasource={}): sql={}, error={}", datasourceCode, trimmed, detail);
            return new ExplainResult(false, detail, -1.0, -1L);
        }
    }

    /**
     * Parses PostgreSQL EXPLAIN (FORMAT JSON) output for root Plan Total Cost and Plan Rows.
     */
    static double[] extractExplainMetrics(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return new double[]{-1.0, -1.0};
        }
        try {
            Object raw = rows.get(0).values().stream().findFirst().orElse(null);
            if (raw == null) {
                return new double[]{-1.0, -1.0};
            }
            String json = raw.toString().trim();
            if (!json.startsWith("[")) {
                return new double[]{-1.0, -1.0};
            }
            JSONArray arr = JSON.parseArray(json);
            if (arr == null || arr.isEmpty()) {
                return new double[]{-1.0, -1.0};
            }
            JSONObject plan = arr.getJSONObject(0).getJSONObject("Plan");
            if (plan == null) {
                return new double[]{-1.0, -1.0};
            }
            Double costObj = plan.getDouble("Total Cost");
            Double rowsObj = plan.getDouble("Plan Rows");
            double cost = costObj != null ? costObj : -1.0;
            double planRows = rowsObj != null ? rowsObj : -1.0;
            return new double[]{cost, planRows};
        } catch (Exception e) {
            return new double[]{-1.0, -1.0};
        }
    }

    private JdbcTemplate resolveTemplate(String datasourceCode) {
        if (dataSourceRouter != null) {
            return dataSourceRouter.resolveJdbcTemplate(datasourceCode);
        }
        return defaultJdbcTemplate;
    }

    public String validateSqlSafety(String sql) {
        return safetyValidator.validate(sql);
    }

    public String validateSqlSafety(String sql, EnrichedQueryDSL enriched) {
        return safetyValidator.validate(sql, enriched);
    }
}
