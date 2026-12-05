package io.opendataagent.semantic.analysis;

import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticOrderBy;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslMetricDimension;
import io.opendataagent.semantic.enricher.SemanticDslEnricher;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.tools.SqlExecuteTool;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic multi-dimension root-cause drill-down service (PostgreSQL).
 * <p>
 * Runs 100% through {@link SemanticDslEnricher} + {@link DslTranslator} + {@link SqlExecuteTool},
 * guaranteeing read-only execution, BFS JOINs, fan-out protection, and full SYSTEM / ROW_PERMISSION RLS enforcement.
 */
@Slf4j
@Service
public class RootCauseAnalysisService {

    private static final int MAX_DRILL_DIMENSIONS = 4;
    private static final int TOP_SEGMENTS_PER_DIM = 3;

    private final IDslMetaDataService metaDataService;
    private final SemanticDslEnricher enricher;
    private final BusinessDataSourceRouter dataSourceRouter;
    private final SqlExecuteTool sqlExecuteTool;

    public RootCauseAnalysisService(
            IDslMetaDataService metaDataService,
            SemanticDslEnricher enricher,
            BusinessDataSourceRouter dataSourceRouter,
            SqlExecuteTool sqlExecuteTool) {
        this.metaDataService = metaDataService;
        this.enricher = enricher;
        this.dataSourceRouter = dataSourceRouter;
        this.sqlExecuteTool = sqlExecuteTool;
    }

    @Data
    public static class DriverItem {
        private String segmentValue;
        private BigDecimal metricValue;
        private BigDecimal deltaFromBaseline;
    }

    @Data
    public static class DimensionDrilldown {
        private String dimensionCode;
        private String dimensionName;
        private List<DriverItem> topDrivers = new ArrayList<>();
    }

    @Data
    public static class RootCauseReport {
        private String metricCode;
        private String metricName;
        private String direction; // LOW_ANOMALY | HIGH_ANOMALY
        private BigDecimal baselineValue;
        private List<DimensionDrilldown> drilldowns = new ArrayList<>();

        public String toMarkdownSummary() {
            StringBuilder sb = new StringBuilder();
            sb.append("### 异常归因多维下钻结果：").append(metricName)
                    .append(" (").append(metricCode).append(")\n");
            sb.append("- 诊断方向: ")
                    .append("LOW_ANOMALY".equals(direction) ? "排查偏低/下降异常源头" : "排查偏高/飙升异常源头")
                    .append("\n");
            if (baselineValue != null) {
                sb.append("- 整体基线值: ").append(baselineValue).append("\n");
            }
            if (drilldowns.isEmpty()) {
                sb.append("- 未找到可下钻的有效维度数据。\n");
                return sb.toString();
            }
            for (DimensionDrilldown d : drilldowns) {
                sb.append("\n**按维度「").append(d.getDimensionName()).append("」拆解 Top 异常项：**\n");
                for (DriverItem item : d.getTopDrivers()) {
                    sb.append("- ").append(item.getSegmentValue())
                            .append(": ").append(item.getMetricValue());
                    if (item.getDeltaFromBaseline() != null) {
                        String sign = item.getDeltaFromBaseline().compareTo(BigDecimal.ZERO) > 0 ? "+" : "";
                        sb.append(" (相对基线 ").append(sign).append(item.getDeltaFromBaseline()).append(")");
                    }
                    sb.append("\n");
                }
            }
            return sb.toString();
        }
    }

    public RootCauseReport analyze(
            String metricCodeOrName,
            String directionHint,
            String timeRangePreset,
            String domainCode,
            Map<String, String> userContext) {
        DslMetric metric = resolveMetric(metricCodeOrName, domainCode);
        if (metric == null) {
            throw new IllegalArgumentException("未找到可归因的目标指标: " + metricCodeOrName);
        }
        String direction = resolveDirection(directionHint, metric);
        String sortDir = "LOW_ANOMALY".equals(direction) ? "ASC" : "DESC";

        DslCandidate fullCandidate = buildCandidate(metric, domainCode);
        Map<String, String> safeUserCtx = userContext == null ? Map.of() : userContext;
        SemanticTimeRange timeRange = buildOptionalTimeRange(timeRangePreset);

        RootCauseReport report = new RootCauseReport();
        report.setMetricCode(metric.getMetricCode());
        report.setMetricName(metric.getMetricName());
        report.setDirection(direction);

        // 1. Overall baseline
        BigDecimal baseline = queryBaseline(metric, timeRange, fullCandidate, safeUserCtx);
        report.setBaselineValue(baseline);

        // 2. Drill down across top compatible dimensions
        List<DslDimension> dims = selectDrillDimensions(metric, fullCandidate);
        for (DslDimension dim : dims) {
            try {
                DimensionDrilldown dd = queryDimensionDrilldown(
                        metric, dim, sortDir, timeRange, baseline, fullCandidate, safeUserCtx);
                if (!dd.getTopDrivers().isEmpty()) {
                    report.getDrilldowns().add(dd);
                }
            } catch (Exception e) {
                log.debug("[RootCause] 跳过不可下钻维度 {}: {}", dim.getDimensionCode(), e.getMessage());
            }
        }
        return report;
    }

