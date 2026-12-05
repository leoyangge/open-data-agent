package io.opendataagent.semantic.translator;

import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.EnrichedJoin;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.OrderByColumn;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.SelectColumn;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.WhereColumn;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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

        StringBuilder sql = new StringBuilder();
        List<Object> parameters = new ArrayList<>();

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
            sql.append(appendParameterizedConditions(wheres, parameters));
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
            sql.append(appendParameterizedConditions(havings, parameters));
        }

        if (dsl.getOrderBy() != null && !dsl.getOrderBy().isEmpty()) {
            sql.append(" ORDER BY ");
            sql.append(buildOrderByClause(dsl.getOrderBy()));
        }

        if (dsl.getLimit() != null && dsl.getLimit() > 0) {
            sql.append(" LIMIT ").append(dsl.getLimit());
        }

        return new TranslatedSql(sql.toString(), parameters);
    }

    private String appendParameterizedConditions(
            List<WhereColumn> conditions, List<Object> parameters) {
        return conditions.stream()
                .map(c -> {
                    if (c.getParameters() != null && !c.getParameters().isEmpty()) {
                        parameters.addAll(c.getParameters());
                    }
                    return c.getExpression();
                })
                .collect(Collectors.joining(" AND "));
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
