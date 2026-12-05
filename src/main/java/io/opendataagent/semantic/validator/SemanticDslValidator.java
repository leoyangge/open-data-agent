package io.opendataagent.semantic.validator;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticComparison;
import io.opendataagent.model.dto.dsl.SemanticFilter;
import io.opendataagent.model.dto.dsl.SemanticHaving;
import io.opendataagent.model.dto.dsl.SemanticOrderBy;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticTimeDimension;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslMetricDimension;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
public class SemanticDslValidator {

    private static final Set<String> HAVING_OPERATORS = Set.of(
            "EQ", "NE", "GT", "GTE", "LT", "LTE"
    );
    private static final Set<String> ENUM_CHECK_OPERATORS = Set.of(
            "EQ", "NE", "IN", "NOT_IN"
    );
    private static final String SAFE_ALIAS_REGEX = "^[a-zA-Z_][a-zA-Z0-9_]*$";

    private final IDslMetaDataService metaDataService;

    @Value("${dsl.validator.strict-metric-dimension:false}")
    private boolean strictMetricDimension = false;

    public void setStrictMetricDimension(boolean strictMetricDimension) {
        this.strictMetricDimension = strictMetricDimension;
    }

    public ValidationResult validate(SemanticQueryDSL dsl, IntentResult.IntentType intent) {
        List<String> errors = new ArrayList<>();

        if (dsl == null) {
            return new ValidationResult(false, List.of("DSL为空"));
        }
        if (intent == IntentResult.IntentType.NON_BUSINESS) {
            return new ValidationResult(true, errors);
        }

        List<String> metricCodes = dsl.resolveMetrics();
        validateByIntent(dsl, metricCodes, intent, errors);
        String resolvedEntity = validateMetricAndEntity(dsl, metricCodes, errors);
        validateDimensions(dsl, errors);
        validateTimeDimension(dsl, resolvedEntity, errors);
        validateTimeRange(dsl, resolvedEntity, errors);
        validateComparison(dsl, metricCodes, errors);
        validateAttributes(dsl, resolvedEntity, errors);
        validateRequiredMetricDimensions(dsl, metricCodes, errors);
        validateMetricDimensionCompat(dsl, metricCodes, errors);
        validateFilters(dsl, resolvedEntity, errors);
        validatePresetFilters(dsl, errors);
        validateHaving(dsl, metricCodes, resolvedEntity, errors);
        validateOrderBy(dsl, metricCodes, resolvedEntity, errors);
        validateLimit(dsl, errors);

        boolean valid = errors.isEmpty();
        log.info("DSL校验结果: valid={}, errors={}", valid, errors);
        return new ValidationResult(valid, errors);
    }

    private void validateByIntent(SemanticQueryDSL dsl,
                                  List<String> metricCodes,
                                  IntentResult.IntentType intent,
                                  List<String> errors) {
        switch (intent) {
            case METRIC_QUERY -> {
                if (metricCodes.isEmpty()) {
                    errors.add("METRIC_QUERY意图必须指定metric");
                }
            }
            case DIMENSION_ANALYSIS -> {
                if (metricCodes.isEmpty()) {
                    errors.add("DIMENSION_ANALYSIS意图必须指定metric");
                }
                boolean hasDims = dsl.getDimensions() != null && !dsl.getDimensions().isEmpty();
                boolean hasTimeDim = dsl.getTimeDimension() != null;
                if (!hasDims && !hasTimeDim) {
                    errors.add("DIMENSION_ANALYSIS意图必须指定至少一个dimension或timeDimension");
                }
            }
            case DETAIL_QUERY -> {
                if (isBlank(dsl.getEntity())) {
                    errors.add("DETAIL_QUERY意图必须指定entity");
                }
            }
            default -> {
            }
        }
    }

    private String validateMetricAndEntity(SemanticQueryDSL dsl,
                                           List<String> metricCodes,
                                           List<String> errors) {
        String expectedEntity = isBlank(dsl.getEntity()) ? null : dsl.getEntity().trim();
        for (String metricCode : metricCodes) {
            DslMetric metric = metaDataService.getMetricByCode(metricCode);
            if (metric == null) {
                errors.add("指标不存在: " + metricCode);
                continue;
            }
            if (expectedEntity == null && !isBlank(metric.getEntityCode())) {
                expectedEntity = metric.getEntityCode();
            } else if (expectedEntity != null && !expectedEntity.equals(metric.getEntityCode())) {
                errors.add("实体与指标不匹配: 指标[" + metricCode + "]属于实体["
                        + metric.getEntityCode() + "]，但DSL中实体为[" + expectedEntity + "]");
            }
        }
        return expectedEntity;
    }

