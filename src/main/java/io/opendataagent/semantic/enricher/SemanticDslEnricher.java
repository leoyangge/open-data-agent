package io.opendataagent.semantic.enricher;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticComparison;
import io.opendataagent.model.dto.dsl.SemanticFilter;
import io.opendataagent.model.dto.dsl.SemanticHaving;
import io.opendataagent.model.dto.dsl.SemanticOrderBy;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticTimeDimension;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
import io.opendataagent.model.dto.dsl.SemanticWindowRank;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslRelation;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Component
@RequiredArgsConstructor
public class SemanticDslEnricher {

    public static final int MAX_LIMIT = 500;
    private static final int DEFAULT_DETAIL_COLUMNS = 10;
    private static final int MAX_FILTER_NESTING_DEPTH = 8;
    private static final String SAFE_ALIAS_REGEX = "^[a-zA-Z_][a-zA-Z0-9_]*$";
    private static final Pattern AGG_PATTERN = Pattern.compile(
            "\\b(COUNT|SUM|AVG|MAX|MIN|STRING_AGG|ARRAY_AGG|BOOL_AND|BOOL_OR|JSON_AGG|JSONB_AGG)\\s*\\(",
            Pattern.CASE_INSENSITIVE);
    private static final Set<String> PG_FILTERABLE_AGGS = Set.of(
            "COUNT", "SUM", "AVG", "MAX", "MIN",
            "STRING_AGG", "ARRAY_AGG", "BOOL_AND", "BOOL_OR", "JSON_AGG", "JSONB_AGG");
    private static final Pattern COUNT_DISTINCT_PATTERN = Pattern.compile(
            "\\bCOUNT\\s*\\(\\s*DISTINCT\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TABLE_COL_PATTERN = Pattern.compile(
            "\\b([a-zA-Z_][a-zA-Z0-9_]*)\\.([a-zA-Z_][a-zA-Z0-9_]*)\\b");
    private static final Pattern USER_PARAM_PATTERN = Pattern.compile(
            ":user\\.([a-zA-Z_][a-zA-Z0-9_]*)");
    private static final Set<String> STANDARD_AGGS = Set.of(
            "AVG", "SUM", "COUNT", "MAX", "MIN");

    private final IDslMetaDataService metaDataService;

    public EnrichedQueryDSL enrich(SemanticQueryDSL semanticDSL, DslCandidate candidate) {
        return enrich(semanticDSL, candidate, Map.of());
    }

    public EnrichedQueryDSL enrich(SemanticQueryDSL semanticDSL,
                                   DslCandidate candidate,
                                   Map<String, String> userContext) {
        log.info("━━━ DSL Enricher 启动 ━━━");
        if (semanticDSL == null) {
            throw new DataAgentException("语义DSL为空，无法富化");
        }
        DslCandidate safeCandidate = candidate != null ? candidate : new DslCandidate();
        Map<String, String> safeUserCtx = userContext != null ? userContext : Map.of();

        List<String> metricCodes = semanticDSL.resolveMetrics();
        if (metricCodes.size() >= 2) {
            Map<String, List<DslMetric>> metricsByEntity = groupMetricsByEntity(metricCodes, safeCandidate);
            if (metricsByEntity.size() >= 2) {
                return enrichDrillAcross(semanticDSL, metricCodes, metricsByEntity, safeCandidate, safeUserCtx);
            }
        }
        return enrichSingleEntity(semanticDSL, safeCandidate, safeUserCtx);
    }

    private Map<String, List<DslMetric>> groupMetricsByEntity(
            List<String> metricCodes, DslCandidate candidate) {
        Map<String, List<DslMetric>> grouped = new LinkedHashMap<>();
        for (String metricCode : metricCodes) {
            DslMetric metric = findMetric(metricCode, candidate);
            if (metric != null && metric.getEntityCode() != null && !metric.getEntityCode().isBlank()) {
                grouped.computeIfAbsent(metric.getEntityCode().trim(), k -> new ArrayList<>()).add(metric);
            }
        }
        return grouped;
    }

    private EnrichedQueryDSL enrichDrillAcross(
            SemanticQueryDSL semanticDSL,
            List<String> allMetricCodes,
            Map<String, List<DslMetric>> metricsByEntity,
            DslCandidate candidate,
            Map<String, String> userContext) {
        boolean hasDims = semanticDSL.getDimensions() != null && !semanticDSL.getDimensions().isEmpty();
        boolean hasTimeDim = semanticDSL.getTimeDimension() != null;
        if (!hasDims && !hasTimeDim) {
            throw new DataAgentException("跨实体多指标查询" + metricsByEntity.keySet()
                    + "必须指定共享的 dimensions 或 timeDimension");
        }
        if (semanticDSL.getEntity() != null && !semanticDSL.getEntity().isBlank()
                && !metricsByEntity.containsKey(semanticDSL.getEntity().trim())) {
            throw new DataAgentException("DSL中实体[" + semanticDSL.getEntity().trim()
                    + "]不属于跨实体指标集合" + metricsByEntity.keySet());
        }
        if (semanticDSL.getComparison() != null) {
            String cmpType = semanticDSL.getComparison().normalizedType();
            String typeSuffix = (cmpType != null && !cmpType.isBlank()) ? "=" + cmpType : "";
            throw new DataAgentException(
                    "跨实体多事实表查询" + metricsByEntity.keySet()
                            + "暂不支持对比分析(comparison" + typeSuffix
                            + ")，请拆分为单事实表对比查询或移除 comparison 后重试"
                            + " (Drill-across multi-fact queries do not support comparison; "
                            + "please split into single-entity comparison queries or remove comparison)");
        }

        Set<String> allBranchEntities = metricsByEntity.keySet();
        List<EnrichedQueryDSL> branches = new ArrayList<>(metricsByEntity.size());
        Map<String, EnrichedQueryDSL.SelectColumn> metricColsByAlias = new LinkedHashMap<>();
        String sharedDatasource = null;

        for (Map.Entry<String, List<DslMetric>> entry : metricsByEntity.entrySet()) {
            String branchEntity = entry.getKey();
            List<String> branchMetricCodes = entry.getValue().stream()
                    .map(DslMetric::getMetricCode)
                    .toList();

            SemanticQueryDSL branchDsl = new SemanticQueryDSL();
            branchDsl.setEntity(branchEntity);
            branchDsl.setMetrics(branchMetricCodes);
            branchDsl.setDimensions(semanticDSL.getDimensions());
            branchDsl.setTimeDimension(semanticDSL.getTimeDimension());
            branchDsl.setTimeRange(semanticDSL.getTimeRange());
            branchDsl.setFilters(selectFiltersForBranch(semanticDSL.getFilters(), branchEntity, allBranchEntities));
            branchDsl.setPresetFilters(selectPresetFiltersForBranch(
                    semanticDSL.getPresetFilters(), branchEntity, allBranchEntities, candidate));
            branchDsl.setHaving(selectHavingForBranch(semanticDSL.getHaving(), branchEntity, candidate));

            // Fail-closed: any branch failure (missing JOIN, 1:N fan-out, missing RLS) aborts immediately
            EnrichedQueryDSL branchEnriched = enrichSingleEntity(branchDsl, candidate, userContext);
            if (sharedDatasource == null) {
                sharedDatasource = branchEnriched.getDatasourceCode();
            } else if (!sharedDatasource.equals(branchEnriched.getDatasourceCode())) {
                throw new DataAgentException("跨事实表查询涉及不同数据源("
                        + sharedDatasource + " vs " + branchEnriched.getDatasourceCode()
                        + ")，无法在单条SQL中合并，请拆分为独立查询");
            }
            if (branchEnriched.getSelectColumns() != null) {
                for (EnrichedQueryDSL.SelectColumn sc : branchEnriched.getSelectColumns()) {
                    if (sc != null && sc.isMetric() && sc.getAlias() != null) {
                        metricColsByAlias.put(sc.getAlias(), sc);
                    }
                }
            }
            branches.add(branchEnriched);
        }

        EnrichedQueryDSL primaryBranch = branches.get(0);
        EnrichedQueryDSL composite = new EnrichedQueryDSL();
        composite.setDatasourceCode(sharedDatasource);
        composite.setMainEntity(primaryBranch.getMainEntity());
        composite.setMainPhysicalTable(primaryBranch.getMainPhysicalTable());
        composite.setMainPrimaryKey(primaryBranch.getMainPrimaryKey());
        composite.setDetailQuery(false);
        composite.setTimeBucket(primaryBranch.getTimeBucket());
        composite.setDrillAcrossBranches(branches);

        List<String> sharedDimAliases = new ArrayList<>();
        List<EnrichedQueryDSL.SelectColumn> combinedSelectCols = new ArrayList<>();
        if (primaryBranch.getSelectColumns() != null) {
            for (EnrichedQueryDSL.SelectColumn sc : primaryBranch.getSelectColumns()) {
                if (sc != null && !sc.isMetric() && sc.getAlias() != null) {
                    sharedDimAliases.add(sc.getAlias());
                    EnrichedQueryDSL.SelectColumn dimCol = new EnrichedQueryDSL.SelectColumn();
                    dimCol.setExpression(sc.getAlias());
                    dimCol.setAlias(sc.getAlias());
                    dimCol.setMetric(false);
                    combinedSelectCols.add(dimCol);
                }
            }
        }
        for (String metricCode : allMetricCodes) {
            EnrichedQueryDSL.SelectColumn mCol = metricColsByAlias.get(metricCode);
            if (mCol != null) {
                EnrichedQueryDSL.SelectColumn outCol = new EnrichedQueryDSL.SelectColumn();
                outCol.setExpression(mCol.getAlias());
                outCol.setAlias(mCol.getAlias());
                outCol.setMetric(true);
                combinedSelectCols.add(outCol);
            }
        }
        composite.setDrillAcrossSharedDimensionAliases(sharedDimAliases);
        composite.setSelectColumns(combinedSelectCols);
        composite.setJoins(List.of());
        composite.setWhereConditions(List.of());
        composite.setGroupBy(List.of());
        composite.setHavingConditions(List.of());
        composite.setLimit(resolveLimit(semanticDSL));
        composite.setOffset(resolveOffset(semanticDSL));

        if (Boolean.TRUE.equals(semanticDSL.getFillMissingBuckets())) {
            if (composite.getTimeBucket() == null) {
                throw new DataAgentException("fillMissingBuckets=true 必须配合 timeDimension 使用");
            }
            composite.setFillMissingBuckets(true);
        }

        List<EnrichedQueryDSL.OrderByColumn> outerOrders = enrichDrillAcrossOrderBy(
                semanticDSL.getOrderBy(), combinedSelectCols,
                semanticDSL.getTimeDimension(), composite.getTimeBucket());
        composite.setOrderBy(outerOrders);

        composite.setWindowRank(enrichWindowRank(
                semanticDSL.getWindowRank(), semanticDSL, combinedSelectCols, composite.getTimeBucket()));

        log.info("━━━ DSL Enricher Drill-Across 完成: branches={}, sharedDims={}, metrics={} ━━━",
                branches.size(), sharedDimAliases.size(), metricColsByAlias.size());
        return composite;
    }

