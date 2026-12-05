package io.opendataagent.semantic.translator;

import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.EnrichedComparison;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.EnrichedJoin;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.OrderByColumn;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.SelectColumn;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.WhereColumn;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

public abstract class AbstractDslTranslator implements DslTranslator {

    @Override
    public TranslatedSql translate(EnrichedQueryDSL dsl) {
        if (dsl == null || dsl.getMainPhysicalTable() == null
                || dsl.getMainPhysicalTable().isEmpty()) {
            throw new IllegalArgumentException("富化DSL缺少主表，无法翻译SQL");
        }
        boolean hasSelectCols = dsl.getSelectColumns() != null && !dsl.getSelectColumns().isEmpty();
        boolean hasTimeBucket = dsl.getTimeBucket() != null;
        if (!hasSelectCols && !hasTimeBucket) {
            throw new IllegalArgumentException("富化DSL缺少SELECT列，无法翻译SQL");
        }

        if (dsl.getComparison() != null) {
            return translateWithComparison(dsl);
        }

        List<Object> parameters = new ArrayList<>();
        StringBuilder sql = new StringBuilder(buildCoreSelectSql(dsl, -1, null, parameters));

        if (dsl.getOrderBy() != null && !dsl.getOrderBy().isEmpty()) {
            sql.append(" ORDER BY ");
            sql.append(buildOrderByClause(dsl.getOrderBy()));
        }

        if (dsl.getLimit() != null && dsl.getLimit() > 0) {
            sql.append(" LIMIT ").append(dsl.getLimit());
        }

        return new TranslatedSql(sql.toString(), parameters);
    }

    private TranslatedSql translateWithComparison(EnrichedQueryDSL dsl) {
        EnrichedComparison cmp = dsl.getComparison();
        String type = cmp.getType() == null ? "" : cmp.getType().trim().toUpperCase(Locale.ROOT);
        String targetAlias = cmp.getTargetMetricAlias();
        String qTarget = quoteIdentifier(targetAlias);
        List<Object> parameters = new ArrayList<>();

        if ("SHARE".equals(type)) {
            String baseSql = buildCoreSelectSql(dsl, -1, null, parameters);
            String partition = "";
            if (dsl.getTimeBucket() != null) {
                partition = "PARTITION BY base." + quoteIdentifier(dsl.getTimeBucket().getAlias());
            }
            StringBuilder sql = new StringBuilder();
            sql.append("WITH base AS (").append(baseSql).append(") ");
            sql.append("SELECT base.*, ")
                    .append("ROUND(base.").append(qTarget)
                    .append(" * 100.0 / NULLIF(SUM(base.").append(qTarget)
                    .append(") OVER (").append(partition).append("), 0), 2) AS ")
                    .append(quoteIdentifier(targetAlias + "_share_pct"))
                    .append(" FROM base");
            appendOuterOrderAndLimit(sql, dsl, "base");
            return new TranslatedSql(sql.toString(), parameters);
        }

        String pctSuffix = "YOY".equals(type) ? "_yoy_pct" : "_mom_pct";
        if (dsl.getTimeBucket() != null) {
            String baseSql = buildCoreSelectSql(dsl, -1, null, parameters);
            int offset = resolveLagOffset(type, dsl.getTimeBucket().getGranularity());
            List<String> dims = cmp.getDimensionAliases() == null ? List.of() : cmp.getDimensionAliases();
            String partitionPrefix = dims.isEmpty()
                    ? ""
                    : "PARTITION BY " + dims.stream()
                    .map(d -> "base." + quoteIdentifier(d))
                    .collect(Collectors.joining(", ")) + " ";
            String windowSpec = "(" + partitionPrefix
                    + "ORDER BY base." + quoteIdentifier(dsl.getTimeBucket().getAlias()) + " ASC)";
            String lagExpr = offset == 1
                    ? "LAG(base." + qTarget + ") OVER " + windowSpec
                    : "LAG(base." + qTarget + ", " + offset + ") OVER " + windowSpec;

            StringBuilder sql = new StringBuilder();
            sql.append("WITH base AS (").append(baseSql).append(") ");
            sql.append("SELECT base.*, ")
                    .append(lagExpr).append(" AS ").append(quoteIdentifier(targetAlias + "_prev")).append(", ")
                    .append("ROUND((base.").append(qTarget).append(" - ").append(lagExpr)
                    .append(") * 100.0 / NULLIF(").append(lagExpr).append(", 0), 2) AS ")
                    .append(quoteIdentifier(targetAlias + pctSuffix))
                    .append(" FROM base");
            appendOuterOrderAndLimit(sql, dsl, "base");
            return new TranslatedSql(sql.toString(), parameters);
        }

        // Scalar period-over-period comparison via dual CTE (current_period vs previous_period)
        String curSql = buildCoreSelectSql(dsl, -1, null, parameters);
        String prevSql = buildCoreSelectSql(
                dsl, cmp.getTimeRangeWhereIndex(), cmp.getPreviousPeriodParams(), parameters);

        List<String> dims = cmp.getDimensionAliases() == null ? List.of() : cmp.getDimensionAliases();
        String joinOn = dims.isEmpty()
                ? "TRUE"
                : dims.stream()
                .map(d -> "cur." + quoteIdentifier(d) + " = prev." + quoteIdentifier(d))
                .collect(Collectors.joining(" AND "));

        StringBuilder sql = new StringBuilder();
        sql.append("WITH current_period AS (").append(curSql)
                .append("), previous_period AS (").append(prevSql).append(") ");
        sql.append("SELECT cur.*, ")
                .append("prev.").append(qTarget).append(" AS ").append(quoteIdentifier(targetAlias + "_prev")).append(", ")
                .append("ROUND((cur.").append(qTarget).append(" - prev.").append(qTarget)
                .append(") * 100.0 / NULLIF(prev.").append(qTarget).append(", 0), 2) AS ")
                .append(quoteIdentifier(targetAlias + pctSuffix))
                .append(" FROM current_period cur LEFT JOIN previous_period prev ON ").append(joinOn);
        appendOuterOrderAndLimit(sql, dsl, "cur");
        return new TranslatedSql(sql.toString(), parameters);
    }