    private void validateDimensions(SemanticQueryDSL dsl, List<String> errors) {
        if (dsl.getDimensions() == null || dsl.getDimensions().isEmpty()) {
            return;
        }
        Map<String, DslDimension> dimMap = loadAllDimensionsMap();
        for (String dimCode : dsl.getDimensions()) {
            DslDimension dim = dimMap.get(dimCode);
            if (dim == null) {
                dim = metaDataService.getDimensionByCode(dimCode);
            }
            if (dim == null) {
                errors.add("维度不存在: " + dimCode);
            } else if (Boolean.FALSE.equals(dim.getIsQueryable())) {
                errors.add("维度不允许用于分组查询: " + dimCode);
            }
        }
    }

    private void validateTimeDimension(SemanticQueryDSL dsl,
                                       String resolvedEntity,
                                       List<String> errors) {
        SemanticTimeDimension td = dsl.getTimeDimension();
        if (td == null) {
            return;
        }
        String gran = td.resolvedGranularity();
        if (gran == null || !SemanticTimeDimension.VALID_GRANULARITIES.contains(gran)) {
            errors.add("timeDimension.granularity 仅支持 DAY/WEEK/MONTH/QUARTER/YEAR: " + td.getGranularity());
        }
        String alias = td.resolvedAlias();
        if (!alias.matches(SAFE_ALIAS_REGEX)) {
            errors.add("timeDimension.alias 非法标识符: " + alias);
        }
        if (isBlank(td.getField())) {
            DslEntity entity = isBlank(resolvedEntity) ? null : metaDataService.getEntityByCode(resolvedEntity);
            if (entity != null && !isBlank(entity.getDefaultTimeColumn())) {
                return;
            }
            errors.add("timeDimension.field 不能为空（主实体也未配置 default_time_column）");
            return;
        }
        String field = td.getField().trim();
        DslDimension dim = field.contains(".") ? null : metaDataService.getDimensionByCode(field);
        if (dim != null) {
            if (Boolean.FALSE.equals(dim.getIsQueryable())) {
                errors.add("时间维度不允许用于查询: " + field);
            }
            return;
        }
        AttributeLookup lookup = resolveAttribute(field, resolvedEntity);
        if (lookup.ambiguous()) {
            errors.add(lookup.ambiguityMessage(field));
        } else if (lookup.attribute() == null) {
            errors.add("timeDimension.field 不存在: " + field);
        } else if (Boolean.FALSE.equals(lookup.attribute().getIsQueryable())) {
            errors.add("时间属性不允许用于查询: " + field);
        }
    }

    private void validateTimeRange(SemanticQueryDSL dsl,
                                   String resolvedEntity,
                                   List<String> errors) {
        SemanticTimeRange tr = dsl.getTimeRange();
        if (tr == null) {
            return;
        }
        String preset = tr.normalizedPreset();
        if (preset == null || !SemanticTimeRange.SUPPORTED_PRESETS.contains(preset)) {
            errors.add("timeRange.preset 不支持: " + tr.getPreset());
        } else {
            try {
                tr.resolveBounds();
            } catch (Exception e) {
                errors.add("timeRange 日期参数非法: " + e.getMessage());
            }
        }
        if (isBlank(tr.getField())) {
            DslEntity entity = isBlank(resolvedEntity) ? null : metaDataService.getEntityByCode(resolvedEntity);
            if (entity != null && !isBlank(entity.getDefaultTimeColumn())) {
                return;
            }
            errors.add("timeRange.field 不能为空（主实体也未配置 default_time_column）");
            return;
        }
        String field = tr.getField().trim();
        DslDimension dim = field.contains(".") ? null : metaDataService.getDimensionByCode(field);
        if (dim != null) {
            if (Boolean.FALSE.equals(dim.getIsQueryable())) {
                errors.add("时间范围维度不允许用于查询: " + field);
            }
            return;
        }
        AttributeLookup lookup = resolveAttribute(field, resolvedEntity);
        if (lookup.ambiguous()) {
            errors.add(lookup.ambiguityMessage(field));
        } else if (lookup.attribute() == null) {
            errors.add("timeRange.field 不存在: " + field);
        } else if (Boolean.FALSE.equals(lookup.attribute().getIsQueryable())) {
            errors.add("时间范围属性不允许用于查询: " + field);
        }
    }