    private BigDecimal queryBaseline(
            DslMetric metric,
            SemanticTimeRange timeRange,
            DslCandidate candidate,
            Map<String, String> userContext) {
        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity(metric.getEntityCode());
        dsl.setMetric(metric.getMetricCode());
        dsl.setTimeRange(timeRange);
        List<Map<String, Object>> rows = executeDsl(dsl, candidate, userContext);
        if (rows.isEmpty()) {
            return null;
        }
        return toBigDecimal(rows.get(0).get(metric.getMetricCode()));
    }

    private DimensionDrilldown queryDimensionDrilldown(
            DslMetric metric,
            DslDimension dim,
            String sortDir,
            SemanticTimeRange timeRange,
            BigDecimal baseline,
            DslCandidate candidate,
            Map<String, String> userContext) {
        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity(metric.getEntityCode());
        dsl.setMetric(metric.getMetricCode());
        dsl.setDimensions(List.of(dim.getDimensionCode()));
        dsl.setTimeRange(timeRange);
        SemanticOrderBy ob = new SemanticOrderBy();
        ob.setField(metric.getMetricCode());
        ob.setDirection(sortDir);
        dsl.setOrderBy(List.of(ob));
        dsl.setLimit(TOP_SEGMENTS_PER_DIM);

        List<Map<String, Object>> rows = executeDsl(dsl, candidate, userContext);
        DimensionDrilldown dd = new DimensionDrilldown();
        dd.setDimensionCode(dim.getDimensionCode());
        dd.setDimensionName(dim.getDimensionName() != null ? dim.getDimensionName() : dim.getDimensionCode());
        for (Map<String, Object> row : rows) {
            Object seg = row.get(dim.getDimensionCode());
            BigDecimal val = toBigDecimal(row.get(metric.getMetricCode()));
            if (seg == null || val == null) {
                continue;
            }
            DriverItem item = new DriverItem();
            item.setSegmentValue(String.valueOf(seg));
            item.setMetricValue(val);
            if (baseline != null) {
                item.setDeltaFromBaseline(val.subtract(baseline).setScale(2, RoundingMode.HALF_UP));
            }
            dd.getTopDrivers().add(item);
        }
        return dd;
    }

    private List<Map<String, Object>> executeDsl(
            SemanticQueryDSL dsl,
            DslCandidate candidate,
            Map<String, String> userContext) {
        EnrichedQueryDSL enriched = enricher.enrich(dsl, candidate, userContext);
        DslTranslator translator = dataSourceRouter.resolveTranslator(enriched.getDatasourceCode());
        DslTranslator.TranslatedSql translated = translator.translate(enriched);
        return sqlExecuteTool.executeSql(
                enriched.getDatasourceCode(), translated.sql(), translated.parameters());
    }

    private DslMetric resolveMetric(String codeOrName, String domainCode) {
        if (codeOrName == null || codeOrName.isBlank()) {
            return null;
        }
        String q = codeOrName.trim();
        DslMetric exact = metaDataService.getMetricByCode(q);
        if (exact != null) {
            return exact;
        }
        List<DslMetric> all = metaDataService.getAllMetrics();
        if (all == null) {
            return null;
        }
        Set<String> domainEntities = resolveDomainEntityCodes(domainCode);
        for (DslMetric m : all) {
            if (m == null) {
                continue;
            }
            if (domainEntities != null && !domainEntities.contains(m.getEntityCode())) {
                continue;
            }
            if (q.equalsIgnoreCase(m.getMetricCode())
                    || (m.getMetricName() != null && m.getMetricName().equalsIgnoreCase(q))) {
                return m;
            }
        }
        for (DslMetric m : all) {
            if (m == null) {
                continue;
            }
            if (domainEntities != null && !domainEntities.contains(m.getEntityCode())) {
                continue;
            }
            if (m.getMetricName() != null && (m.getMetricName().contains(q) || q.contains(m.getMetricName()))) {
                return m;
            }
        }
        return null;
    }