    private List<SemanticFilter> selectFiltersForBranch(
            List<SemanticFilter> filters, String branchEntity, Set<String> allBranchEntities) {
        if (filters == null || filters.isEmpty()) {
            return null;
        }
        List<SemanticFilter> selected = new ArrayList<>();
        for (SemanticFilter f : filters) {
            if (f == null) {
                continue;
            }
            if (!f.isGroup()) {
                String explicitOwner = extractExplicitEntityPrefix(f.resolveTargetCode());
                if (explicitOwner != null && allBranchEntities.contains(explicitOwner)
                        && !explicitOwner.equals(branchEntity)) {
                    continue;
                }
            }
            selected.add(f);
        }
        return selected;
    }

    private String extractExplicitEntityPrefix(String targetCode) {
        if (targetCode == null) {
            return null;
        }
        int dot = targetCode.indexOf('.');
        return (dot > 0 && dot < targetCode.length() - 1) ? targetCode.substring(0, dot).trim() : null;
    }

    private List<String> selectPresetFiltersForBranch(
            List<String> presetCodes, String branchEntity, Set<String> allBranchEntities, DslCandidate candidate) {
        if (presetCodes == null || presetCodes.isEmpty()) {
            return null;
        }
        List<String> selected = new ArrayList<>();
        for (String code : presetCodes) {
            if (code == null || code.isBlank()) {
                continue;
            }
            DslFilter filter = findNamedFilter(code.trim(), candidate);
            if (filter != null && filter.getEntityCode() != null && !filter.getEntityCode().isBlank()
                    && allBranchEntities.contains(filter.getEntityCode().trim())
                    && !branchEntity.equals(filter.getEntityCode().trim())) {
                continue;
            }
            selected.add(code.trim());
        }
        return selected;
    }

    private List<SemanticHaving> selectHavingForBranch(
            List<SemanticHaving> havings, String branchEntity, DslCandidate candidate) {
        if (havings == null || havings.isEmpty()) {
            return null;
        }
        List<SemanticHaving> selected = new ArrayList<>();
        for (SemanticHaving h : havings) {
            if (h == null || h.getMetric() == null || h.getMetric().isBlank()) {
                continue;
            }
            DslMetric metric = findMetric(h.getMetric().trim(), candidate);
            if (metric != null && branchEntity.equals(metric.getEntityCode())) {
                selected.add(h);
            }
        }
        return selected;
    }

    private List<EnrichedQueryDSL.OrderByColumn> enrichDrillAcrossOrderBy(
            List<SemanticOrderBy> orderBys,
            List<EnrichedQueryDSL.SelectColumn> combinedSelectCols,
            SemanticTimeDimension timeDimension,
            EnrichedQueryDSL.TimeBucket timeBucket) {
        if (orderBys == null || orderBys.isEmpty()) {
            return List.of();
        }
        List<EnrichedQueryDSL.OrderByColumn> result = new ArrayList<>();
        for (SemanticOrderBy order : orderBys) {
            if (order == null || order.getField() == null || order.getField().isBlank()) {
                continue;
            }
            String alias = resolveOutputAlias(order.getField().trim(), combinedSelectCols, timeDimension, timeBucket);
            if (alias == null) {
                throw new DataAgentException("跨实体查询 ORDER BY 字段不在输出列中: " + order.getField());
            }
            EnrichedQueryDSL.OrderByColumn col = new EnrichedQueryDSL.OrderByColumn();
            col.setExpression(alias);
            col.setDirection("ASC".equalsIgnoreCase(
                    order.getDirection() == null ? "" : order.getDirection().trim()) ? "ASC" : "DESC");
            result.add(col);
        }
        return result;
    }

    private EnrichedQueryDSL enrichSingleEntity(SemanticQueryDSL semanticDSL,
                                                DslCandidate safeCandidate,
                                                Map<String, String> safeUserCtx) {
        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setLimit(resolveLimit(semanticDSL));
        enriched.setOffset(resolveOffset(semanticDSL));

        List<String> metricCodes = semanticDSL.resolveMetrics();
        DslEntity mainEntity = resolveMainEntity(semanticDSL, metricCodes, safeCandidate);
        if (mainEntity == null) {
            throw new DataAgentException("未找到主实体，无法富化DSL");
        }

        enriched.setDatasourceCode(mainEntity.resolvedDatasourceCode());
        enriched.setMainEntity(mainEntity.getEntityCode());
        enriched.setMainPhysicalTable(mainEntity.getPhysicalTable());
        enriched.setMainPrimaryKey(mainEntity.getPrimaryKey());

        List<EnrichedQueryDSL.SelectColumn> selectColumns = new ArrayList<>();
        List<EnrichedQueryDSL.EnrichedJoin> joins = new ArrayList<>();
        List<EnrichedQueryDSL.WhereColumn> whereConditions = new ArrayList<>();
        List<String> groupBy = new ArrayList<>();
        Set<String> joinedEntities = new LinkedHashSet<>();
        joinedEntities.add(mainEntity.getEntityCode());
        Map<String, String> entityTableAliases = new HashMap<>();

        List<DslMetric> selectedMetrics = new ArrayList<>();
        Set<String> unrewritableMetricFilters = new LinkedHashSet<>();
        boolean hasUnfilteredMetric = false;
        for (String metricCode : metricCodes) {
            DslMetric metric = findMetric(metricCode, safeCandidate);
            if (metric != null) {
                selectedMetrics.add(metric);
                MetricBuildResult built = buildMetricExpressionWithFilter(metric);
                if (built.whereFallbackFilter() != null) {
                    unrewritableMetricFilters.add(built.whereFallbackFilter());
                } else if (metric.getFilterExpression() == null || metric.getFilterExpression().isBlank()) {
                    hasUnfilteredMetric = true;
                }
                EnrichedQueryDSL.SelectColumn col = new EnrichedQueryDSL.SelectColumn();
                col.setExpression(built.expression());
                col.setAlias(metric.getMetricCode());
                col.setMetric(true);
                selectColumns.add(col);
            }
        }
        if (!unrewritableMetricFilters.isEmpty()) {
            if (unrewritableMetricFilters.size() > 1 || hasUnfilteredMetric) {
                throw new DataAgentException("多指标存在冲突的复杂过滤口径，无法合并为单条SQL，请拆分为单独查询");
            }
            for (String mf : unrewritableMetricFilters) {
                EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
                where.setExpression("(" + mf + ")");
                where.setSystemFilter(false);
                whereConditions.add(where);
            }
        }

        boolean isAggregateQuery = !selectedMetrics.isEmpty();
        enriched.setDetailQuery(!isAggregateQuery);
        boolean fanOutSensitive = selectedMetrics.stream()
                .anyMatch(this::isFanOutSensitiveMetric);

        for (DslMetric metric : selectedMetrics) {
            ensureMetricDependencyJoins(metric, mainEntity, safeCandidate,
                    joins, joinedEntities, entityTableAliases, fanOutSensitive);
        }

        if (semanticDSL.getDimensions() != null) {
            for (String dimCode : semanticDSL.getDimensions()) {
                DslDimension dim = findDimension(dimCode, safeCandidate);
                if (dim == null) {
                    continue;
                }
                ensureJoinsForEntity(dim.getEntityCode(), mainEntity, safeCandidate,
                        joins, joinedEntities, entityTableAliases, fanOutSensitive);
                String qualifiedCol = qualifyDimensionColumn(dim, safeCandidate, entityTableAliases);
                EnrichedQueryDSL.SelectColumn col = new EnrichedQueryDSL.SelectColumn();
                col.setExpression(qualifiedCol);
                col.setAlias(dim.getDimensionCode());
                selectColumns.add(col);
                if (isAggregateQuery) {
                    groupBy.add(qualifiedCol);
                }
            }
        }

        Map<String, List<DslAttribute>> attributeCache = new HashMap<>();
        EnrichedQueryDSL.TimeBucket timeBucket = enrichTimeBucket(
                semanticDSL.getTimeDimension(), mainEntity, safeCandidate,
                joins, joinedEntities, entityTableAliases, attributeCache, fanOutSensitive);
        enriched.setTimeBucket(timeBucket);

        if (semanticDSL.getAttributes() != null) {
            for (String attrCode : semanticDSL.getAttributes()) {
                if (attrCode == null || attrCode.isBlank()) {
                    continue;
                }
                DslAttribute attr = findAttribute(
                        attrCode.trim(), mainEntity.getEntityCode(),
                        joinedEntities, safeCandidate, attributeCache);
                if (attr == null) {
                    log.warn("查询属性不存在，跳过: {}", attrCode);
                    continue;
                }
                ensureJoinsForEntity(attr.getEntityCode(), mainEntity, safeCandidate,
                        joins, joinedEntities, entityTableAliases, fanOutSensitive);
                String qualifiedCol = qualifyAttributeColumn(attr, mainEntity, safeCandidate, entityTableAliases);
                EnrichedQueryDSL.SelectColumn col = new EnrichedQueryDSL.SelectColumn();
                col.setExpression(qualifiedCol);
                col.setAlias(attr.getAttributeCode());
                selectColumns.add(col);
                if (isAggregateQuery) {
                    groupBy.add(qualifiedCol);
                }
            }
        }

        if (!isAggregateQuery && selectColumns.isEmpty() && timeBucket == null) {
            appendDefaultDetailColumns(
                    mainEntity, safeCandidate, attributeCache, selectColumns, entityTableAliases);
        }
        enriched.setGroupBy(groupBy);

        enrichFilters(semanticDSL, mainEntity, safeCandidate, joins,
                joinedEntities, entityTableAliases, whereConditions, attributeCache, fanOutSensitive);

        TimeRangeEnrichResult timeRangeResult = enrichTimeRange(
                semanticDSL.getTimeRange(), mainEntity, safeCandidate,
                joins, joinedEntities, entityTableAliases, whereConditions, attributeCache, fanOutSensitive);

        if (timeBucket != null && timeRangeResult != null) {
            timeBucket.setRangeStart(timeRangeResult.rangeStartParam());
            timeBucket.setRangeEnd(timeRangeResult.rangeEndParam());
        }

        if (Boolean.TRUE.equals(semanticDSL.getFillMissingBuckets())) {
            if (timeBucket == null) {
                throw new DataAgentException("fillMissingBuckets=true 必须配合 timeDimension 使用");
            }
            enriched.setFillMissingBuckets(true);
        }

        enrichPresetFilters(semanticDSL.getPresetFilters(), mainEntity, safeCandidate,
                joins, joinedEntities, entityTableAliases, whereConditions, fanOutSensitive);

        List<EnrichedQueryDSL.WhereColumn> havingConditions =
                enrichHaving(semanticDSL.getHaving(), mainEntity, safeCandidate,
                        joins, joinedEntities, entityTableAliases, fanOutSensitive);
        enriched.setHavingConditions(havingConditions);

        List<EnrichedQueryDSL.OrderByColumn> orderByColumns = enrichOrderBy(
                semanticDSL.getOrderBy(), metricCodes, isAggregateQuery,
                groupBy, semanticDSL.getTimeDimension(), timeBucket,
                mainEntity, safeCandidate, joins, joinedEntities, entityTableAliases, attributeCache, fanOutSensitive);
        enriched.setOrderBy(orderByColumns);

        appendSystemFiltersForJoinedEntities(
                joinedEntities, entityTableAliases, safeCandidate, whereConditions);

        appendRowPermissionFiltersForJoinedEntities(
                joinedEntities, entityTableAliases, safeCandidate, safeUserCtx, whereConditions);

        enriched.setComparison(enrichComparison(
                semanticDSL.getComparison(), metricCodes, semanticDSL.getDimensions(),
                timeBucket, timeRangeResult));

        enriched.setWindowRank(enrichWindowRank(
                semanticDSL.getWindowRank(), semanticDSL, selectColumns, timeBucket));

        enriched.setSelectColumns(selectColumns);
        enriched.setJoins(joins);
        enriched.setWhereConditions(whereConditions);

        log.info("━━━ DSL Enricher 完成: selectCols={}, joins={}, wheres={}, having={}, orderBy={} ━━━",
                selectColumns.size(), joins.size(), whereConditions.size(),
                havingConditions.size(), orderByColumns.size());
        return enriched;
    }