    private void validateComparison(SemanticQueryDSL dsl,
                                    List<String> metricCodes,
                                    List<String> errors) {
        SemanticComparison cmp = dsl.getComparison();
        if (cmp == null) {
            return;
        }
        String type = cmp.normalizedType();
        if (type == null || !SemanticComparison.SUPPORTED_TYPES.contains(type)) {
            errors.add("comparison.type 仅支持 MOM/YOY/SHARE: " + cmp.getType());
            return;
        }
        if (metricCodes.isEmpty()) {
            errors.add("comparison 对比分析必须指定至少一个聚合指标");
            return;
        }
        if (!isBlank(cmp.getTargetMetric()) && !metricCodes.contains(cmp.getTargetMetric().trim())) {
            errors.add("comparison.targetMetric 必须是已选指标之一: " + cmp.getTargetMetric());
        }
        if (("MOM".equals(type) || "YOY".equals(type))
                && dsl.getTimeDimension() == null
                && dsl.getTimeRange() == null) {
            errors.add("comparison(" + type + ") 必须配合 timeDimension 或 timeRange 使用");
        }
    }

    private void validateAttributes(SemanticQueryDSL dsl,
                                    String resolvedEntity,
                                    List<String> errors) {
        if (dsl.getAttributes() == null || dsl.getAttributes().isEmpty()) {
            return;
        }
        for (String attrCode : dsl.getAttributes()) {
            if (isBlank(attrCode)) {
                errors.add("属性编码不能为空");
                continue;
            }
            AttributeLookup lookup = resolveAttribute(attrCode.trim(), resolvedEntity);
            if (lookup.ambiguous()) {
                errors.add(lookup.ambiguityMessage(attrCode.trim()));
            } else if (lookup.attribute() == null) {
                errors.add("属性不存在: " + attrCode);
            } else if (Boolean.FALSE.equals(lookup.attribute().getIsQueryable())) {
                errors.add("属性不允许用于查询: " + attrCode);
            }
        }
    }

    private void validateRequiredMetricDimensions(SemanticQueryDSL dsl,
                                                  List<String> metricCodes,
                                                  List<String> errors) {
        if (metricCodes.isEmpty()) {
            return;
        }
        Set<String> presentDims = new HashSet<>();
        if (dsl.getDimensions() != null) {
            presentDims.addAll(dsl.getDimensions());
        }
        if (dsl.getFilters() != null) {
            for (SemanticFilter filter : dsl.getFilters()) {
                if (filter != null && !isBlank(filter.getDimension())) {
                    presentDims.add(filter.getDimension().trim());
                }
            }
        }
        for (String metricCode : metricCodes) {
            List<DslMetricDimension> requiredRelations =
                    metaDataService.getMetricDimensionsByMetricCode(metricCode);
            if (requiredRelations == null || requiredRelations.isEmpty()) {
                continue;
            }
            for (DslMetricDimension md : requiredRelations) {
                if (md != null && Boolean.TRUE.equals(md.getIsRequired())
                        && !isBlank(md.getDimensionCode())
                        && !presentDims.contains(md.getDimensionCode())) {
                    errors.add("指标[" + metricCode + "]缺少必选维度: " + md.getDimensionCode());
                }
            }
        }
    }

    private void validateMetricDimensionCompat(SemanticQueryDSL dsl,
                                               List<String> metricCodes,
                                               List<String> errors) {
        if (metricCodes.isEmpty() || dsl.getDimensions() == null) {
            return;
        }
        for (String metricCode : metricCodes) {
            for (String dimCode : dsl.getDimensions()) {
                DslMetricDimension relation =
                        metaDataService.getMetricDimension(metricCode, dimCode);
                if (relation == null) {
                    if (strictMetricDimension) {
                        errors.add("指标[" + metricCode + "]与维度[" + dimCode
                                + "]未在 dsl_metric_dimension 中声明兼容关系（严格模式已拦截）");
                    } else {
                        log.warn("指标与维度可能不兼容或未配置: metric={}, dimension={}",
                                metricCode, dimCode);
                    }
                }
            }
        }
    }