    private List<DslDimension> selectDrillDimensions(DslMetric metric, DslCandidate candidate) {
        List<DslDimension> allDims = candidate.getDimensions() == null ? List.of() : candidate.getDimensions();
        Set<String> preferredCodes = new LinkedHashSet<>();
        List<DslMetricDimension> compat = metaDataService.getMetricDimensionsByMetricCode(metric.getMetricCode());
        if (compat != null) {
            for (DslMetricDimension md : compat) {
                if (md != null && md.getDimensionCode() != null) {
                    preferredCodes.add(md.getDimensionCode());
                }
            }
        }
        List<DslDimension> selected = new ArrayList<>();
        for (String code : preferredCodes) {
            allDims.stream()
                    .filter(d -> d != null && code.equals(d.getDimensionCode())
                            && !Boolean.FALSE.equals(d.getIsQueryable()))
                    .findFirst()
                    .ifPresent(selected::add);
            if (selected.size() >= MAX_DRILL_DIMENSIONS) {
                return selected;
            }
        }
        if (selected.isEmpty()) {
            for (DslDimension d : allDims) {
                if (d != null && !Boolean.FALSE.equals(d.getIsQueryable())) {
                    selected.add(d);
                    if (selected.size() >= MAX_DRILL_DIMENSIONS) {
                        break;
                    }
                }
            }
        }
        return selected;
    }

    private DslCandidate buildCandidate(DslMetric targetMetric, String domainCode) {
        DslCandidate c = new DslCandidate();
        List<DslEntity> entities = metaDataService.getAllEntities();
        Set<String> domainEntities = resolveDomainEntityCodes(domainCode);
        if (entities != null) {
            if (domainEntities != null) {
                entities = entities.stream()
                        .filter(e -> e != null && domainEntities.contains(e.getEntityCode()))
                        .toList();
            }
            c.setEntities(entities);
        }
        c.setMetrics(List.of(targetMetric));
        List<DslDimension> dims = metaDataService.getAllDimensions();
        if (dims != null && domainEntities != null) {
            dims = dims.stream()
                    .filter(d -> d != null && domainEntities.contains(d.getEntityCode()))
                    .toList();
        }
        c.setDimensions(dims == null ? List.of() : dims);
        c.setRelations(metaDataService.getAllRelations());
        return c;
    }

    private Set<String> resolveDomainEntityCodes(String domainCode) {
        if (domainCode == null || domainCode.isBlank()) {
            return null;
        }
        List<DslEntity> entities = metaDataService.getAllEntities();
        if (entities == null) {
            return null;
        }
        String target = domainCode.trim();
        Set<String> codes = new LinkedHashSet<>();
        for (DslEntity e : entities) {
            if (e != null && target.equalsIgnoreCase(e.resolvedDomainCode())) {
                codes.add(e.getEntityCode());
            }
        }
        return codes;
    }

    static String resolveDirection(String hint, DslMetric metric) {
        if (hint != null && !hint.isBlank()) {
            String h = hint.trim().toUpperCase(Locale.ROOT);
            if (h.contains("DROP") || h.contains("LOW") || h.contains("DOWN") || h.contains("降") || h.contains("低")) {
                return "LOW_ANOMALY";
            }
            if (h.contains("SPIKE") || h.contains("HIGH") || h.contains("UP") || h.contains("升") || h.contains("高")) {
                return "HIGH_ANOMALY";
            }
        }
        String name = ((metric.getMetricName() == null ? "" : metric.getMetricName())
                + " " + (metric.getMetricCode() == null ? "" : metric.getMetricCode()))
                .toLowerCase(Locale.ROOT);
        if (name.contains("不良") || name.contains("缺陷") || name.contains("停机")
                || name.contains("故障") || name.contains("延期")
                || name.contains("defect") || name.contains("downtime") || name.contains("fault")) {
            return "HIGH_ANOMALY";
        }
        return "LOW_ANOMALY";
    }

    private static SemanticTimeRange buildOptionalTimeRange(String preset) {
        if (preset == null || preset.isBlank()) {
            return null;
        }
        String norm = preset.trim().toUpperCase(Locale.ROOT);
        if (!SemanticTimeRange.SUPPORTED_PRESETS.contains(norm) || "CUSTOM".equals(norm)) {
            return null;
        }
        SemanticTimeRange tr = new SemanticTimeRange();
        tr.setPreset(norm);
        return tr;
    }

    private static BigDecimal toBigDecimal(Object val) {
        if (val == null) {
            return null;
        }
        if (val instanceof BigDecimal bd) {
            return bd;
        }
        if (val instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        try {
            return new BigDecimal(val.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }
}
