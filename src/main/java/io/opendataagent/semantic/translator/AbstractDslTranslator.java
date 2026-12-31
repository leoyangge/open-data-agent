package io.opendataagent.semantic.translator;

import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.EnrichedComparison;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.EnrichedJoin;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.EnrichedWindowRank;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.OrderByColumn;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.SelectColumn;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.TimeBucket;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.WhereColumn;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public abstract class AbstractDslTranslator implements DslTranslator {

    private static final Set<String> SUPPORTED_RANK_FUNCTIONS = Set.of("ROW_NUMBER", "RANK", "DENSE_RANK");

    protected record CteDef(String name, String sql) {
    }

    @Override
    public TranslatedSql translate(EnrichedQueryDSL dsl) {
        if (dsl == null) {
            throw new IllegalArgumentException("富化DSL缺少主表，无法翻译SQL");
        }
        validateOffset(dsl.getOffset());

        if (dsl.getDrillAcrossBranches() != null && !dsl.getDrillAcrossBranches().isEmpty()) {
            return translateDrillAcross(dsl);
        }

        validateSingleBranchDsl(dsl);

        if (dsl.getComparison() != null) {
            return translateWithComparison(dsl);
        }

        List<Object> parameters = new ArrayList<>();
        List<CteDef> ctes = new ArrayList<>();

        String bodySql = shouldFillMissingBuckets(dsl)
                ? buildFilledBucketsBody(dsl, ctes, parameters)
                : buildCoreSelectSql(dsl, -1, null, parameters);

        if (dsl.getWindowRank() != null) {
            String finalBody = wrapWithWindowRank(ctes, bodySql, dsl, "ranked_base");
            return new TranslatedSql(renderWithCtes(ctes, finalBody), parameters);
        }

        StringBuilder sql = new StringBuilder(renderWithCtes(ctes, bodySql));
        if (dsl.getOrderBy() != null && !dsl.getOrderBy().isEmpty()) {
            if (!ctes.isEmpty()) {
                appendAliasOrderBy(sql, dsl);
            } else {
                sql.append(" ORDER BY ");
                sql.append(buildOrderByClause(dsl.getOrderBy()));
            }
        }
        appendLimitOffset(sql, dsl.getLimit(), dsl.getOffset());

        return new TranslatedSql(sql.toString(), parameters);
    }

    private void validateSingleBranchDsl(EnrichedQueryDSL dsl) {
        if (dsl.getMainPhysicalTable() == null || dsl.getMainPhysicalTable().isEmpty()) {
            throw new IllegalArgumentException("富化DSL缺少主表，无法翻译SQL");
        }
        boolean hasSelectCols = dsl.getSelectColumns() != null && !dsl.getSelectColumns().isEmpty();
        boolean hasTimeBucket = dsl.getTimeBucket() != null;
        if (!hasSelectCols && !hasTimeBucket) {
            throw new IllegalArgumentException("富化DSL缺少SELECT列，无法翻译SQL");
        }
    }

    private void validateOffset(Integer offset) {
        if (offset != null && offset < 0) {
            throw new IllegalArgumentException("OFFSET不能为负数: " + offset);
        }
    }

    private boolean shouldFillMissingBuckets(EnrichedQueryDSL dsl) {
        return dsl.isFillMissingBuckets()
                && dsl.getTimeBucket() != null
                && !dsl.isDetailQuery();
    }

    private String buildFilledBucketsBody(
            EnrichedQueryDSL dsl,
            List<CteDef> ctes,
            List<Object> parameters) {
        return buildFilledBucketsBody(dsl, ctes, parameters, -1, null, dsl.getTimeBucket());
    }

    private String buildFilledBucketsBody(
            EnrichedQueryDSL dsl,
            List<CteDef> ctes,
            List<Object> parameters,
            int swapWhereIndex,
            List<Object> swapWhereParams,
            TimeBucket spineTimeBucket) {
        TimeBucket tb = spineTimeBucket != null ? spineTimeBucket : dsl.getTimeBucket();
        String rawCte = "raw_buckets";
        String rawSql = buildCoreSelectSql(dsl, swapWhereIndex, swapWhereParams, parameters);
        ctes.add(new CteDef(rawCte, rawSql));

        String spineCte = "calendar_spine";
        String spineSql = buildCalendarSpineSql(tb, rawCte, parameters);
        ctes.add(new CteDef(spineCte, spineSql));

        String qBucket = quoteIdentifier(tb.getAlias());
        List<SelectColumn> selectCols = dsl.getSelectColumns() != null ? dsl.getSelectColumns() : List.of();
        List<SelectColumn> dimCols = new ArrayList<>();
        for (SelectColumn col : selectCols) {
            if (col == null || col.getAlias() == null || col.getAlias().isBlank()) {
                continue;
            }
            if (!isMetricColumn(col, selectCols)) {
                dimCols.add(col);
            }
        }

        List<String> projections = new ArrayList<>();
        projections.add(spineCte + "." + qBucket + " AS " + qBucket);

        StringBuilder fromClause = new StringBuilder();
        fromClause.append(" FROM ").append(spineCte);

        StringBuilder joinOn = new StringBuilder();
        joinOn.append(rawCte).append(".").append(qBucket)
                .append(" = ").append(spineCte).append(".").append(qBucket);

        if (!dimCols.isEmpty()) {
            String dimCte = "dim_keys";
            String distinctDims = dimCols.stream()
                    .map(c -> quoteIdentifier(c.getAlias()))
                    .collect(Collectors.joining(", "));
            ctes.add(new CteDef(dimCte, "SELECT DISTINCT " + distinctDims + " FROM " + rawCte));
            fromClause.append(" CROSS JOIN ").append(dimCte);
            for (SelectColumn dc : dimCols) {
                String qd = quoteIdentifier(dc.getAlias());
                joinOn.append(" AND ").append(rawCte).append(".").append(qd)
                        .append(" IS NOT DISTINCT FROM ").append(dimCte).append(".").append(qd);
            }
        }

        for (SelectColumn col : selectCols) {
            if (col == null || col.getAlias() == null || col.getAlias().isBlank()) {
                continue;
            }
            String qAlias = quoteIdentifier(col.getAlias());
            if (isMetricColumn(col, selectCols)) {
                projections.add("COALESCE(" + rawCte + "." + qAlias + ", 0) AS " + qAlias);
            } else {
                projections.add("dim_keys." + qAlias + " AS " + qAlias);
            }
        }

        fromClause.append(" LEFT JOIN ").append(rawCte).append(" ON ").append(joinOn);
        return "SELECT " + String.join(", ", projections) + fromClause;
    }

    private TranslatedSql translateDrillAcross(EnrichedQueryDSL dsl) {
        List<EnrichedQueryDSL> branches = dsl.getDrillAcrossBranches();
        if (branches.size() == 1) {
            EnrichedQueryDSL single = branches.get(0);
            validateSingleBranchDsl(single);
            if (dsl.getOrderBy() != null && !dsl.getOrderBy().isEmpty()
                    && (single.getOrderBy() == null || single.getOrderBy().isEmpty())) {
                single.setOrderBy(dsl.getOrderBy());
            }
            if (dsl.getLimit() != null && single.getLimit() == null) {
                single.setLimit(dsl.getLimit());
            }
            if (dsl.getOffset() != null && single.getOffset() == null) {
                single.setOffset(dsl.getOffset());
            }
            if (dsl.getWindowRank() != null && single.getWindowRank() == null) {
                single.setWindowRank(dsl.getWindowRank());
            }
            if (dsl.isFillMissingBuckets() && !single.isFillMissingBuckets()) {
                single.setFillMissingBuckets(true);
            }
            if (dsl.getComparison() != null && single.getComparison() == null) {
                single.setComparison(dsl.getComparison());
            }
            return translate(single);
        }

        if (dsl.getComparison() != null) {
            String cmpType = dsl.getComparison().getType();
            String typeSuffix = (cmpType != null && !cmpType.isBlank())
                    ? "=" + cmpType.trim().toUpperCase(Locale.ROOT)
                    : "";
            throw new IllegalArgumentException(
                    "跨实体多事实表查询暂不支持对比分析(comparison" + typeSuffix
                            + ")，请拆分为单事实表对比查询或移除 comparison");
        }

        List<Object> parameters = new ArrayList<>();
        List<CteDef> ctes = new ArrayList<>();
        Map<String, String> aliasToBranchCte = new LinkedHashMap<>();
        List<String> branchNames = new ArrayList<>(branches.size());

        for (int i = 0; i < branches.size(); i++) {
            EnrichedQueryDSL branch = branches.get(i);
            validateSingleBranchDsl(branch);
            String cteName = "branch_" + i;
            branchNames.add(cteName);
            String branchSql = buildCoreSelectSql(branch, -1, null, parameters);
            ctes.add(new CteDef(cteName, branchSql));
            if (branch.getSelectColumns() != null) {
                for (SelectColumn col : branch.getSelectColumns()) {
                    if (col != null && col.getAlias() != null && !col.getAlias().isBlank()) {
                        aliasToBranchCte.putIfAbsent(col.getAlias(), cteName);
                    }
                }
            }
        }

        LinkedHashSet<String> sharedKeys = new LinkedHashSet<>();
        TimeBucket outerTb = dsl.getTimeBucket();
        if (outerTb == null) {
            for (EnrichedQueryDSL b : branches) {
                if (b.getTimeBucket() != null) {
                    outerTb = b.getTimeBucket();
                    break;
                }
            }
        }
        if (outerTb != null && (outerTb.getRangeStart() == null || outerTb.getRangeEnd() == null)) {
            for (EnrichedQueryDSL b : branches) {
                TimeBucket bTb = b.getTimeBucket();
                if (bTb != null && bTb.getRangeStart() != null && bTb.getRangeEnd() != null) {
                    outerTb = bTb;
                    break;
                }
            }
        }
        if (outerTb != null && outerTb.getAlias() != null && !outerTb.getAlias().isBlank()) {
            sharedKeys.add(outerTb.getAlias());
        }
        if (dsl.getDrillAcrossSharedDimensionAliases() != null) {
            for (String alias : dsl.getDrillAcrossSharedDimensionAliases()) {
                if (alias != null && !alias.isBlank()) {
                    sharedKeys.add(alias.trim());
                }
            }
        }

        boolean fillBuckets = dsl.isFillMissingBuckets()
                && outerTb != null
                && outerTb.getAlias() != null
                && !outerTb.getAlias().isBlank();

        String bodySql;
        if (fillBuckets) {
            bodySql = buildFilledDrillAcrossBody(
                    dsl, outerTb, branchNames, sharedKeys, aliasToBranchCte, ctes, parameters);
        } else {
            List<String> projections = buildDrillAcrossProjections(dsl, outerTb, branchNames, sharedKeys, aliasToBranchCte);
            StringBuilder body = new StringBuilder();
            body.append("SELECT ").append(String.join(", ", projections));
            body.append(" FROM ").append(branchNames.get(0));

            for (int i = 1; i < branchNames.size(); i++) {
                String rightBranch = branchNames.get(i);
                body.append(" FULL OUTER JOIN ").append(rightBranch).append(" ON ");
                if (sharedKeys.isEmpty()) {
                    body.append("TRUE");
                } else {
                    List<String> onParts = new ArrayList<>();
                    for (String key : sharedKeys) {
                        String qk = quoteIdentifier(key);
                        String leftExpr;
                        if (i == 1) {
                            leftExpr = branchNames.get(0) + "." + qk;
                        } else {
                            List<String> prevRefs = new ArrayList<>(i);
                            for (int p = 0; p < i; p++) {
                                prevRefs.add(branchNames.get(p) + "." + qk);
                            }
                            leftExpr = "COALESCE(" + String.join(", ", prevRefs) + ")";
                        }
                        onParts.add(leftExpr + " IS NOT DISTINCT FROM " + rightBranch + "." + qk);
                    }
                    body.append(String.join(" AND ", onParts));
                }
            }
            bodySql = body.toString();
        }

        if (dsl.getWindowRank() != null) {
            String finalBody = wrapWithWindowRank(ctes, bodySql, dsl, "ranked_base");
            return new TranslatedSql(renderWithCtes(ctes, finalBody), parameters);
        }

        StringBuilder sql = new StringBuilder(renderWithCtes(ctes, bodySql));
        if (dsl.getOrderBy() != null && !dsl.getOrderBy().isEmpty()) {
            appendAliasOrderBy(sql, dsl);
        }
        appendLimitOffset(sql, dsl.getLimit(), dsl.getOffset());
        return new TranslatedSql(sql.toString(), parameters);
    }

    private String buildFilledDrillAcrossBody(
            EnrichedQueryDSL dsl,
            TimeBucket outerTb,
            List<String> branchNames,
            LinkedHashSet<String> sharedKeys,
            Map<String, String> aliasToBranchCte,
            List<CteDef> ctes,
            List<Object> parameters) {
        String tbAlias = outerTb.getAlias();
        String qTb = quoteIdentifier(tbAlias);
        List<String> sharedDimKeys = sharedKeys.stream()
                .filter(k -> !k.equals(tbAlias))
                .toList();

        String spineSourceCte;
        if (outerTb.getRangeStart() != null && outerTb.getRangeEnd() != null) {
            spineSourceCte = branchNames.get(0);
        } else {
            spineSourceCte = "all_buckets";
            String unionSql = branchNames.stream()
                    .map(b -> "SELECT " + qTb + " FROM " + b)
                    .collect(Collectors.joining(" UNION "));
            ctes.add(new CteDef(spineSourceCte, unionSql));
        }

        String spineCte = "calendar_spine";
        String spineSql = buildCalendarSpineSql(outerTb, spineSourceCte, parameters);
        ctes.add(new CteDef(spineCte, spineSql));

        String dimCte = "dim_keys";
        if (!sharedDimKeys.isEmpty()) {
            String dimColsSql = sharedDimKeys.stream()
                    .map(this::quoteIdentifier)
                    .collect(Collectors.joining(", "));
            String dimUnionSql = branchNames.stream()
                    .map(b -> "SELECT " + dimColsSql + " FROM " + b)
                    .collect(Collectors.joining(" UNION "));
            ctes.add(new CteDef(dimCte, dimUnionSql));
        }

        List<String> projections = new ArrayList<>();
        Set<String> emitted = new LinkedHashSet<>();
        projections.add(spineCte + "." + qTb + " AS " + qTb);
        emitted.add(tbAlias);

        List<SelectColumn> outerCols = dsl.getSelectColumns();
        if (outerCols != null && !outerCols.isEmpty()) {
            for (SelectColumn col : outerCols) {
                if (col == null || col.getAlias() == null || col.getAlias().isBlank()) {
                    continue;
                }
                String alias = col.getAlias();
                if (!emitted.add(alias)) {
                    continue;
                }
                String qAlias = quoteIdentifier(alias);
                if (sharedKeys.contains(alias)) {
                    projections.add(dimCte + "." + qAlias + " AS " + qAlias);
                } else {
                    String owner = aliasToBranchCte.getOrDefault(alias, branchNames.get(0));
                    projections.add("COALESCE(" + owner + "." + qAlias + ", 0) AS " + qAlias);
                }
            }
        } else {
            for (String dk : sharedDimKeys) {
                if (emitted.add(dk)) {
                    String qDk = quoteIdentifier(dk);
                    projections.add(dimCte + "." + qDk + " AS " + qDk);
                }
            }
            for (Map.Entry<String, String> entry : aliasToBranchCte.entrySet()) {
                String alias = entry.getKey();
                if (emitted.add(alias)) {
                    String qAlias = quoteIdentifier(alias);
                    projections.add("COALESCE(" + entry.getValue() + "." + qAlias + ", 0) AS " + qAlias);
                }
            }
        }

        StringBuilder body = new StringBuilder();
        body.append("SELECT ").append(String.join(", ", projections));
        body.append(" FROM ").append(spineCte);
        if (!sharedDimKeys.isEmpty()) {
            body.append(" CROSS JOIN ").append(dimCte);
        }
        for (String branchName : branchNames) {
            body.append(" LEFT JOIN ").append(branchName).append(" ON ")
                    .append(branchName).append(".").append(qTb)
                    .append(" = ").append(spineCte).append(".").append(qTb);
            for (String dk : sharedDimKeys) {
                String qDk = quoteIdentifier(dk);
                body.append(" AND ").append(branchName).append(".").append(qDk)
                        .append(" IS NOT DISTINCT FROM ").append(dimCte).append(".").append(qDk);
            }
        }
        return body.toString();
    }

    private List<String> buildDrillAcrossProjections(
            EnrichedQueryDSL dsl,
            TimeBucket outerTb,
            List<String> branchNames,
            LinkedHashSet<String> sharedKeys,
            Map<String, String> aliasToBranchCte) {
        List<String> projections = new ArrayList<>();
        Set<String> emitted = new LinkedHashSet<>();

        if (outerTb != null && outerTb.getAlias() != null && !outerTb.getAlias().isBlank()) {
            String tbAlias = outerTb.getAlias();
            projections.add(formatCoalescedKeyProjection(tbAlias, branchNames));
            emitted.add(tbAlias);
        }

        List<SelectColumn> outerCols = dsl.getSelectColumns();
        if (outerCols != null && !outerCols.isEmpty()) {
            for (SelectColumn col : outerCols) {
                if (col == null || col.getAlias() == null || col.getAlias().isBlank()) {
                    continue;
                }
                String alias = col.getAlias();
                if (!emitted.add(alias)) {
                    continue;
                }
                if (sharedKeys.contains(alias)) {
                    projections.add(formatCoalescedKeyProjection(alias, branchNames));
                } else {
                    String owner = aliasToBranchCte.getOrDefault(alias, branchNames.get(0));
                    String qAlias = quoteIdentifier(alias);
                    projections.add(owner + "." + qAlias + " AS " + qAlias);
                }
            }
        } else {
            for (String key : sharedKeys) {
                if (emitted.add(key)) {
                    projections.add(formatCoalescedKeyProjection(key, branchNames));
                }
            }
            for (Map.Entry<String, String> entry : aliasToBranchCte.entrySet()) {
                String alias = entry.getKey();
                if (emitted.add(alias)) {
                    String qAlias = quoteIdentifier(alias);
                    projections.add(entry.getValue() + "." + qAlias + " AS " + qAlias);
                }
            }
        }
        return projections;
    }

    private String formatCoalescedKeyProjection(String alias, List<String> branchNames) {
        String qAlias = quoteIdentifier(alias);
        String coalesced = branchNames.stream()
                .map(b -> b + "." + qAlias)
                .collect(Collectors.joining(", "));
        return "COALESCE(" + coalesced + ") AS " + qAlias;
    }

    private TranslatedSql translateWithComparison(EnrichedQueryDSL dsl) {
        EnrichedComparison cmp = dsl.getComparison();
        String type = cmp.getType() == null ? "" : cmp.getType().trim().toUpperCase(Locale.ROOT);
        String targetAlias = cmp.getTargetMetricAlias();
        String qTarget = quoteIdentifier(targetAlias);
        List<Object> parameters = new ArrayList<>();
        List<CteDef> ctes = new ArrayList<>();
        boolean hasWindowRank = dsl.getWindowRank() != null;

        if ("SHARE".equals(type)) {
            if (shouldFillMissingBuckets(dsl)) {
                String filledSql = buildFilledBucketsBody(dsl, ctes, parameters);
                ctes.add(new CteDef("base", filledSql));
            } else {
                String baseSql = buildCoreSelectSql(dsl, -1, null, parameters);
                ctes.add(new CteDef("base", baseSql));
            }
            String partition = "";
            if (dsl.getTimeBucket() != null) {
                partition = "PARTITION BY base." + quoteIdentifier(dsl.getTimeBucket().getAlias());
            }
            StringBuilder body = new StringBuilder();
            body.append("SELECT base.*, ")
                    .append("ROUND(base.").append(qTarget)
                    .append(" * 100.0 / NULLIF(SUM(base.").append(qTarget)
                    .append(") OVER (").append(partition).append("), 0), 2) AS ")
                    .append(quoteIdentifier(targetAlias + "_share_pct"))
                    .append(" FROM base");
            if (hasWindowRank) {
                String finalBody = wrapWithWindowRank(ctes, body.toString(), dsl, "ranked_base");
                return new TranslatedSql(renderWithCtes(ctes, finalBody), parameters);
            }
            appendOuterOrderAndLimit(body, dsl, "base");
            return new TranslatedSql(renderWithCtes(ctes, body.toString()), parameters);
        }

        String pctSuffix = "YOY".equals(type) ? "_yoy_pct" : "_mom_pct";
        if (dsl.getTimeBucket() != null) {
            boolean hasExpandedRange = cmp.getTimeRangeWhereIndex() >= 0
                    && cmp.getExpandedTimeRangeParams() != null
                    && !cmp.getExpandedTimeRangeParams().isEmpty();
            boolean fillBuckets = shouldFillMissingBuckets(dsl);
            int swapIdx = hasExpandedRange ? cmp.getTimeRangeWhereIndex() : -1;
            List<Object> swapParams = hasExpandedRange ? cmp.getExpandedTimeRangeParams() : null;
            if (fillBuckets) {
                TimeBucket spineTb = resolveComparisonSpineTimeBucket(dsl.getTimeBucket(), cmp);
                String filledSql = buildFilledBucketsBody(dsl, ctes, parameters, swapIdx, swapParams, spineTb);
                ctes.add(new CteDef("base", filledSql));
            } else {
                String baseSql = buildCoreSelectSql(dsl, swapIdx, swapParams, parameters);
                ctes.add(new CteDef("base", baseSql));
            }

            String qBucket = quoteIdentifier(dsl.getTimeBucket().getAlias());
            String shiftedBucket = formatBucketShift(
                    "cur." + qBucket, type, dsl.getTimeBucket().getGranularity());
            LinkedHashSet<String> dims = new LinkedHashSet<>();
            if (cmp.getDimensionAliases() != null) {
                for (String d : cmp.getDimensionAliases()) {
                    if (d != null && !d.isBlank()) {
                        dims.add(d.trim());
                    }
                }
            }
            if (fillBuckets && dsl.getSelectColumns() != null) {
                for (SelectColumn col : dsl.getSelectColumns()) {
                    if (col != null && col.getAlias() != null && !col.getAlias().isBlank()
                            && !isMetricColumn(col, dsl.getSelectColumns())) {
                        dims.add(col.getAlias().trim());
                    }
                }
            }
            StringBuilder joinOn = new StringBuilder();
            joinOn.append("prev.").append(qBucket).append(" = ").append(shiftedBucket);
            for (String d : dims) {
                String qd = quoteIdentifier(d);
                joinOn.append(" AND cur.").append(qd).append(" IS NOT DISTINCT FROM prev.").append(qd);
            }

            String prevSource = fillBuckets ? "raw_buckets" : "base";
            StringBuilder body = new StringBuilder();
            body.append("SELECT cur.*, ")
                    .append("prev.").append(qTarget).append(" AS ").append(quoteIdentifier(targetAlias + "_prev")).append(", ")
                    .append("ROUND((cur.").append(qTarget).append(" - prev.").append(qTarget)
                    .append(") * 100.0 / NULLIF(prev.").append(qTarget).append(", 0), 2) AS ")
                    .append(quoteIdentifier(targetAlias + pctSuffix))
                    .append(" FROM base cur LEFT JOIN ").append(prevSource).append(" prev ON ").append(joinOn);

            if (!fillBuckets && cmp.getDisplayBucketBounds() != null && cmp.getDisplayBucketBounds().size() == 2) {
                body.append(" WHERE cur.").append(qBucket).append(" >= ? AND cur.").append(qBucket).append(" < ?");
                parameters.addAll(cmp.getDisplayBucketBounds());
            }
            if (hasWindowRank) {
                String finalBody = wrapWithWindowRank(ctes, body.toString(), dsl, "ranked_base");
                return new TranslatedSql(renderWithCtes(ctes, finalBody), parameters);
            }
            appendOuterOrderAndLimit(body, dsl, "cur", List.of());
            return new TranslatedSql(renderWithCtes(ctes, body.toString()), parameters);
        }

        // Scalar period-over-period comparison via dual CTE (FULL OUTER JOIN + IS NOT DISTINCT FROM
        // so segments that dropped to zero in the current period remain visible)
        String curSql = buildCoreSelectSql(dsl, -1, null, parameters);
        String prevSql = buildCoreSelectSql(
                dsl, cmp.getTimeRangeWhereIndex(), cmp.getPreviousPeriodParams(), parameters);
        ctes.add(new CteDef("current_period", curSql));
        ctes.add(new CteDef("previous_period", prevSql));

        List<String> dims = cmp.getDimensionAliases() == null ? List.of() : cmp.getDimensionAliases();
        String joinOn = dims.isEmpty()
                ? "TRUE"
                : dims.stream()
                .map(d -> "cur." + quoteIdentifier(d) + " IS NOT DISTINCT FROM prev." + quoteIdentifier(d))
                .collect(Collectors.joining(" AND "));

        StringBuilder selectProjection = new StringBuilder();
        if (dsl.getSelectColumns() != null && !dsl.getSelectColumns().isEmpty()) {
            List<String> cols = new ArrayList<>();
            for (SelectColumn col : dsl.getSelectColumns()) {
                if (col == null || col.getAlias() == null || col.getAlias().isBlank()) {
                    continue;
                }
                String alias = col.getAlias();
                String qAlias = quoteIdentifier(alias);
                if (dims.contains(alias)) {
                    cols.add("COALESCE(cur." + qAlias + ", prev." + qAlias + ") AS " + qAlias);
                } else {
                    cols.add("cur." + qAlias + " AS " + qAlias);
                }
            }
            selectProjection.append(String.join(", ", cols));
        } else {
            selectProjection.append("cur.*");
        }

        StringBuilder body = new StringBuilder();
        body.append("SELECT ").append(selectProjection).append(", ")
                .append("prev.").append(qTarget).append(" AS ").append(quoteIdentifier(targetAlias + "_prev")).append(", ")
                .append("ROUND((cur.").append(qTarget).append(" - prev.").append(qTarget)
                .append(") * 100.0 / NULLIF(prev.").append(qTarget).append(", 0), 2) AS ")
                .append(quoteIdentifier(targetAlias + pctSuffix))
                .append(" FROM current_period cur FULL OUTER JOIN previous_period prev ON ").append(joinOn);
        if (hasWindowRank) {
            String finalBody = wrapWithWindowRank(ctes, body.toString(), dsl, "ranked_base");
            return new TranslatedSql(renderWithCtes(ctes, finalBody), parameters);
        }
        appendOuterOrderAndLimit(body, dsl, "cur", dims);
        return new TranslatedSql(renderWithCtes(ctes, body.toString()), parameters);
    }

    private TimeBucket resolveComparisonSpineTimeBucket(TimeBucket tb, EnrichedComparison cmp) {
        if (tb.getRangeStart() != null && tb.getRangeEnd() != null) {
            return tb;
        }
        if (cmp.getDisplayBucketBounds() != null && cmp.getDisplayBucketBounds().size() == 2) {
            TimeBucket copy = new TimeBucket();
            copy.setPhysicalColumn(tb.getPhysicalColumn());
            copy.setGranularity(tb.getGranularity());
            copy.setAlias(tb.getAlias());
            copy.setRangeStart(cmp.getDisplayBucketBounds().get(0));
            copy.setRangeEnd(cmp.getDisplayBucketBounds().get(1));
            return copy;
        }
        return tb;
    }

    private String wrapWithWindowRank(
            List<CteDef> ctes,
            String innerSql,
            EnrichedQueryDSL dsl,
            String baseCteName) {
        EnrichedWindowRank wr = dsl.getWindowRank();
        if (wr == null) {
            return innerSql;
        }
        Integer topN = wr.getTopN();
        if (topN == null || topN <= 0) {
            throw new IllegalArgumentException("windowRank.topN must be a positive integer");
        }
        String rankFunc = (wr.getRankFunction() == null || wr.getRankFunction().isBlank())
                ? "ROW_NUMBER"
                : wr.getRankFunction().trim().toUpperCase(Locale.ROOT);
        if (!SUPPORTED_RANK_FUNCTIONS.contains(rankFunc)) {
            throw new IllegalArgumentException("Unsupported windowRank function: " + wr.getRankFunction());
        }
        if (wr.getOrderBy() == null || wr.getOrderBy().isEmpty()) {
            throw new IllegalArgumentException("windowRank.orderBy must not be empty");
        }
        String rankAlias = (wr.getRankAlias() == null || wr.getRankAlias().isBlank())
                ? "rn"
                : wr.getRankAlias().trim();
        String qRankAlias = quoteIdentifier(rankAlias);

        Map<String, String> exprToAlias = buildExprToAliasMap(dsl);
        ctes.add(new CteDef(baseCteName, innerSql));

        StringBuilder overClause = new StringBuilder();
        if (wr.getPartitionByAliases() != null && !wr.getPartitionByAliases().isEmpty()) {
            String partCols = wr.getPartitionByAliases().stream()
                    .filter(a -> a != null && !a.isBlank())
                    .map(a -> baseCteName + "." + quoteIdentifier(exprToAlias.getOrDefault(a.trim(), a.trim())))
                    .collect(Collectors.joining(", "));
            if (!partCols.isEmpty()) {
                overClause.append("PARTITION BY ").append(partCols).append(" ");
            }
        }
        String overOrder = wr.getOrderBy().stream()
                .map(o -> {
                    String mapped = exprToAlias.getOrDefault(o.getExpression(), o.getExpression());
                    return baseCteName + "." + quoteIdentifier(mapped)
                            + " " + normalizeDirection(o.getDirection());
                })
                .collect(Collectors.joining(", "));
        overClause.append("ORDER BY ").append(overOrder);

        String rankedSql = "SELECT " + baseCteName + ".*, "
                + rankFunc + "() OVER (" + overClause + ") AS " + qRankAlias
                + " FROM " + baseCteName;
        ctes.add(new CteDef("ranked", rankedSql));

        StringBuilder outer = new StringBuilder();
        outer.append("SELECT ranked.* FROM ranked WHERE ranked.")
                .append(qRankAlias).append(" <= ").append(topN);
        appendOuterOrderAndLimit(outer, dsl, "ranked", List.of());
        return outer.toString();
    }

    private String renderWithCtes(List<CteDef> ctes, String bodySql) {
        if (ctes == null || ctes.isEmpty()) {
            return bodySql;
        }
        String ctePrefix = ctes.stream()
                .map(c -> c.name() + " AS (" + c.sql() + ")")
                .collect(Collectors.joining(", "));
        return "WITH " + ctePrefix + " " + bodySql;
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
            TimeBucket tb = dsl.getTimeBucket();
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

    private void appendAliasOrderBy(StringBuilder sql, EnrichedQueryDSL dsl) {
        Map<String, String> exprToAlias = buildExprToAliasMap(dsl);
        String orderClause = dsl.getOrderBy().stream()
                .map(o -> {
                    String mapped = exprToAlias.getOrDefault(o.getExpression(), o.getExpression());
                    return quoteIdentifier(mapped) + " " + normalizeDirection(o.getDirection());
                })
                .collect(Collectors.joining(", "));
        sql.append(" ORDER BY ").append(orderClause);
    }

    private void appendOuterOrderAndLimit(StringBuilder sql, EnrichedQueryDSL dsl, String cteAlias) {
        appendOuterOrderAndLimit(sql, dsl, cteAlias, List.of());
    }

    private void appendOuterOrderAndLimit(
            StringBuilder sql, EnrichedQueryDSL dsl, String cteAlias, List<String> coalescedDims) {
        if (dsl.getOrderBy() != null && !dsl.getOrderBy().isEmpty()) {
            Map<String, String> exprToAlias = buildExprToAliasMap(dsl);
            String orderClause = dsl.getOrderBy().stream()
                    .map(o -> {
                        String mapped = exprToAlias.getOrDefault(o.getExpression(), o.getExpression());
                        String qMapped = quoteIdentifier(mapped);
                        String dir = normalizeDirection(o.getDirection());
                        if (coalescedDims != null && coalescedDims.contains(mapped)) {
                            return "COALESCE(cur." + qMapped + ", prev." + qMapped + ") " + dir;
                        }
                        return cteAlias + "." + qMapped + " " + dir;
                    })
                    .collect(Collectors.joining(", "));
            sql.append(" ORDER BY ").append(orderClause);
        }
        appendLimitOffset(sql, dsl.getLimit(), dsl.getOffset());
    }

    private Map<String, String> buildExprToAliasMap(EnrichedQueryDSL dsl) {
        Map<String, String> exprToAlias = new HashMap<>();
        if (dsl.getSelectColumns() != null) {
            for (SelectColumn col : dsl.getSelectColumns()) {
                if (col != null && col.getExpression() != null && col.getAlias() != null) {
                    exprToAlias.put(col.getExpression(), col.getAlias());
                }
            }
        }
        if (dsl.getTimeBucket() != null
                && dsl.getTimeBucket().getPhysicalColumn() != null
                && dsl.getTimeBucket().getAlias() != null) {
            exprToAlias.putIfAbsent(dsl.getTimeBucket().getPhysicalColumn(), dsl.getTimeBucket().getAlias());
        }
        return exprToAlias;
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

    protected void appendLimitOffset(StringBuilder sql, Integer limit, Integer offset) {
        if (limit != null && limit > 0) {
            sql.append(" LIMIT ").append(limit);
        }
        if (offset != null && offset > 0) {
            sql.append(" OFFSET ").append(offset);
        }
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

    private boolean isMetricColumn(SelectColumn col, List<SelectColumn> allCols) {
        if (col == null) {
            return false;
        }
        if (col.isMetric()) {
            return true;
        }
        boolean anyExplicit = allCols != null && allCols.stream().anyMatch(c -> c != null && c.isMetric());
        if (anyExplicit) {
            return false;
        }
        String expr = col.getExpression();
        if (expr == null) {
            return false;
        }
        String upper = expr.toUpperCase(Locale.ROOT);
        return upper.contains("SUM(") || upper.contains("COUNT(") || upper.contains("AVG(")
                || upper.contains("MIN(") || upper.contains("MAX(");
    }

    protected abstract String quoteIdentifier(String identifier);

    protected abstract String formatTimeBucket(String quotedColumn, String granularity);

    protected abstract String formatBucketShift(String quotedBucketExpr, String comparisonType, String granularity);

    protected abstract String buildCalendarSpineSql(TimeBucket tb, String rawCteName, List<Object> parameters);
}