    private void validateFilters(SemanticQueryDSL dsl,
                                 String resolvedEntity,
                                 List<String> errors) {
        if (dsl.getFilters() == null) {
            return;
        }
        for (SemanticFilter filter : dsl.getFilters()) {
            if (filter == null) {
                continue;
            }
            String op = filter.resolvedOperator();
            if (!SemanticFilter.VALID_OPERATORS.contains(op)) {
                errors.add("不支持的过滤操作符: " + filter.getOperator());
                continue;
            }

            String targetCode = filter.resolveTargetCode();
            if (isBlank(targetCode)) {
                errors.add("过滤条件缺少dimension或attribute");
                continue;
            }

            DslDimension dim = null;
            DslAttribute attr = null;
            if (!filter.isAttributeFilter() && !targetCode.contains(".")) {
                dim = metaDataService.getDimensionByCode(targetCode);
            }
            if (dim == null) {
                String attrCode = !isBlank(filter.getAttribute())
                        ? filter.getAttribute().trim()
                        : targetCode;
                AttributeLookup lookup = resolveAttribute(attrCode, resolvedEntity);
                if (lookup.ambiguous()) {
                    errors.add(lookup.ambiguityMessage(attrCode));
                    continue;
                }
                attr = lookup.attribute();
                if (attr != null && Boolean.FALSE.equals(attr.getIsQueryable())) {
                    errors.add("属性不允许用于过滤: " + attrCode);
                    continue;
                }
            }
            if (dim == null && attr == null) {
                errors.add((filter.isAttributeFilter() ? "过滤属性不存在: " : "过滤维度不存在: ")
                        + targetCode);
                continue;
            }

            List<String> candidateValues = extractFilterValues(filter, op, targetCode, errors);
            if (candidateValues == null) {
                continue;
            }

            if (dim != null && ENUM_CHECK_OPERATORS.contains(op)) {
                List<DslDimensionValue> enumValues =
                        metaDataService.getDimensionValuesByCodes(List.of(dim.getDimensionCode()));
                if (enumValues != null && !enumValues.isEmpty()) {
                    for (String val : candidateValues) {
                        boolean valueValid = enumValues.stream().anyMatch(v ->
                                val.equals(v.getValueCode())
                                        || val.equals(v.getValueName())
                                        || val.equals(v.getPhysicalValue()));
                        if (!valueValid) {
                            errors.add("过滤值不存在: dimension=" + dim.getDimensionCode()
                                    + ", value=" + val);
                        }
                    }
                }
            }
        }
    }

    private List<String> extractFilterValues(SemanticFilter filter,
                                             String op,
                                             String targetCode,
                                             List<String> errors) {
        if ("IS_NULL".equals(op) || "IS_NOT_NULL".equals(op)) {
            return List.of();
        }
        if ("BETWEEN".equals(op)) {
            List<String> vals = filter.getValues();
            if (vals == null || vals.size() != 2
                    || isBlank(vals.get(0)) || isBlank(vals.get(1))) {
                errors.add("BETWEEN 操作符必须提供2个非空值: " + targetCode);
                return null;
            }
            return List.of(vals.get(0).trim(), vals.get(1).trim());
        }
        if ("IN".equals(op) || "NOT_IN".equals(op)) {
            List<String> nonBlank = new ArrayList<>();
            if (filter.getValues() != null) {
                for (String v : filter.getValues()) {
                    if (!isBlank(v)) {
                        nonBlank.add(v.trim());
                    }
                }
            }
            if (nonBlank.isEmpty() && !isBlank(filter.getValue())) {
                nonBlank.add(filter.getValue().trim());
            }
            if (nonBlank.isEmpty()) {
                errors.add(op + " 操作符至少需要1个非空值: " + targetCode);
                return null;
            }
            return nonBlank;
        }
        if (isBlank(filter.getValue())) {
            errors.add("过滤值不能为空: dimension=" + targetCode);
            return null;
        }
        return List.of(filter.getValue().trim());
    }

    private void validatePresetFilters(SemanticQueryDSL dsl, List<String> errors) {
        if (dsl.getPresetFilters() == null || dsl.getPresetFilters().isEmpty()) {
            return;
        }
        for (String filterCode : dsl.getPresetFilters()) {
            if (isBlank(filterCode)) {
                continue;
            }
            DslFilter f = metaDataService.getFilterByCode(filterCode.trim());
            if (f == null) {
                errors.add("命名业务过滤规则不存在: " + filterCode);
            } else if (f.isRowPermissionScope()) {
                errors.add("行级权限过滤规则由系统自动注入，禁止在 presetFilters 中手动指定: " + filterCode);
            }
        }
    }

