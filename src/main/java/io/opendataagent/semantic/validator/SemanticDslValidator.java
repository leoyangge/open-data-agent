package io.opendataagent.semantic.validator;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticFilter;
import io.opendataagent.model.dto.dsl.SemanticHaving;
import io.opendataagent.model.dto.dsl.SemanticOrderBy;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslMetricDimension;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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

    private final IDslMetaDataService metaDataService;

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
        validateAttributes(dsl, resolvedEntity, errors);
        validateRequiredMetricDimensions(dsl, metricCodes, errors);
        warnMetricDimensionCompat(dsl, metricCodes);
        validateFilters(dsl, resolvedEntity, errors);
        validateHaving(dsl, metricCodes, errors);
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
                if (dsl.getDimensions() == null || dsl.getDimensions().isEmpty()) {
                    errors.add("DIMENSION_ANALYSIS意图必须指定至少一个dimension");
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
            DslAttribute attr = findAttribute(attrCode.trim(), resolvedEntity);
            if (attr == null) {
                errors.add("属性不存在: " + attrCode);
            } else if (Boolean.FALSE.equals(attr.getIsQueryable())) {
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

    private void warnMetricDimensionCompat(SemanticQueryDSL dsl, List<String> metricCodes) {
        if (metricCodes.isEmpty() || dsl.getDimensions() == null) {
            return;
        }
        for (String metricCode : metricCodes) {
            for (String dimCode : dsl.getDimensions()) {
                DslMetricDimension relation =
                        metaDataService.getMetricDimension(metricCode, dimCode);
                if (relation == null) {
                    log.warn("指标与维度可能不兼容或未配置: metric={}, dimension={}",
                            metricCode, dimCode);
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
            if (!filter.isAttributeFilter()) {
                dim = metaDataService.getDimensionByCode(targetCode);
            }
            if (dim == null) {
                String attrCode = !isBlank(filter.getAttribute())
                        ? filter.getAttribute().trim()
                        : targetCode;
                attr = findAttribute(attrCode, resolvedEntity);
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

    private void validateHaving(SemanticQueryDSL dsl,
                                List<String> metricCodes,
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
            if (isBlank(h.getMetric())
                    || metaDataService.getMetricByCode(h.getMetric().trim()) == null) {
                errors.add("HAVING 指标不存在: " + h.getMetric());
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
            boolean validField = metricCodes.contains(field)
                    || metaDataService.getMetricByCode(field) != null
                    || metaDataService.getDimensionByCode(field) != null
                    || findAttribute(field, resolvedEntity) != null;
            if (!validField) {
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

    private DslAttribute findAttribute(String attrCode, String preferredEntity) {
        if (!isBlank(preferredEntity)) {
            List<DslAttribute> attrs = metaDataService.getAttributesByEntityCode(preferredEntity);
            if (attrs != null) {
                for (DslAttribute a : attrs) {
                    if (a != null && attrCode.equals(a.getAttributeCode())) {
                        return a;
                    }
                }
            }
        }
        List<DslEntity> allEntities = metaDataService.getAllEntities();
        if (allEntities != null) {
            for (DslEntity entity : allEntities) {
                if (entity == null || isBlank(entity.getEntityCode())
                        || entity.getEntityCode().equals(preferredEntity)) {
                    continue;
                }
                List<DslAttribute> attrs =
                        metaDataService.getAttributesByEntityCode(entity.getEntityCode());
                if (attrs != null) {
                    for (DslAttribute a : attrs) {
                        if (a != null && attrCode.equals(a.getAttributeCode())) {
                            return a;
                        }
                    }
                }
            }
        }
        return null;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public record ValidationResult(boolean valid, List<String> errors) {}
}