    private record TimeRangeEnrichResult(
            String physicalColumn,
            String preset,
            SemanticTimeRange.DateBounds bounds,
            Object rangeStartParam,
            Object rangeEndParam,
            int whereIndex) {
    }

    private TimeRangeEnrichResult enrichTimeRange(
            SemanticTimeRange timeRange,
            DslEntity mainEntity,
            DslCandidate candidate,
            List<EnrichedQueryDSL.EnrichedJoin> joins,
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            List<EnrichedQueryDSL.WhereColumn> whereConditions,
            Map<String, List<DslAttribute>> attributeCache,
            boolean fanOutSensitive) {
        if (timeRange == null) {
            return null;
        }
        String preset = timeRange.normalizedPreset();
        SemanticTimeRange.DateBounds bounds;
        try {
            bounds = timeRange.resolveBounds();
        } catch (Exception e) {
            throw new DataAgentException("时间范围解析失败: " + e.getMessage(), e);
        }

        String qualifiedCol;
        String columnDataType = null;
        if (timeRange.getField() == null || timeRange.getField().isBlank()) {
            if (mainEntity.getDefaultTimeColumn() == null || mainEntity.getDefaultTimeColumn().isBlank()) {
                throw new DataAgentException("timeRange.field 为空且主实体未配置 default_time_column");
            }
            String defCol = mainEntity.getDefaultTimeColumn().trim();
            qualifiedCol = defCol.contains(".") ? defCol : mainEntity.getPhysicalTable() + "." + defCol;
            String bareCol = defCol.contains(".") ? defCol.substring(defCol.lastIndexOf('.') + 1) : defCol;
            DslAttribute matchedAttr = findAttribute(bareCol, mainEntity.getEntityCode(), joinedEntities, candidate, attributeCache);
            if (matchedAttr != null) {
                columnDataType = matchedAttr.getDataType();
            }
        } else {
            String field = timeRange.getField().trim();
            DslDimension dim = field.contains(".") ? null : findDimension(field, candidate);
            if (dim != null) {
                ensureJoinsForEntity(dim.getEntityCode(), mainEntity, candidate,
                        joins, joinedEntities, entityTableAliases, fanOutSensitive);
                qualifiedCol = qualifyDimensionColumn(dim, candidate, entityTableAliases);
            } else {
                DslAttribute attr = findAttribute(
                        field, mainEntity.getEntityCode(), joinedEntities, candidate, attributeCache);
                if (attr == null) {
                    throw new DataAgentException("timeRange.field 不存在: " + field);
                }
                ensureJoinsForEntity(attr.getEntityCode(), mainEntity, candidate,
                        joins, joinedEntities, entityTableAliases, fanOutSensitive);
                qualifiedCol = qualifyAttributeColumn(attr, mainEntity, candidate, entityTableAliases);
                columnDataType = attr.getDataType();
            }
        }

        Object startParam;
        Object endParam;
        if (timeRange.isHourlyPreset() && isTimestampDataType(columnDataType)) {
            SemanticTimeRange.TimestampBounds tsBounds = timeRange.resolveTimestampBounds();
            startParam = tsBounds.startInclusive();
            endParam = tsBounds.endExclusive();
        } else {
            startParam = java.sql.Date.valueOf(bounds.startInclusive());
            endParam = java.sql.Date.valueOf(bounds.endExclusive());
        }

        int idx = whereConditions.size();
        EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
        where.setExpression(qualifiedCol + " >= ? AND " + qualifiedCol + " < ?");
        where.setParameters(List.of(startParam, endParam));
        where.setSystemFilter(false);
        whereConditions.add(where);
        return new TimeRangeEnrichResult(qualifiedCol, preset, bounds, startParam, endParam, idx);
    }

    private static boolean isTimestampDataType(String dataType) {
        if (dataType == null || dataType.isBlank()) {
            return false;
        }
        String lower = dataType.trim().toLowerCase(Locale.ROOT);
        return lower.contains("timestamp") || lower.contains("datetime");
    }

    private EnrichedQueryDSL.EnrichedComparison enrichComparison(
            SemanticComparison comparison,
            List<String> metricCodes,
            List<String> dimensions,
            EnrichedQueryDSL.TimeBucket timeBucket,
            TimeRangeEnrichResult timeRangeResult) {
        if (comparison == null) {
            return null;
        }
        String type = comparison.normalizedType();
        if (type == null || !SemanticComparison.SUPPORTED_TYPES.contains(type)) {
            throw new DataAgentException("不支持的对比类型: " + comparison.getType());
        }
        if (metricCodes == null || metricCodes.isEmpty()) {
            throw new DataAgentException("comparison 需要至少一个聚合指标");
        }
        String targetMetric = (comparison.getTargetMetric() != null && !comparison.getTargetMetric().isBlank())
                ? comparison.getTargetMetric().trim()
                : metricCodes.get(0);
        if (!metricCodes.contains(targetMetric)) {
            throw new DataAgentException("comparison.targetMetric 必须是已选指标之一: " + targetMetric);
        }

        EnrichedQueryDSL.EnrichedComparison enrichedCmp = new EnrichedQueryDSL.EnrichedComparison();
        enrichedCmp.setType(type);
        enrichedCmp.setTargetMetricAlias(targetMetric);
        enrichedCmp.setDimensionAliases(dimensions == null ? List.of() : List.copyOf(dimensions));

        if ("MOM".equals(type) || "YOY".equals(type)) {
            if (timeBucket == null) {
                if (timeRangeResult == null) {
                    throw new DataAgentException("comparison(" + type + ") 需要配合 timeDimension 或 timeRange 使用");
                }
                SemanticTimeRange.DateBounds prevBounds =
                        timeRangeResult.bounds().shiftPrevious(timeRangeResult.preset(), type);
                enrichedCmp.setTimeRangeColumn(timeRangeResult.physicalColumn());
                enrichedCmp.setTimeRangeWhereIndex(timeRangeResult.whereIndex());
                enrichedCmp.setPreviousPeriodParams(List.of(
                        java.sql.Date.valueOf(prevBounds.startInclusive()),
                        java.sql.Date.valueOf(prevBounds.endExclusive())));
            } else if (timeRangeResult != null) {
                // Pre-expand the inner base CTE time window backward by one comparison interval
                // so the earliest displayed bucket does not lose its previous-period baseline.
                java.time.LocalDate expandedStart = timeRangeResult.bounds()
                        .expandStartForComparison(type, timeBucket.getGranularity());
                java.time.LocalDate displayStart = SemanticTimeRange.DateBounds.truncateToGranularity(
                        timeRangeResult.bounds().startInclusive(), timeBucket.getGranularity());
                enrichedCmp.setTimeRangeColumn(timeRangeResult.physicalColumn());
                enrichedCmp.setTimeRangeWhereIndex(timeRangeResult.whereIndex());
                enrichedCmp.setExpandedTimeRangeParams(List.of(
                        java.sql.Date.valueOf(expandedStart),
                        java.sql.Date.valueOf(timeRangeResult.bounds().endExclusive())));
                enrichedCmp.setDisplayBucketBounds(List.of(
                        java.sql.Date.valueOf(displayStart),
                        java.sql.Date.valueOf(timeRangeResult.bounds().endExclusive())));
            }
        }
        return enrichedCmp;
    }

    private int resolveLimit(SemanticQueryDSL dsl) {
        if (dsl.getLimit() != null && dsl.getLimit() > 0) {
            return Math.min(dsl.getLimit(), MAX_LIMIT);
        }
        return MAX_LIMIT;
    }

    private Integer resolveOffset(SemanticQueryDSL dsl) {
        if (dsl.getOffset() == null) {
            return null;
        }
        if (dsl.getOffset() < 0) {
            throw new DataAgentException("offset 不能小于 0");
        }
        return dsl.getOffset();
    }

    private EnrichedQueryDSL.EnrichedWindowRank enrichWindowRank(
            SemanticWindowRank wr,
            SemanticQueryDSL semanticDSL,
            List<EnrichedQueryDSL.SelectColumn> selectColumns,
            EnrichedQueryDSL.TimeBucket timeBucket) {
        if (wr == null) {
            return null;
        }
        String fn = wr.resolvedRankFunction();
        if (!SemanticWindowRank.SUPPORTED_RANK_FUNCTIONS.contains(fn)) {
            throw new DataAgentException("不支持的窗口排名函数: " + wr.getRankFunction());
        }
        String rankAlias = wr.resolvedRankAlias();
        if (!rankAlias.matches(SAFE_ALIAS_REGEX)) {
            throw new DataAgentException("windowRank.rankAlias 非法标识符: " + rankAlias);
        }
        if (wr.getTopN() == null || wr.getTopN() <= 0) {
            throw new DataAgentException("windowRank.topN 必须大于 0");
        }
        if (wr.getOrderBy() == null || wr.getOrderBy().isEmpty()) {
            throw new DataAgentException("windowRank.orderBy 不能为空");
        }

        List<String> partitionAliases = new ArrayList<>();
        if (wr.getPartitionBy() != null) {
            for (String p : wr.getPartitionBy()) {
                if (p == null || p.isBlank()) {
                    continue;
                }
                String resolved = resolveOutputAlias(
                        p.trim(), selectColumns, semanticDSL.getTimeDimension(), timeBucket);
                if (resolved == null) {
                    throw new DataAgentException("windowRank.partitionBy 字段不在查询输出列中: " + p);
                }
                partitionAliases.add(resolved);
            }
        }

        List<EnrichedQueryDSL.OrderByColumn> rankOrders = new ArrayList<>();
        for (SemanticOrderBy o : wr.getOrderBy()) {
            if (o == null || o.getField() == null || o.getField().isBlank()) {
                continue;
            }
            String resolved = resolveOutputAlias(
                    o.getField().trim(), selectColumns, semanticDSL.getTimeDimension(), timeBucket);
            if (resolved == null) {
                throw new DataAgentException("windowRank.orderBy 字段不在查询输出列中: " + o.getField());
            }
            EnrichedQueryDSL.OrderByColumn col = new EnrichedQueryDSL.OrderByColumn();
            col.setExpression(resolved);
            col.setDirection("ASC".equalsIgnoreCase(
                    o.getDirection() == null ? "" : o.getDirection().trim()) ? "ASC" : "DESC");
            rankOrders.add(col);
        }
        if (rankOrders.isEmpty()) {
            throw new DataAgentException("windowRank.orderBy 不能为空");
        }

        EnrichedQueryDSL.EnrichedWindowRank enrichedWr = new EnrichedQueryDSL.EnrichedWindowRank();
        enrichedWr.setPartitionByAliases(partitionAliases);
        enrichedWr.setOrderBy(rankOrders);
        enrichedWr.setTopN(Math.min(wr.getTopN(), MAX_LIMIT));
        enrichedWr.setRankFunction(fn);
        enrichedWr.setRankAlias(rankAlias);
        return enrichedWr;
    }