    private String buildCoreSelectSql(
            EnrichedQueryDSL dsl,
            int swapWhereIndex,
            List<Object> swapWhereParams,
            List<Object> parameters) {
        boolean hasSelectCols = dsl.getSelectColumns() != null && !dsl.getSelectColumns().isEmpty();
        boolean hasTimeBucket = dsl.getTimeBucket() != null;

        StringBuilder sql = new StringBuilder();
        String timeBucketExpr = null;
        List<String> selectParts = new ArrayList<>();
        if (hasTimeBucket) {
            EnrichedQueryDSL.TimeBucket tb = dsl.getTimeBucket();
            timeBucketExpr = formatTimeBucket(
                    quoteIdentifier(tb.getPhysicalColumn()), tb.getGranularity());
            selectParts.add(timeBucketExpr + " AS " + quoteIdentifier(tb.getAlias()));
        }
        if (hasSelectCols) {
            selectParts.add(buildSelectClause(dsl.getSelectColumns()));
        }

        sql.append("SELECT ");
        sql.append(String.join(", ", selectParts));
        sql.append(" FROM ");
        sql.append(quoteIdentifier(dsl.getMainPhysicalTable()));

        if (dsl.getJoins() != null && !dsl.getJoins().isEmpty()) {
            for (EnrichedJoin join : dsl.getJoins()) {
                sql.append(" ").append(buildJoinClause(join));
            }
        }

        List<WhereColumn> wheres = dsl.getWhereConditions();
        if (wheres != null && !wheres.isEmpty()) {
            sql.append(" WHERE ");
            sql.append(appendParameterizedConditions(wheres, swapWhereIndex, swapWhereParams, parameters));
        }

        List<String> groupByParts = new ArrayList<>();
        if (timeBucketExpr != null && !dsl.isDetailQuery()) {
            groupByParts.add(timeBucketExpr);
        }
        if (dsl.getGroupBy() != null && !dsl.getGroupBy().isEmpty()) {
            dsl.getGroupBy().stream()
                    .map(this::quoteIdentifier)
                    .forEach(groupByParts::add);
        }
        if (!groupByParts.isEmpty()) {
            sql.append(" GROUP BY ");
            sql.append(String.join(", ", groupByParts));
        }

        List<WhereColumn> havings = dsl.getHavingConditions();
        if (havings != null && !havings.isEmpty()) {
            sql.append(" HAVING ");
            sql.append(appendParameterizedConditions(havings, -1, null, parameters));
        }

        return sql.toString();
    }