    private void validateHaving(SemanticQueryDSL dsl,
                                List<String> metricCodes,
                                String resolvedEntity,
                                List<String> errors) {
        if (dsl.getHaving() == null || dsl.getHaving().isEmpty()) {
            return;
        }
        if (metricCodes.isEmpty()) {
            errors.add("使用 having 时必须指定至少一个指标");
            return;
        }
        for (SemanticHaving h : dsl.getHaving()) {
            if (h == null) {
                continue;
            }
            DslMetric havingMetric = isBlank(h.getMetric())
                    ? null
                    : metaDataService.getMetricByCode(h.getMetric().trim());
            if (havingMetric == null) {
                errors.add("HAVING 指标不存在: " + h.getMetric());
            } else if (resolvedEntity != null
                    && !isBlank(havingMetric.getEntityCode())
                    && !resolvedEntity.equals(havingMetric.getEntityCode())) {
                errors.add("HAVING 指标[" + h.getMetric().trim() + "]属于实体["
                        + havingMetric.getEntityCode() + "]，与主实体[" + resolvedEntity + "]不一致");
            }
            String op = h.getOperator() == null
                    ? ""
                    : h.getOperator().trim().toUpperCase(Locale.ROOT);
            if (!HAVING_OPERATORS.contains(op)) {
                errors.add("不支持的 HAVING 操作符: " + h.getOperator());
            }
            if (isBlank(h.getValue())) {
                errors.add("HAVING 阈值不能为空");
            } else {
                try {
                    new BigDecimal(h.getValue().trim());
                } catch (NumberFormatException e) {
                    errors.add("HAVING 阈值必须为数值: " + h.getValue());
                }
            }
        }
    }

    private void validateOrderBy(SemanticQueryDSL dsl,
                                 List<String> metricCodes,
                                 String resolvedEntity,
                                 List<String> errors) {
        if (dsl.getOrderBy() == null || dsl.getOrderBy().isEmpty()) {
            return;
        }
        boolean isAggregateQuery = !metricCodes.isEmpty();
        Set<String> allowedAggregateOrderFields = new HashSet<>(metricCodes);
        if (dsl.getDimensions() != null) {
            dsl.getDimensions().stream()
                    .filter(d -> !isBlank(d))
                    .map(String::trim)
                    .forEach(allowedAggregateOrderFields::add);
        }
        if (dsl.getAttributes() != null) {
            dsl.getAttributes().stream()
                    .filter(a -> !isBlank(a))
                    .map(String::trim)
                    .forEach(allowedAggregateOrderFields::add);
        }
        if (dsl.getTimeDimension() != null) {
            allowedAggregateOrderFields.add(dsl.getTimeDimension().resolvedAlias());
            if (!isBlank(dsl.getTimeDimension().getField())) {
                allowedAggregateOrderFields.add(dsl.getTimeDimension().getField().trim());
            }
        }

        for (SemanticOrderBy orderBy : dsl.getOrderBy()) {
            if (orderBy == null) {
                continue;
            }
            if (!isBlank(orderBy.getDirection())) {
                String dir = orderBy.getDirection().trim().toUpperCase(Locale.ROOT);
                if (!"ASC".equals(dir) && !"DESC".equals(dir)) {
                    errors.add("排序方向仅支持 ASC 或 DESC: " + orderBy.getDirection());
                }
            }
            if (isBlank(orderBy.getField())) {
                errors.add("排序字段不能为空");
                continue;
            }
            String field = orderBy.getField().trim();
            if (isAggregateQuery) {
                if (allowedAggregateOrderFields.contains(field)) {
                    continue;
                }
                boolean knownMetadata = metaDataService.getMetricByCode(field) != null
                        || metaDataService.getDimensionByCode(field) != null
                        || resolveAttribute(field, resolvedEntity).attribute() != null;
                if (knownMetadata) {
                    errors.add("聚合查询的 ORDER BY 字段[" + field + "]必须在已选指标、分组维度或时间维度中");
                } else {
                    errors.add("排序字段不存在: " + field);
                }
                continue;
            }

            if (dsl.getTimeDimension() != null
                    && (field.equals(dsl.getTimeDimension().resolvedAlias())
                    || field.equals(dsl.getTimeDimension().getField()))) {
                continue;
            }
            if (!field.contains(".") && metaDataService.getDimensionByCode(field) != null) {
                continue;
            }
            AttributeLookup lookup = resolveAttribute(field, resolvedEntity);
            if (lookup.ambiguous()) {
                errors.add(lookup.ambiguityMessage(field));
            } else if (lookup.attribute() == null) {
                errors.add("排序字段不存在: " + field);
            }
        }
    }