    private String resolveOutputAlias(
            String fieldRef,
            List<EnrichedQueryDSL.SelectColumn> selectColumns,
            SemanticTimeDimension timeDimension,
            EnrichedQueryDSL.TimeBucket timeBucket) {
        if (fieldRef == null || fieldRef.isBlank()) {
            return null;
        }
        if (timeBucket != null) {
            if (fieldRef.equals(timeBucket.getAlias())
                    || (timeDimension != null && fieldRef.equals(timeDimension.getField()))) {
                return timeBucket.getAlias();
            }
        }
        String bare = stripTablePrefix(fieldRef);
        if (selectColumns != null) {
            for (EnrichedQueryDSL.SelectColumn col : selectColumns) {
                if (col == null || col.getAlias() == null) {
                    continue;
                }
                if (fieldRef.equals(col.getAlias()) || bare.equals(col.getAlias())) {
                    return col.getAlias();
                }
            }
        }
        return null;
    }

    private void appendDefaultDetailColumns(
            DslEntity mainEntity,
            DslCandidate candidate,
            Map<String, List<DslAttribute>> attributeCache,
            List<EnrichedQueryDSL.SelectColumn> selectColumns,
            Map<String, String> entityTableAliases) {
        List<DslAttribute> attrs = loadEntityAttributes(
                mainEntity.getEntityCode(), candidate, attributeCache);
        int count = 0;
        for (DslAttribute attr : attrs) {
            if (attr == null || Boolean.FALSE.equals(attr.getIsQueryable())) {
                continue;
            }
            if (attr.getPhysicalColumn() == null || attr.getPhysicalColumn().isBlank()) {
                continue;
            }
            EnrichedQueryDSL.SelectColumn col = new EnrichedQueryDSL.SelectColumn();
            col.setExpression(qualifyAttributeColumn(attr, mainEntity, candidate, entityTableAliases));
            col.setAlias(attr.getAttributeCode());
            selectColumns.add(col);
            count++;
            if (count >= DEFAULT_DETAIL_COLUMNS) {
                break;
            }
        }
    }

    private void enrichFilters(
            SemanticQueryDSL semanticDSL,
            DslEntity mainEntity,
            DslCandidate candidate,
            List<EnrichedQueryDSL.EnrichedJoin> joins,
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            List<EnrichedQueryDSL.WhereColumn> whereConditions,
            Map<String, List<DslAttribute>> attributeCache,
            boolean fanOutSensitive) {
        if (semanticDSL.getFilters() == null || semanticDSL.getFilters().isEmpty()) {
            return;
        }
        Map<String, List<SemanticFilter>> eqGrouped = new LinkedHashMap<>();
        List<SemanticFilter> otherFilters = new ArrayList<>();

        for (SemanticFilter filter : semanticDSL.getFilters()) {
            if (filter == null) {
                continue;
            }
            if (filter.isGroup()) {
                otherFilters.add(filter);
            } else if ("EQ".equals(filter.resolvedOperator())) {
                String key = (filter.isAttributeFilter() ? "attr:" : "dim:")
                        + filter.resolveTargetCode();
                eqGrouped.computeIfAbsent(key, k -> new ArrayList<>()).add(filter);
            } else {
                otherFilters.add(filter);
            }
        }

        for (List<SemanticFilter> filters : eqGrouped.values()) {
            SemanticFilter sample = filters.get(0);
            FilterTarget target = resolveFilterTarget(
                    sample, mainEntity, joinedEntities, candidate, attributeCache);
            if (target == null) {
                continue;
            }
            ensureJoinsForEntity(target.entityCode(), mainEntity, candidate,
                    joins, joinedEntities, entityTableAliases, fanOutSensitive);
            String qualifiedCol = qualifyFilterTarget(target, mainEntity, candidate, entityTableAliases);

            List<Object> params = new ArrayList<>();
            for (SemanticFilter filter : filters) {
                String rawVal = filter.getValue();
                String physicalVal = target.isDimension()
                        ? resolvePhysicalValue(target.code(), rawVal, candidate)
                        : rawVal;
                params.add(SqlParameterCoercer.coerce(physicalVal, target.dataType()));
            }
            EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
            if (params.size() == 1) {
                where.setExpression(qualifiedCol + " = ?");
            } else {
                String placeholders = String.join(", ",
                        Collections.nCopies(params.size(), "?"));
                where.setExpression(qualifiedCol + " IN (" + placeholders + ")");
            }
            where.setParameters(params);
            where.setSystemFilter(false);
            whereConditions.add(where);
        }

        for (SemanticFilter filter : otherFilters) {
            EnrichedQueryDSL.WhereColumn where = filter.isGroup()
                    ? enrichFilterGroup(filter, mainEntity, candidate, joins,
                    joinedEntities, entityTableAliases, attributeCache, fanOutSensitive, 0)
                    : enrichSingleLeafFilter(filter, mainEntity, candidate, joins,
                    joinedEntities, entityTableAliases, attributeCache, fanOutSensitive);
            if (where != null) {
                whereConditions.add(where);
            }
        }
    }

    private EnrichedQueryDSL.WhereColumn enrichFilterGroup(
            SemanticFilter group,
            DslEntity mainEntity,
            DslCandidate candidate,
            List<EnrichedQueryDSL.EnrichedJoin> joins,
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            Map<String, List<DslAttribute>> attributeCache,
            boolean fanOutSensitive,
            int depth) {
        if (depth > MAX_FILTER_NESTING_DEPTH) {
            throw new DataAgentException("过滤条件嵌套层级过深（最多支持 " + MAX_FILTER_NESTING_DEPTH + " 层）");
        }
        String logic = group.resolvedLogic();
        if (!SemanticFilter.VALID_LOGICS.contains(logic)) {
            throw new DataAgentException("不支持的逻辑组合符: " + group.getLogic());
        }
        List<String> childExprs = new ArrayList<>();
        List<Object> childParams = new ArrayList<>();
        for (SemanticFilter child : group.getChildren()) {
            if (child == null) {
                continue;
            }
            EnrichedQueryDSL.WhereColumn compiled = child.isGroup()
                    ? enrichFilterGroup(child, mainEntity, candidate, joins,
                    joinedEntities, entityTableAliases, attributeCache, fanOutSensitive, depth + 1)
                    : enrichSingleLeafFilter(child, mainEntity, candidate, joins,
                    joinedEntities, entityTableAliases, attributeCache, fanOutSensitive);
            if (compiled == null || compiled.getExpression() == null || compiled.getExpression().isBlank()) {
                continue;
            }
            childExprs.add(compiled.getExpression());
            if (compiled.getParameters() != null && !compiled.getParameters().isEmpty()) {
                childParams.addAll(compiled.getParameters());
            }
        }
        if (childExprs.isEmpty()) {
            return null;
        }
        EnrichedQueryDSL.WhereColumn combined = new EnrichedQueryDSL.WhereColumn();
        combined.setExpression("(" + String.join(" " + logic + " ", childExprs) + ")");
        combined.setParameters(childParams.isEmpty() ? null : childParams);
        combined.setSystemFilter(false);
        return combined;
    }

    private EnrichedQueryDSL.WhereColumn enrichSingleLeafFilter(
            SemanticFilter filter,
            DslEntity mainEntity,
            DslCandidate candidate,
            List<EnrichedQueryDSL.EnrichedJoin> joins,
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            Map<String, List<DslAttribute>> attributeCache,
            boolean fanOutSensitive) {
        FilterTarget target = resolveFilterTarget(
                filter, mainEntity, joinedEntities, candidate, attributeCache);
        if (target == null) {
            return null;
        }
        ensureJoinsForEntity(target.entityCode(), mainEntity, candidate,
                joins, joinedEntities, entityTableAliases, fanOutSensitive);
        String qualifiedCol = qualifyFilterTarget(target, mainEntity, candidate, entityTableAliases);
        if ("EQ".equals(filter.resolvedOperator())) {
            String rawVal = filter.getValue();
            String physicalVal = target.isDimension()
                    ? resolvePhysicalValue(target.code(), rawVal, candidate)
                    : rawVal;
            EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
            where.setExpression(qualifiedCol + " = ?");
            where.setParameters(List.of(SqlParameterCoercer.coerce(physicalVal, target.dataType())));
            where.setSystemFilter(false);
            return where;
        }
        return buildNonEqWhere(filter, target, qualifiedCol, candidate);
    }

    private EnrichedQueryDSL.WhereColumn buildNonEqWhere(
            SemanticFilter filter, FilterTarget target, String col, DslCandidate candidate) {
        String op = filter.resolvedOperator();
        EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
        where.setSystemFilter(false);

        switch (op) {
            case "IS_NULL" -> where.setExpression(col + " IS NULL");
            case "IS_NOT_NULL" -> where.setExpression(col + " IS NOT NULL");
            case "NE", "GT", "GTE", "LT", "LTE" -> {
                String sqlOp = toSqlComparisonOp(op);
                String rawVal = filter.getValue();
                String physicalVal = (target.isDimension() && "NE".equals(op))
                        ? resolvePhysicalValue(target.code(), rawVal, candidate)
                        : rawVal;
                where.setExpression(col + " " + sqlOp + " ?");
                where.setParameters(List.of(
                        SqlParameterCoercer.coerce(physicalVal, target.dataType())));
            }
            case "IN", "NOT_IN" -> {
                List<String> rawVals = collectMultiValues(filter);
                if (rawVals.isEmpty()) {
                    return null;
                }
                List<Object> params = new ArrayList<>(rawVals.size());
                for (String raw : rawVals) {
                    String physicalVal = target.isDimension()
                            ? resolvePhysicalValue(target.code(), raw, candidate)
                            : raw;
                    params.add(SqlParameterCoercer.coerce(physicalVal, target.dataType()));
                }
                String placeholders = String.join(", ",
                        Collections.nCopies(params.size(), "?"));
                String sqlKeyword = "NOT_IN".equals(op) ? "NOT IN" : "IN";
                where.setExpression(col + " " + sqlKeyword + " (" + placeholders + ")");
                where.setParameters(params);
            }
            case "BETWEEN" -> {
                List<String> rawVals = filter.getValues();
                if (rawVals == null || rawVals.size() != 2) {
                    return null;
                }
                where.setExpression(col + " BETWEEN ? AND ?");
                where.setParameters(List.of(
                        SqlParameterCoercer.coerce(rawVals.get(0), target.dataType()),
                        SqlParameterCoercer.coerce(rawVals.get(1), target.dataType())));
            }
            case "LIKE" -> {
                String raw = filter.getValue() == null ? "" : filter.getValue().trim();
                if (raw.contains("%")) {
                    where.setExpression(col + " LIKE ?");
                    where.setParameters(List.of(raw));
                } else if (raw.contains("_") || raw.contains("\\")) {
                    String escaped = raw.replace("\\", "\\\\").replace("_", "\\_");
                    where.setExpression(col + " LIKE ? ESCAPE '\\'");
                    where.setParameters(List.of("%" + escaped + "%"));
                } else {
                    where.setExpression(col + " LIKE ?");
                    where.setParameters(List.of("%" + raw + "%"));
                }
            }
            default -> {
                log.warn("忽略不支持的过滤操作符: {}", op);
                return null;
            }
        }
        return where;
    }