    private void appendOuterOrderAndLimit(StringBuilder sql, EnrichedQueryDSL dsl, String cteAlias) {
        if (dsl.getOrderBy() != null && !dsl.getOrderBy().isEmpty()) {
            Map<String, String> exprToAlias = new HashMap<>();
            if (dsl.getSelectColumns() != null) {
                for (SelectColumn col : dsl.getSelectColumns()) {
                    if (col != null && col.getExpression() != null && col.getAlias() != null) {
                        exprToAlias.put(col.getExpression(), col.getAlias());
                    }
                }
            }
            String orderClause = dsl.getOrderBy().stream()
                    .map(o -> {
                        String mapped = exprToAlias.getOrDefault(o.getExpression(), o.getExpression());
                        return cteAlias + "." + quoteIdentifier(mapped)
                                + " " + normalizeDirection(o.getDirection());
                    })
                    .collect(Collectors.joining(", "));
            sql.append(" ORDER BY ").append(orderClause);
        }
        if (dsl.getLimit() != null && dsl.getLimit() > 0) {
            sql.append(" LIMIT ").append(dsl.getLimit());
        }
    }

    private static int resolveLagOffset(String comparisonType, String granularity) {
        if (!"YOY".equals(comparisonType)) {
            return 1;
        }
        String g = granularity == null ? "MONTH" : granularity.trim().toUpperCase(Locale.ROOT);
        return switch (g) {
            case "YEAR" -> 1;
            case "QUARTER" -> 4;
            case "MONTH" -> 12;
            case "WEEK" -> 52;
            case "DAY" -> 365;
            default -> 1;
        };
    }

    private String appendParameterizedConditions(
            List<WhereColumn> conditions,
            int swapIndex,
            List<Object> swapParams,
            List<Object> parameters) {
        List<String> parts = new ArrayList<>(conditions.size());
        for (int i = 0; i < conditions.size(); i++) {
            WhereColumn c = conditions.get(i);
            List<Object> activeParams = (i == swapIndex && swapParams != null)
                    ? swapParams
                    : c.getParameters();
            if (activeParams != null && !activeParams.isEmpty()) {
                parameters.addAll(activeParams);
            }
            parts.add(c.getExpression());
        }
        return String.join(" AND ", parts);
    }

    protected String buildSelectClause(List<SelectColumn> columns) {
        return columns.stream()
                .map(c -> {
                    String expr = c.getExpression();
                    if (c.getAlias() != null && !c.getAlias().isEmpty()) {
                        return expr + " AS " + quoteIdentifier(c.getAlias());
                    }
                    return expr;
                })
                .collect(Collectors.joining(", "));
    }

    protected String buildJoinClause(EnrichedJoin join) {
        String joinType = join.getJoinType() != null ? join.getJoinType().trim() : "LEFT JOIN";
        if (!joinType.toUpperCase(Locale.ROOT).contains("JOIN")) {
            joinType = joinType + " JOIN";
        }
        String tableRef = quoteIdentifier(join.getPhysicalTable());
        if (join.getTableAlias() != null && !join.getTableAlias().isBlank()) {
            tableRef = tableRef + " AS " + quoteIdentifier(join.getTableAlias().trim());
        }
        return joinType + " " + tableRef + " ON " + join.getOnCondition();
    }

    protected String buildOrderByClause(List<OrderByColumn> orderBys) {
        return orderBys.stream()
                .map(o -> quoteIdentifier(o.getExpression())
                        + " " + normalizeDirection(o.getDirection()))
                .collect(Collectors.joining(", "));
    }

    protected String normalizeDirection(String direction) {
        if (direction == null || direction.isBlank()) {
            return "DESC";
        }
        String upper = direction.trim().toUpperCase(Locale.ROOT);
        if (!"ASC".equals(upper) && !"DESC".equals(upper)) {
            throw new IllegalArgumentException("Invalid ORDER BY direction: " + direction);
        }
        return upper;
    }

    protected abstract String quoteIdentifier(String identifier);

    protected abstract String formatTimeBucket(String quotedColumn, String granularity);
}