    private void validateLimit(SemanticQueryDSL dsl, List<String> errors) {
        if (dsl.getLimit() != null && dsl.getLimit() <= 0) {
            errors.add("limit 必须大于 0");
        }
    }

    private Map<String, DslDimension> loadAllDimensionsMap() {
        Map<String, DslDimension> dimMap = new HashMap<>();
        List<DslDimension> allDims = metaDataService.getAllDimensions();
        if (allDims != null) {
            for (DslDimension dim : allDims) {
                if (dim != null && dim.getDimensionCode() != null) {
                    dimMap.put(dim.getDimensionCode(), dim);
                }
            }
        }
        return dimMap;
    }

    /**
     * Resolves an attribute reference supporting both {@code entity.attribute} and bare {@code attribute}.
     * Detects cross-table duplicate attribute codes when unqualified.
     */
    private AttributeLookup resolveAttribute(String attrRef, String preferredEntity) {
        if (isBlank(attrRef)) {
            return new AttributeLookup(null, List.of());
        }
        String trimmed = attrRef.trim();
        int dot = trimmed.indexOf('.');
        if (dot > 0 && dot < trimmed.length() - 1) {
            String explicitEntity = trimmed.substring(0, dot).trim();
            String bareCode = trimmed.substring(dot + 1).trim();
            List<DslAttribute> attrs = metaDataService.getAttributesByEntityCode(explicitEntity);
            if (attrs != null) {
                for (DslAttribute a : attrs) {
                    if (a != null && bareCode.equals(a.getAttributeCode())) {
                        return new AttributeLookup(a, List.of(explicitEntity));
                    }
                }
            }
            return new AttributeLookup(null, List.of());
        }

        List<DslAttribute> matches = new ArrayList<>();
        Set<String> visitedEntities = new LinkedHashSet<>();
        if (!isBlank(preferredEntity)) {
            visitedEntities.add(preferredEntity);
            collectMatchingAttributes(preferredEntity, trimmed, matches);
        }
        List<DslEntity> allEntities = metaDataService.getAllEntities();
        if (allEntities != null) {
            for (DslEntity entity : allEntities) {
                if (entity == null || isBlank(entity.getEntityCode())
                        || !visitedEntities.add(entity.getEntityCode())) {
                    continue;
                }
                collectMatchingAttributes(entity.getEntityCode(), trimmed, matches);
            }
        }
        if (matches.isEmpty()) {
            return new AttributeLookup(null, List.of());
        }
        if (matches.size() == 1) {
            return new AttributeLookup(matches.get(0), List.of(matches.get(0).getEntityCode()));
        }
        List<String> entityCodes = matches.stream()
                .map(DslAttribute::getEntityCode)
                .distinct()
                .toList();
        if (entityCodes.size() > 1) {
            return new AttributeLookup(null, entityCodes);
        }
        return new AttributeLookup(matches.get(0), entityCodes);
    }

    private void collectMatchingAttributes(String entityCode,
                                           String bareAttrCode,
                                           List<DslAttribute> matches) {
        List<DslAttribute> attrs = metaDataService.getAttributesByEntityCode(entityCode);
        if (attrs == null) {
            return;
        }
        for (DslAttribute a : attrs) {
            if (a != null && bareAttrCode.equals(a.getAttributeCode())) {
                matches.add(a);
                return;
            }
        }
    }

    private record AttributeLookup(DslAttribute attribute, List<String> matchedEntities) {
        boolean ambiguous() {
            return attribute == null && matchedEntities != null && matchedEntities.size() > 1;
        }

        String ambiguityMessage(String attrCode) {
            return "属性编码存在跨表歧义[" + attrCode + "]，属于多个实体" + matchedEntities
                    + "，请使用 entity.attribute 格式明确指定（例如 "
                    + matchedEntities.get(0) + "." + attrCode + "）";
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public record ValidationResult(boolean valid, List<String> errors) {}
}