    private List<String> collectMultiValues(SemanticFilter filter) {
        List<String> vals = new ArrayList<>();
        if (filter.getValues() != null) {
            for (String v : filter.getValues()) {
                if (v != null && !v.isBlank()) {
                    vals.add(v.trim());
                }
            }
        }
        if (vals.isEmpty() && filter.getValue() != null && !filter.getValue().isBlank()) {
            vals.add(filter.getValue().trim());
        }
        return vals;
    }

    private FilterTarget resolveFilterTarget(
            SemanticFilter filter,
            DslEntity mainEntity,
            Set<String> joinedEntities,
            DslCandidate candidate,
            Map<String, List<DslAttribute>> attributeCache) {
        String code = filter.resolveTargetCode();
        if (code == null || code.isBlank()) {
            return null;
        }
        if (!filter.isAttributeFilter() && !code.contains(".")) {
            DslDimension dim = findDimension(code, candidate);
            if (dim != null) {
                String dataType = resolveDimensionDataType(dim, candidate, attributeCache);
                return new FilterTarget(true, dim.getDimensionCode(),
                        dim.getEntityCode(), dim.getPhysicalColumn(), dataType);
            }
        }
        String attrCode = (filter.getAttribute() != null && !filter.getAttribute().isBlank())
                ? filter.getAttribute().trim()
                : code;
        DslAttribute attr = findAttribute(
                attrCode, mainEntity.getEntityCode(), joinedEntities, candidate, attributeCache);
        if (attr != null) {
            return new FilterTarget(false, attr.getAttributeCode(),
                    attr.getEntityCode(), attr.getPhysicalColumn(), attr.getDataType());
        }
        log.warn("过滤目标不在元数据中: {}", code);
        return null;
    }

    private String qualifyFilterTarget(
            FilterTarget target,
            DslEntity mainEntity,
            DslCandidate candidate,
            Map<String, String> entityTableAliases) {
        DslEntity known = (mainEntity != null && mainEntity.getEntityCode().equals(target.entityCode()))
                ? mainEntity : null;
        return qualifyRawColumn(target.rawColumn(), target.entityCode(), known, candidate, entityTableAliases);
    }

    private record FilterTarget(
            boolean isDimension,
            String code,
            String entityCode,
            String rawColumn,
            String dataType) {
    }

    private EnrichedQueryDSL.TimeBucket enrichTimeBucket(
            SemanticTimeDimension td,
            DslEntity mainEntity,
            DslCandidate candidate,
            List<EnrichedQueryDSL.EnrichedJoin> joins,
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            Map<String, List<DslAttribute>> attributeCache,
            boolean fanOutSensitive) {
        if (td == null) {
            return null;
        }
        String gran = td.resolvedGranularity();
        if (gran == null || !SemanticTimeDimension.VALID_GRANULARITIES.contains(gran)) {
            throw new DataAgentException("不支持的时间粒度: " + td.getGranularity());
        }
        String field;
        if (td.getField() != null && !td.getField().isBlank()) {
            field = td.getField().trim();
        } else if (mainEntity.getDefaultTimeColumn() != null && !mainEntity.getDefaultTimeColumn().isBlank()) {
            field = mainEntity.getDefaultTimeColumn().trim();
        } else {
            throw new DataAgentException("timeDimension.field 不能为空（主实体也未配置 default_time_column）");
        }
        DslDimension dim = !field.contains(".") ? findDimension(field, candidate) : null;
        String physicalCol;
        if (dim != null) {
            ensureJoinsForEntity(dim.getEntityCode(), mainEntity, candidate,
                    joins, joinedEntities, entityTableAliases, fanOutSensitive);
            physicalCol = qualifyDimensionColumn(dim, candidate, entityTableAliases);
        } else {
            DslAttribute attr = findAttribute(
                    field, mainEntity.getEntityCode(), joinedEntities, candidate, attributeCache);
            if (attr != null) {
                ensureJoinsForEntity(attr.getEntityCode(), mainEntity, candidate,
                        joins, joinedEntities, entityTableAliases, fanOutSensitive);
                physicalCol = qualifyAttributeColumn(attr, mainEntity, candidate, entityTableAliases);
            } else if (mainEntity.getDefaultTimeColumn() != null
                    && field.equals(mainEntity.getDefaultTimeColumn().trim())) {
                physicalCol = qualifyRawColumn(field, mainEntity.getEntityCode(), mainEntity, candidate, entityTableAliases);
            } else {
                throw new DataAgentException("timeDimension.field 不存在: " + field);
            }
        }

        EnrichedQueryDSL.TimeBucket bucket = new EnrichedQueryDSL.TimeBucket();
        bucket.setPhysicalColumn(physicalCol);
        bucket.setGranularity(gran);
        bucket.setAlias(td.resolvedAlias());
        return bucket;
    }

    private List<EnrichedQueryDSL.WhereColumn> enrichHaving(
            List<SemanticHaving> havings,
            DslEntity mainEntity,
            DslCandidate candidate,
            List<EnrichedQueryDSL.EnrichedJoin> joins,
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            boolean fanOutSensitive) {
        if (havings == null || havings.isEmpty()) {
            return List.of();
        }
        List<EnrichedQueryDSL.WhereColumn> result = new ArrayList<>();
        for (SemanticHaving h : havings) {
            if (h == null || h.getMetric() == null || h.getMetric().isBlank()) {
                continue;
            }
            DslMetric metric = findMetric(h.getMetric().trim(), candidate);
            if (metric == null) {
                throw new DataAgentException("HAVING 指标不存在: " + h.getMetric());
            }
            if (metric.getEntityCode() != null && !metric.getEntityCode().isBlank()
                    && !metric.getEntityCode().equals(mainEntity.getEntityCode())) {
                throw new DataAgentException("HAVING 指标[" + metric.getMetricCode()
                        + "]属于实体[" + metric.getEntityCode()
                        + "]，与主实体[" + mainEntity.getEntityCode() + "]不一致");
            }
            ensureMetricDependencyJoins(metric, mainEntity, candidate,
                    joins, joinedEntities, entityTableAliases, fanOutSensitive);

            String op = h.getOperator() == null
                    ? "GT"
                    : h.getOperator().trim().toUpperCase(Locale.ROOT);
            String sqlOp = toSqlComparisonOp(op);
            BigDecimal num;
            try {
                num = new BigDecimal(h.getValue().trim());
            } catch (Exception e) {
                throw new DataAgentException("HAVING 阈值必须为数值: " + h.getValue());
            }
            EnrichedQueryDSL.WhereColumn cond = new EnrichedQueryDSL.WhereColumn();
            cond.setExpression(buildMetricExpressionWithFilter(metric).expression() + " " + sqlOp + " ?");
            cond.setParameters(List.of(num));
            cond.setSystemFilter(false);
            result.add(cond);
        }
        return result;
    }

    private List<EnrichedQueryDSL.OrderByColumn> enrichOrderBy(
            List<SemanticOrderBy> orderBys,
            List<String> selectedMetricCodes,
            boolean isAggregateQuery,
            List<String> groupByColumns,
            SemanticTimeDimension timeDimension,
            EnrichedQueryDSL.TimeBucket timeBucket,
            DslEntity mainEntity,
            DslCandidate candidate,
            List<EnrichedQueryDSL.EnrichedJoin> joins,
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            Map<String, List<DslAttribute>> attributeCache,
            boolean fanOutSensitive) {
        if (orderBys == null || orderBys.isEmpty()) {
            return List.of();
        }
        List<EnrichedQueryDSL.OrderByColumn> result = new ArrayList<>();
        for (SemanticOrderBy order : orderBys) {
            if (order == null || order.getField() == null || order.getField().isBlank()) {
                continue;
            }
            String field = order.getField().trim();
            String direction = "ASC".equalsIgnoreCase(
                    order.getDirection() == null ? "" : order.getDirection().trim())
                    ? "ASC"
                    : "DESC";

            EnrichedQueryDSL.OrderByColumn col = new EnrichedQueryDSL.OrderByColumn();
            col.setDirection(direction);

            if (selectedMetricCodes.contains(field)) {
                col.setExpression(field);
                result.add(col);
                continue;
            }
            if (timeBucket != null && (field.equals(timeBucket.getAlias())
                    || (timeDimension != null && field.equals(timeDimension.getField())))) {
                col.setExpression(timeBucket.getAlias());
                result.add(col);
                continue;
            }
            if (!field.contains(".")) {
                DslDimension dim = findDimension(field, candidate);
                if (dim != null) {
                    if (isAggregateQuery) {
                        String qualifiedCol = qualifyDimensionColumn(dim, candidate, entityTableAliases);
                        if (!groupByColumns.contains(qualifiedCol)) {
                            throw new DataAgentException("聚合查询的 ORDER BY 字段[" + field
                                    + "]不在已选指标或 GROUP BY 维度中");
                        }
                        col.setExpression(qualifiedCol);
                    } else {
                        ensureJoinsForEntity(dim.getEntityCode(), mainEntity, candidate,
                                joins, joinedEntities, entityTableAliases, fanOutSensitive);
                        col.setExpression(qualifyDimensionColumn(dim, candidate, entityTableAliases));
                    }
                    result.add(col);
                    continue;
                }
            }
            DslAttribute attr = findAttribute(
                    field, mainEntity.getEntityCode(), joinedEntities, candidate, attributeCache);
            if (attr != null) {
                if (isAggregateQuery) {
                    String qualifiedCol = qualifyAttributeColumn(attr, mainEntity, candidate, entityTableAliases);
                    if (!groupByColumns.contains(qualifiedCol)) {
                        throw new DataAgentException("聚合查询的 ORDER BY 字段[" + field
                                + "]不在已选指标或 GROUP BY 维度中");
                    }
                    col.setExpression(qualifiedCol);
                } else {
                    ensureJoinsForEntity(attr.getEntityCode(), mainEntity, candidate,
                            joins, joinedEntities, entityTableAliases, fanOutSensitive);
                    col.setExpression(qualifyAttributeColumn(attr, mainEntity, candidate, entityTableAliases));
                }
                result.add(col);
                continue;
            }
            throw new DataAgentException("ORDER BY 字段不存在: " + field);
        }
        return result;
    }

    private String toSqlComparisonOp(String op) {
        return switch (op) {
            case "EQ" -> "=";
            case "NE" -> "<>";
            case "GT" -> ">";
            case "GTE" -> ">=";
            case "LT" -> "<";
            case "LTE" -> "<=";
            default -> throw new DataAgentException("不支持的比较操作符: " + op);
        };
    }

    private void ensureMetricDependencyJoins(
            DslMetric metric,
            DslEntity mainEntity,
            DslCandidate candidate,
            List<EnrichedQueryDSL.EnrichedJoin> joins,
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            boolean fanOutSensitive) {
        Set<String> depEntities = new LinkedHashSet<>();

        // 1. Explicit dependent_entities configured on dsl_metric
        if (metric.getDependentEntities() != null && !metric.getDependentEntities().isBlank()) {
            for (String raw : metric.getDependentEntities().split(",")) {
                if (raw != null && !raw.isBlank()) {
                    depEntities.add(raw.trim());
                }
            }
        }

        // 2. Auto-detect referenced physical tables in expression & filter_expression
        collectEntitiesReferencedInSql(metric.getExpression(), candidate, depEntities);
        collectEntitiesReferencedInSql(metric.getFilterExpression(), candidate, depEntities);

        for (String depEntity : depEntities) {
            if (!depEntity.equals(mainEntity.getEntityCode())) {
                ensureJoinsForEntity(depEntity, mainEntity, candidate,
                        joins, joinedEntities, entityTableAliases, fanOutSensitive);
            }
        }
    }

    private void collectEntitiesReferencedInSql(String sqlExpr,
                                                DslCandidate candidate,
                                                Set<String> depEntities) {
        if (sqlExpr == null || sqlExpr.isBlank()) {
            return;
        }
        Set<String> referencedTables = new LinkedHashSet<>();
        Matcher matcher = TABLE_COL_PATTERN.matcher(sqlExpr);
        while (matcher.find()) {
            referencedTables.add(matcher.group(1));
        }
        if (referencedTables.isEmpty()) {
            return;
        }
        Map<String, String> tableToEntity = new HashMap<>();
        if (candidate.getEntities() != null) {
            for (DslEntity e : candidate.getEntities()) {
                if (e != null && e.getPhysicalTable() != null && e.getEntityCode() != null) {
                    tableToEntity.putIfAbsent(stripTablePrefix(e.getPhysicalTable()), e.getEntityCode());
                }
            }
        }
        boolean anyMissing = false;
        for (String tbl : referencedTables) {
            if (!tableToEntity.containsKey(tbl)) {
                anyMissing = true;
                break;
            }
        }
        if (anyMissing) {
            List<DslEntity> allEntities = metaDataService.getAllEntities();
            if (allEntities != null) {
                for (DslEntity e : allEntities) {
                    if (e != null && e.getPhysicalTable() != null && e.getEntityCode() != null) {
                        tableToEntity.putIfAbsent(stripTablePrefix(e.getPhysicalTable()), e.getEntityCode());
                    }
                }
            }
        }
        for (String tbl : referencedTables) {
            String entityCode = tableToEntity.get(tbl);
            if (entityCode != null) {
                depEntities.add(entityCode);
            }
        }
    }

    private void enrichPresetFilters(
            List<String> presetFilterCodes,
            DslEntity mainEntity,
            DslCandidate candidate,
            List<EnrichedQueryDSL.EnrichedJoin> joins,
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            List<EnrichedQueryDSL.WhereColumn> whereConditions,
            boolean fanOutSensitive) {
        if (presetFilterCodes == null || presetFilterCodes.isEmpty()) {
            return;
        }
        Set<String> seen = new HashSet<>();
        for (String rawCode : presetFilterCodes) {
            if (rawCode == null || rawCode.isBlank()) {
                continue;
            }
            String code = rawCode.trim();
            if (!seen.add(code)) {
                continue;
            }
            DslFilter filter = findNamedFilter(code, candidate);
            if (filter == null) {
                throw new DataAgentException("命名业务过滤规则不存在: " + code);
            }
            if (filter.isRowPermissionScope()) {
                throw new DataAgentException("行级权限过滤规则禁止通过 presetFilters 手动指定: " + code);
            }
            String expr = filter.getExpression();
            if (expr == null || expr.isBlank()) {
                continue;
            }
            String rewrittenExpr = expr.trim();
            if (filter.getEntityCode() != null && !filter.getEntityCode().isBlank()) {
                ensureJoinsForEntity(filter.getEntityCode(), mainEntity, candidate,
                        joins, joinedEntities, entityTableAliases, fanOutSensitive);
                rewrittenExpr = rewriteExpressionWithEntityAlias(
                        rewrittenExpr, filter.getEntityCode(), entityTableAliases, candidate);
            }
            EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
            where.setExpression("(" + rewrittenExpr + ")");
            where.setSystemFilter(false);
            whereConditions.add(where);
        }
    }

    private DslFilter findNamedFilter(String filterCode, DslCandidate candidate) {
        if (candidate.getNamedFilters() != null) {
            for (DslFilter f : candidate.getNamedFilters()) {
                if (f != null && filterCode.equals(f.getFilterCode())) {
                    return f;
                }
            }
        }
        return metaDataService.getFilterByCode(filterCode);
    }

    private void appendSystemFiltersForJoinedEntities(
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            DslCandidate candidate,
            List<EnrichedQueryDSL.WhereColumn> whereConditions) {
        Set<String> seenExprs = new HashSet<>();
        for (String entityCode : joinedEntities) {
            List<DslFilter> entityFilters = collectCandidateSystemFilters(entityCode, candidate);
            if (entityFilters.isEmpty()) {
                List<DslFilter> fromMeta = metaDataService.getSystemFilters(entityCode);
                if (fromMeta != null) {
                    entityFilters = fromMeta;
                }
            }
            for (DslFilter sysFilter : entityFilters) {
                if (sysFilter == null || !sysFilter.isSystemScope()) {
                    continue;
                }
                String expr = sysFilter.getExpression();
                if (expr == null || expr.isBlank()) {
                    continue;
                }
                if (isTautologyFilter(expr)) {
                    log.info("跳过无意义系统过滤: {}", expr);
                    continue;
                }
                String rewritten = rewriteExpressionWithEntityAlias(
                        expr.trim(), entityCode, entityTableAliases, candidate);
                String normalized = rewritten.replaceAll("\\s+", " ");
                if (!seenExprs.add(normalized)) {
                    continue;
                }
                EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
                where.setExpression(rewritten);
                where.setSystemFilter(true);
                whereConditions.add(where);
            }
        }
    }

    /**
     * Injects Row-Level Security (ROW_PERMISSION) filters for all joined entities using JDBC parameter binding.
     * Fail-closed: throws DataAgentException if a required {@code :user.<key>} parameter is missing.
     */
    private void appendRowPermissionFiltersForJoinedEntities(
            Set<String> joinedEntities,
            Map<String, String> entityTableAliases,
            DslCandidate candidate,
            Map<String, String> userContext,
            List<EnrichedQueryDSL.WhereColumn> whereConditions) {
        Set<String> seenKeys = new HashSet<>();
        for (String entityCode : joinedEntities) {
            List<DslFilter> rlsFilters = collectCandidateRowPermissionFilters(entityCode, candidate);
            if (rlsFilters.isEmpty()) {
                List<DslFilter> fromMeta = metaDataService.getRowPermissionFilters(entityCode);
                if (fromMeta != null) {
                    rlsFilters = fromMeta;
                }
            }
            for (DslFilter rls : rlsFilters) {
                if (rls == null || !rls.isRowPermissionScope()) {
                    continue;
                }
                String expr = rls.getExpression();
                if (expr == null || expr.isBlank()) {
                    continue;
                }
                String rewritten = rewriteExpressionWithEntityAlias(
                        expr.trim(), entityCode, entityTableAliases, candidate);
                String dedupKey = entityCode + "|" + (rls.getFilterCode() != null ? rls.getFilterCode() : rewritten);
                if (!seenKeys.add(dedupKey)) {
                    continue;
                }
                Matcher matcher = USER_PARAM_PATTERN.matcher(rewritten);
                StringBuilder sqlExpr = new StringBuilder();
                List<Object> params = new ArrayList<>();
                while (matcher.find()) {
                    String paramKey = matcher.group(1);
                    String val = userContext != null ? userContext.get(paramKey) : null;
                    if (val == null || val.isBlank()) {
                        throw new DataAgentException("缺少行级权限上下文参数: user." + paramKey
                                + "（请通过请求头 X-User-Context 或对应属性传入）");
                    }
                    matcher.appendReplacement(sqlExpr, "?");
                    params.add(val.trim());
                }
                matcher.appendTail(sqlExpr);

                EnrichedQueryDSL.WhereColumn where = new EnrichedQueryDSL.WhereColumn();
                where.setExpression("(" + sqlExpr + ")");
                where.setParameters(params.isEmpty() ? null : params);
                where.setSystemFilter(true);
                whereConditions.add(where);
            }
        }
    }

    private String rewriteExpressionWithEntityAlias(
            String expr,
            String entityCode,
            Map<String, String> entityTableAliases,
            DslCandidate candidate) {
        if (expr == null || entityCode == null || entityTableAliases == null) {
            return expr;
        }
        String alias = entityTableAliases.get(entityCode);
        if (alias == null || alias.isBlank()) {
            return expr;
        }
        DslEntity entity = findEntity(entityCode, candidate);
        if (entity == null) {
            entity = metaDataService.getEntityByCode(entityCode);
        }
        if (entity == null || entity.getPhysicalTable() == null || entity.getPhysicalTable().isBlank()) {
            return expr;
        }
        String physTable = entity.getPhysicalTable().trim();
        String out = expr.replaceAll("(?<![a-zA-Z0-9_])" + Pattern.quote(physTable) + "\\.",
                Matcher.quoteReplacement(alias + "."));
        String bareTable = stripTablePrefix(physTable);
        if (bareTable != null && !bareTable.equals(physTable)) {
            out = out.replaceAll("(?<![a-zA-Z0-9_.])" + Pattern.quote(bareTable) + "\\.",
                    Matcher.quoteReplacement(alias + "."));
        }
        return out;
    }

    private List<DslFilter> collectCandidateSystemFilters(
            String entityCode, DslCandidate candidate) {
        if (candidate.getSystemFilters() == null) {
            return List.of();
        }
        List<DslFilter> matched = new ArrayList<>();
        for (DslFilter sf : candidate.getSystemFilters()) {
            if (sf != null && entityCode.equals(sf.getEntityCode()) && sf.isSystemScope()) {
                matched.add(sf);
            }
        }
        return matched;
    }

    private List<DslFilter> collectCandidateRowPermissionFilters(
            String entityCode, DslCandidate candidate) {
        if (candidate.getRowPermissionFilters() == null) {
            return List.of();
        }
        List<DslFilter> matched = new ArrayList<>();
        for (DslFilter f : candidate.getRowPermissionFilters()) {
            if (f != null && entityCode.equals(f.getEntityCode()) && f.isRowPermissionScope()) {
                matched.add(f);
            }
        }
        return matched;
    }

    private List<DslAttribute> loadEntityAttributes(
            String entityCode,
            DslCandidate candidate,
            Map<String, List<DslAttribute>> attributeCache) {
        if (entityCode == null || entityCode.isBlank()) {
            return List.of();
        }
        return attributeCache.computeIfAbsent(entityCode, code -> {
            List<DslAttribute> result = new ArrayList<>();
            if (candidate.getAttributes() != null) {
                for (DslAttribute a : candidate.getAttributes()) {
                    if (a != null && code.equals(a.getEntityCode())) {
                        result.add(a);
                    }
                }
            }
            if (result.isEmpty()) {
                List<DslAttribute> loaded = metaDataService.getAttributesByEntityCode(code);
                if (loaded != null) {
                    result.addAll(loaded);
                }
            }
            return result;
        });
    }

    private DslAttribute findAttribute(
            String attrRef,
            String mainEntityCode,
            Set<String> joinedEntities,
            DslCandidate candidate,
            Map<String, List<DslAttribute>> attributeCache) {
        if (attrRef == null || attrRef.isBlank()) {
            return null;
        }
        String trimmed = attrRef.trim();
        int dot = trimmed.indexOf('.');
        if (dot > 0 && dot < trimmed.length() - 1) {
            String explicitEntity = trimmed.substring(0, dot).trim();
            String bareCode = trimmed.substring(dot + 1).trim();
            for (DslAttribute a : loadEntityAttributes(explicitEntity, candidate, attributeCache)) {
                if (a != null && bareCode.equals(a.getAttributeCode())) {
                    return a;
                }
            }
            return null;
        }

        Map<String, DslAttribute> matchedByEntity = new LinkedHashMap<>();
        Set<String> entityScope = new LinkedHashSet<>();
        if (mainEntityCode != null && !mainEntityCode.isBlank()) {
            entityScope.add(mainEntityCode);
        }
        if (joinedEntities != null) {
            entityScope.addAll(joinedEntities);
        }
        if (candidate.getAttributes() != null) {
            for (DslAttribute a : candidate.getAttributes()) {
                if (a != null && a.getEntityCode() != null && !a.getEntityCode().isBlank()) {
                    entityScope.add(a.getEntityCode());
                }
            }
        }
        if (candidate.getEntities() != null) {
            for (DslEntity e : candidate.getEntities()) {
                if (e != null && e.getEntityCode() != null && !e.getEntityCode().isBlank()) {
                    entityScope.add(e.getEntityCode());
                }
            }
        }
        List<DslEntity> allEntities = metaDataService.getAllEntities();
        if (allEntities != null) {
            for (DslEntity entity : allEntities) {
                if (entity != null && entity.getEntityCode() != null && !entity.getEntityCode().isBlank()) {
                    entityScope.add(entity.getEntityCode());
                }
            }
        }

        for (String entityCode : entityScope) {
            for (DslAttribute a : loadEntityAttributes(entityCode, candidate, attributeCache)) {
                if (a != null && trimmed.equals(a.getAttributeCode())) {
                    matchedByEntity.putIfAbsent(entityCode, a);
                    break;
                }
            }
        }
        if (matchedByEntity.isEmpty()) {
            return null;
        }
        if (matchedByEntity.size() > 1) {
            List<String> entities = new ArrayList<>(matchedByEntity.keySet());
            throw new DataAgentException("属性编码存在跨表歧义[" + trimmed + "]，属于多个实体"
                    + entities + "，请使用 entity.attribute 格式明确指定（例如 "
                    + entities.get(0) + "." + trimmed + "）");
        }
        return matchedByEntity.values().iterator().next();
    }

    private String resolveDimensionDataType(
            DslDimension dim,
            DslCandidate candidate,
            Map<String, List<DslAttribute>> attributeCache) {
        String entityCode = dim.getEntityCode();
        if (entityCode == null || entityCode.isBlank()) {
            return null;
        }
        List<DslAttribute> attrs = loadEntityAttributes(entityCode, candidate, attributeCache);
        String attrCode = dim.getAttributeCode();
        String bareCol = stripTablePrefix(dim.getPhysicalColumn());
        for (DslAttribute attr : attrs) {
            if (attrCode != null && attrCode.equals(attr.getAttributeCode())) {
                return attr.getDataType();
            }
            if (bareCol != null && bareCol.equals(stripTablePrefix(attr.getPhysicalColumn()))) {
                return attr.getDataType();
            }
        }
        return null;
    }

    private String stripTablePrefix(String column) {
        if (column == null) {
            return null;
        }
        int dot = column.lastIndexOf('.');
        return dot >= 0 ? column.substring(dot + 1) : column;
    }

    private record MetricBuildResult(String expression, String whereFallbackFilter) {
    }

    private MetricBuildResult buildMetricExpressionWithFilter(DslMetric metric) {
        String baseExpr = buildMetricExpression(metric);
        String filterExpr = metric.getFilterExpression();
        if (filterExpr == null || filterExpr.isBlank()) {
            return new MetricBuildResult(baseExpr, null);
        }
        String trimmedFilter = filterExpr.trim();
        String rewritten = injectPgFilterClause(baseExpr, trimmedFilter);
        if (rewritten != null) {
            return new MetricBuildResult(rewritten, null);
        }
        return new MetricBuildResult(baseExpr, trimmedFilter);
    }

    /**
     * Rewrites PostgreSQL aggregate calls (including COUNT(*), COUNT(DISTINCT ...), and compound ratio expressions
     * like ROUND(SUM(a) / NULLIF(SUM(b), 0), 2)) to native {@code agg(...) FILTER (WHERE ...)} syntax.
     */
    static String injectPgFilterClause(String expr, String filterExpr) {
        if (expr == null || expr.isBlank() || filterExpr == null || filterExpr.isBlank()) {
            return null;
        }
        StringBuilder out = new StringBuilder(expr.length() + filterExpr.length() + 32);
        int len = expr.length();
        int i = 0;
        int rewrittenCount = 0;
        boolean inQuote = false;

        while (i < len) {
            char c = expr.charAt(i);
            if (inQuote) {
                out.append(c);
                if (c == '\'') {
                    if (i + 1 < len && expr.charAt(i + 1) == '\'') {
                        out.append(expr.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    inQuote = false;
                }
                i++;
                continue;
            }
            if (c == '\'') {
                inQuote = true;
                out.append(c);
                i++;
                continue;
            }

            if (isIdentStart(c) && (i == 0 || !isIdentOrDot(expr.charAt(i - 1)))) {
                int endWord = i;
                while (endWord < len && isIdentPart(expr.charAt(endWord))) {
                    endWord++;
                }
                String word = expr.substring(i, endWord).toUpperCase(Locale.ROOT);
                if (PG_FILTERABLE_AGGS.contains(word)) {
                    int openParen = skipSpaces(expr, endWord);
                    if (openParen < len && expr.charAt(openParen) == '(') {
                        int closeParen = findMatchingParen(expr, openParen);
                        if (closeParen > openParen && !hasExistingFilterClause(expr, closeParen + 1)) {
                            out.append(expr, i, closeParen + 1);
                            out.append(" FILTER (WHERE ").append(filterExpr).append(")");
                            rewrittenCount++;
                            i = closeParen + 1;
                            continue;
                        }
                    }
                }
                out.append(expr, i, endWord);
                i = endWord;
                continue;
            }

            out.append(c);
            i++;
        }
        return rewrittenCount > 0 ? out.toString() : null;
    }

    private static int findMatchingParen(String expr, int openIdx) {
        int depth = 0;
        boolean inQuote = false;
        for (int i = openIdx; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (inQuote) {
                if (c == '\'') {
                    if (i + 1 < expr.length() && expr.charAt(i + 1) == '\'') {
                        i++;
                        continue;
                    }
                    inQuote = false;
                }
                continue;
            }
            if (c == '\'') {
                inQuote = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static boolean hasExistingFilterClause(String expr, int fromIdx) {
        int pos = skipSpaces(expr, fromIdx);
        if (pos + 6 > expr.length()) {
            return false;
        }
        if (!expr.regionMatches(true, pos, "FILTER", 0, 6)) {
            return false;
        }
        int afterWord = pos + 6;
        if (afterWord < expr.length() && isIdentPart(expr.charAt(afterWord))) {
            return false;
        }
        int nextNonSpace = skipSpaces(expr, afterWord);
        return nextNonSpace < expr.length() && expr.charAt(nextNonSpace) == '(';
    }

    private static int skipSpaces(String s, int idx) {
        while (idx < s.length() && Character.isWhitespace(s.charAt(idx))) {
            idx++;
        }
        return idx;
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static boolean isIdentOrDot(char c) {
        return isIdentPart(c) || c == '.';
    }

    private String buildMetricExpression(DslMetric metric) {
        String expr = metric.getExpression() == null ? "" : metric.getExpression().trim();
        String agg = metric.getAggregationType();
        if (agg == null || agg.isBlank()) {
            return expr;
        }
        if (alreadyAggregated(expr)) {
            return expr;
        }
        String normalizedAgg = agg.trim().toUpperCase(Locale.ROOT);
        if (!STANDARD_AGGS.contains(normalizedAgg)) {
            return expr;
        }
        return agg.trim() + "(" + expr + ")";
    }

    private boolean alreadyAggregated(String expr) {
        if (expr == null || expr.isEmpty()) {
            return false;
        }
        return AGG_PATTERN.matcher(expr).find();
    }

    private boolean isFanOutSensitiveMetric(DslMetric metric) {
        if (metric == null) {
            return false;
        }
        String agg = metric.getAggregationType() == null
                ? ""
                : metric.getAggregationType().trim().toUpperCase(Locale.ROOT);
        String expr = metric.getExpression() == null ? "" : metric.getExpression().trim();
        if ("MAX".equals(agg) || "MIN".equals(agg)) {
            return false;
        }
        if (COUNT_DISTINCT_PATTERN.matcher(expr).find()) {
            return false;
        }
        if (agg.isEmpty()) {
            String upperExpr = expr.toUpperCase(Locale.ROOT);
            if (upperExpr.startsWith("MAX(") || upperExpr.startsWith("MIN(")) {
                return false;
            }
        }
        return true;
    }

    private boolean isTautologyFilter(String expression) {
        if (expression == null) {
            return false;
        }
        String s = expression.trim();
        while (s.startsWith("(") && s.endsWith(")") && findMatchingParen(s, 0) == s.length() - 1) {
            s = s.substring(1, s.length() - 1).trim();
        }
        String upper = s.toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        return "TRUE".equals(upper)
                || upper.matches("^1\\s*=\\s*1$")
                || upper.matches("^0\\s*=\\s*0$")
                || upper.matches("^'1'\\s*=\\s*'1'$");
    }

    private DslEntity resolveMainEntity(
            SemanticQueryDSL semanticDSL,
            List<String> metricCodes,
            DslCandidate candidate) {
        if (semanticDSL.getEntity() != null && !semanticDSL.getEntity().isBlank()) {
            DslEntity fromCandidate = findEntity(semanticDSL.getEntity().trim(), candidate);
            if (fromCandidate != null) {
                return fromCandidate;
            }
            return metaDataService.getEntityByCode(semanticDSL.getEntity().trim());
        }
        for (String metricCode : metricCodes) {
            DslMetric metric = findMetric(metricCode, candidate);
            if (metric != null && metric.getEntityCode() != null
                    && !metric.getEntityCode().isBlank()) {
                DslEntity fromCandidate = findEntity(metric.getEntityCode(), candidate);
                if (fromCandidate != null) {
                    return fromCandidate;
                }
                return metaDataService.getEntityByCode(metric.getEntityCode());
            }
        }
        if (candidate.getEntities() != null && !candidate.getEntities().isEmpty()) {
            return candidate.getEntities().get(0);
        }
        return null;
    }

    private void ensureJoinsForEntity(String targetEntityCode,
                                      DslEntity mainEntity,
                                      DslCandidate candidate,
                                      List<EnrichedQueryDSL.EnrichedJoin> joins,
                                      Set<String> joinedEntities,
                                      Map<String, String> entityTableAliases,
                                      boolean fanOutSensitive) {
        if (targetEntityCode == null
                || targetEntityCode.equals(mainEntity.getEntityCode())
                || joinedEntities.contains(targetEntityCode)) {
            return;
        }

        List<DslRelation> relations = candidate.getRelations() != null
                ? candidate.getRelations() : metaDataService.getAllRelations();
        if (relations == null) {
            relations = List.of();
        }

        Map<String, List<DslRelation>> graph = buildRelationGraph(relations);
        List<DslRelation> path;
        if (fanOutSensitive) {
            path = findRelationPath(
                    mainEntity.getEntityCode(), targetEntityCode, graph, true);
            if (path.isEmpty()) {
                List<DslRelation> unsafePath = findRelationPath(
                        mainEntity.getEntityCode(), targetEntityCode, graph, false);
                if (!unsafePath.isEmpty()) {
                    throw new DataAgentException("实体[" + mainEntity.getEntityCode()
                            + "]到[" + targetEntityCode
                            + "]存在一对多(1:N)扇出关联，会导致指标重复计算，已中止生成SQL");
                }
                throw new DataAgentException("无法找到从主实体[" + mainEntity.getEntityCode()
                        + "]到目标实体[" + targetEntityCode + "]的JOIN路径");
            }
        } else {
            path = findRelationPath(
                    mainEntity.getEntityCode(), targetEntityCode, graph, false);
            if (path.isEmpty()) {
                throw new DataAgentException("无法找到从主实体[" + mainEntity.getEntityCode()
                        + "]到目标实体[" + targetEntityCode + "]的JOIN路径");
            }
        }

        String current = mainEntity.getEntityCode();
        for (DslRelation relation : path) {
            String next = relation.getSourceEntity().equals(current)
                    ? relation.getTargetEntity() : relation.getSourceEntity();
            if (!joinedEntities.contains(next)) {
                DslEntity target = findEntity(next, candidate);
                if (target == null) {
                    target = metaDataService.getEntityByCode(next);
                }
                if (target == null) {
                    throw new DataAgentException("JOIN 目标实体不存在: " + next);
                }
                if (!mainEntity.resolvedDatasourceCode().equals(target.resolvedDatasourceCode())) {
                    throw new DataAgentException("实体[" + mainEntity.getEntityCode()
                            + "]与[" + target.getEntityCode()
                            + "]属于不同数据源(" + mainEntity.resolvedDatasourceCode()
                            + " vs " + target.resolvedDatasourceCode()
                            + ")，无法直接跨库 JOIN，请拆分为独立子查询");
                }
                EnrichedQueryDSL.EnrichedJoin join = new EnrichedQueryDSL.EnrichedJoin();
                join.setJoinType(resolveDirectionalJoinType(relation, current));
                join.setPhysicalTable(target.getPhysicalTable());
                if (relation.getTableAlias() != null && !relation.getTableAlias().isBlank()) {
                    String alias = relation.getTableAlias().trim();
                    join.setTableAlias(alias);
                    if (entityTableAliases != null) {
                        entityTableAliases.put(next, alias);
                    }
                }
                join.setOnCondition(relation.getJoinCondition());
                join.setSourceRelation(relation);
                joins.add(join);
                joinedEntities.add(next);
            }
            current = next;
        }
    }

    private Map<String, List<DslRelation>> buildRelationGraph(List<DslRelation> relations) {
        Map<String, List<DslRelation>> graph = new HashMap<>(relations.size() * 2);
        for (DslRelation r : relations) {
            if (r == null || Boolean.TRUE.equals(r.getIsDeleted())) {
                continue;
            }
            if (r.getSourceEntity() == null || r.getTargetEntity() == null) {
                continue;
            }
            graph.computeIfAbsent(r.getSourceEntity(), k -> new ArrayList<>()).add(r);
            graph.computeIfAbsent(r.getTargetEntity(), k -> new ArrayList<>()).add(r);
        }
        Comparator<DslRelation> edgeOrder = Comparator
                .<DslRelation>comparingInt(r -> r.getPriority() != null ? r.getPriority() : 0)
                .reversed()
                .thenComparing(r -> r.getRelationCode() != null ? r.getRelationCode() : "");
        for (List<DslRelation> edges : graph.values()) {
            edges.sort(edgeOrder);
        }
        return graph;
    }

    private List<DslRelation> findRelationPath(String from, String to,
                                               Map<String, List<DslRelation>> graph,
                                               boolean avoidFanOut) {
        if (from.equals(to)) {
            return List.of();
        }

        Queue<String> queue = new ArrayDeque<>();
        Map<String, String> prevNode = new HashMap<>();
        Map<String, DslRelation> prevEdge = new HashMap<>();
        queue.add(from);
        prevNode.put(from, null);

        while (!queue.isEmpty()) {
            String cur = queue.poll();
            if (cur.equals(to)) {
                break;
            }
            for (DslRelation r : graph.getOrDefault(cur, List.of())) {
                if (avoidFanOut && isFanOutEdge(r, cur)) {
                    continue;
                }
                String next = r.getSourceEntity().equals(cur)
                        ? r.getTargetEntity() : r.getSourceEntity();
                if (prevNode.containsKey(next)) {
                    continue;
                }
                prevNode.put(next, cur);
                prevEdge.put(next, r);
                queue.add(next);
            }
        }

        if (!prevNode.containsKey(to)) {
            return List.of();
        }
        List<DslRelation> path = new ArrayList<>();
        String cur = to;
        while (prevEdge.containsKey(cur)) {
            path.add(0, prevEdge.get(cur));
            cur = prevNode.get(cur);
        }
        return path;
    }

    private boolean isFanOutEdge(DslRelation r, String fromEntity) {
        String type = r.getRelationType();
        if (type == null || type.isBlank()) {
            return false;
        }
        String upper = type.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "ONE_TO_ONE" -> false;
            case "MANY_TO_MANY" -> true;
            case "ONE_TO_MANY" -> fromEntity.equals(r.getSourceEntity());
            case "MANY_TO_ONE" -> !fromEntity.equals(r.getSourceEntity());
            default -> false;
        };
    }

    private String resolveDirectionalJoinType(DslRelation relation, String fromEntity) {
        String normalized = normalizeJoinType(relation.getJoinType());
        boolean reversed = !fromEntity.equals(relation.getSourceEntity());
        if (reversed && normalized.toUpperCase(Locale.ROOT).startsWith("RIGHT")) {
            return "LEFT JOIN";
        }
        return normalized;
    }

    private String normalizeJoinType(String joinType) {
        if (joinType == null || joinType.isBlank()) {
            return "LEFT JOIN";
        }
        String trimmed = joinType.trim();
        if (trimmed.toUpperCase(Locale.ROOT).contains("JOIN")) {
            return trimmed;
        }
        return trimmed + " JOIN";
    }

    private String qualifyDimensionColumn(
            DslDimension dim, DslCandidate candidate, Map<String, String> entityTableAliases) {
        return qualifyRawColumn(dim.getPhysicalColumn(), dim.getEntityCode(), null, candidate, entityTableAliases);
    }

    private String qualifyAttributeColumn(
            DslAttribute attr, DslEntity mainEntity, DslCandidate candidate, Map<String, String> entityTableAliases) {
        DslEntity fallback = (mainEntity != null
                && mainEntity.getEntityCode().equals(attr.getEntityCode()))
                ? mainEntity : null;
        return qualifyRawColumn(attr.getPhysicalColumn(), attr.getEntityCode(), fallback, candidate, entityTableAliases);
    }

    private String qualifyRawColumn(
            String col,
            String entityCode,
            DslEntity knownEntity,
            DslCandidate candidate,
            Map<String, String> entityTableAliases) {
        if (col == null) {
            return null;
        }
        String tableAlias = (entityCode != null && entityTableAliases != null)
                ? entityTableAliases.get(entityCode)
                : null;
        if (tableAlias != null && !tableAlias.isBlank()) {
            return tableAlias + "." + stripTablePrefix(col);
        }
        if (col.contains(".")) {
            return col;
        }
        DslEntity entity = knownEntity != null ? knownEntity : findEntity(entityCode, candidate);
        if (entity == null && entityCode != null) {
            entity = metaDataService.getEntityByCode(entityCode);
        }
        if (entity != null && entity.getPhysicalTable() != null) {
            return entity.getPhysicalTable() + "." + col;
        }
        return col;
    }

    private String resolvePhysicalValue(String dimensionCode, String valueCode,
                                        DslCandidate candidate) {
        if (valueCode == null) {
            return null;
        }
        List<DslDimensionValue> values = candidate.getDimensionValues();
        if (values == null || values.isEmpty()) {
            values = metaDataService.getDimensionValuesByCodes(List.of(dimensionCode));
        }
        final List<DslDimensionValue> lookup = values == null ? List.of() : values;

        return lookup.stream()
                .filter(v -> dimensionCode.equals(v.getDimensionCode())
                        && valueCode.equals(v.getValueCode()))
                .map(DslDimensionValue::getPhysicalValue)
                .findFirst()
                .or(() -> lookup.stream()
                        .filter(v -> dimensionCode.equals(v.getDimensionCode())
                                && (valueCode.equals(v.getValueName())
                                || valueCode.equals(v.getPhysicalValue())))
                        .map(DslDimensionValue::getPhysicalValue)
                        .findFirst())
                .orElseGet(() -> {
                    log.warn("维度值未在元数据中找到，回退原值: dim={}, value={}",
                            dimensionCode, valueCode);
                    return valueCode;
                });
    }

    private DslMetric findMetric(String code, DslCandidate candidate) {
        if (candidate.getMetrics() == null) {
            return metaDataService.getMetricByCode(code);
        }
        return candidate.getMetrics().stream()
                .filter(m -> code.equals(m.getMetricCode()))
                .findFirst()
                .orElseGet(() -> metaDataService.getMetricByCode(code));
    }

    private DslDimension findDimension(String code, DslCandidate candidate) {
        if (candidate.getDimensions() != null) {
            DslDimension found = candidate.getDimensions().stream()
                    .filter(d -> code.equals(d.getDimensionCode()))
                    .findFirst()
                    .orElse(null);
            if (found != null) {
                return found;
            }
        }
        return metaDataService.getDimensionByCode(code);
    }

    private DslEntity findEntity(String code, DslCandidate candidate) {
        if (candidate.getEntities() == null || code == null) {
            return null;
        }
        return candidate.getEntities().stream()
                .filter(e -> code.equals(e.getEntityCode()))
                .findFirst()
                .orElse(null);
    }
}
