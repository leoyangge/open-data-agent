package io.opendataagent.semantic.analysis;

import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticFilter;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic multi-dimension root-cause drill-down service (PostgreSQL).
 * <p>
 * Runs 100% through {@link SemanticDslEnricher} + {@link DslTranslator} + {@link SqlExecuteTool},
 * guaranteeing read-only execution, BFS JOINs, fan-out protection, AST safety, and full SYSTEM / ROW_PERMISSION RLS enforcement.
 * <p>
 * Supports two statistically sound attribution modes:
 * <ul>
 *   <li><b>Period-over-Period Attribution</b> (when a {@code timeRangePreset} or explicit range is supplied):
 *       computes exact period deltas and contribution shares for additive metrics (SUM/COUNT), and exact first-order
 *       Rate Effect + Mix Effect decomposition ({@code sum(impact_i) == R_cur - R_prev}) for RATIO metrics.</li>
 *   <li><b>Weighted Snapshot Diagnosis</b> (single period / no time window): computes volume-weighted drag
 *       {@code w_i * (R_i - R_overall)} for RATIO metrics (eliminating small-sample noise) and share-of-total /
 *       deviation-from-group-mean for additive metrics.</li>
 * </ul>
 */
@Slf4j
@Service
public class RootCauseAnalysisService {

    private static final int MAX_DRILL_DIMENSIONS = 4;
    private static final int TOP_SEGMENTS_PER_DIM = 3;
    private static final int SCALE_CALC = 6;
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal SMALL_SAMPLE_WEIGHT_PCT = new BigDecimal("2.0");

    private static final String RCA_NUM_CODE = "__rca_num";
    private static final String RCA_DEN_CODE = "__rca_den";

    private static final Pattern RATIO_EXPR_PATTERN = Pattern.compile(
            "(SUM\\s*\\([^)]+\\)).*?/\\s*(?:NULLIF\\s*\\(\\s*)?(SUM\\s*\\([^)]+\\))",
            Pattern.CASE_INSENSITIVE);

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

    public record RatioParts(String numeratorExpr, String denominatorExpr, BigDecimal scaleFactor) {
    }

    @Data
    public static class DriverItem {
        private String segmentValue;
        private BigDecimal metricValue;
        private BigDecimal previousValue;
        /** Primary attribution score: period delta (additive), total pp impact (ratio), or weighted drag / mean delta (snapshot) */
        private BigDecimal deltaFromBaseline;
        /** Raw segment delta from overall baseline (for snapshot ratio reporting) */
        private BigDecimal rawGapFromBaseline;
        /** First-order rate effect w_cur * (R_i,cur - R_i,prev) for RATIO metrics */
        private BigDecimal rateEffect;
        /** First-order volume/mix effect (w_cur - w_prev) * (R_i,prev - R_prev) for RATIO metrics */
        private BigDecimal mixEffect;
        /** Segment volume/denominator weight percentage (0..100) */
        private BigDecimal weightPct;
        /** Percentage contribution to overall delta */
        private BigDecimal contributionPct;
        private boolean smallSample;
    }

    @Data
    public static class DimensionDrilldown {
        private String dimensionCode;
        private String dimensionName;
        private BigDecimal explanatoryScore = BigDecimal.ZERO;
        private List<DriverItem> topDrivers = new ArrayList<>();
    }

    @Data
    public static class RootCauseReport {
        private String metricCode;
        private String metricName;
        private String unit;
        private String polarity;
        /** PERIOD_COMPARISON | SNAPSHOT_WEIGHTED */
        private String analysisMode;
        /** LOW_ANOMALY | HIGH_ANOMALY */
        private String direction;
        /** RATIO_DECOMPOSITION | ADDITIVE_CONTRIBUTION | SNAPSHOT_SIMPLE */
        private String attributionMethod;
        private String currentPeriodLabel;
        private String previousPeriodLabel;
        private BigDecimal baselineValue;
        private BigDecimal previousBaselineValue;
        private BigDecimal overallDelta;
        private List<DimensionDrilldown> drilldowns = new ArrayList<>();

        public String toMarkdownSummary() {
            StringBuilder sb = new StringBuilder();
            String unitSuffix = (unit != null && !unit.isBlank()) ? unit : "";
            sb.append("### 异常归因多维下钻结果：").append(metricName)
                    .append(" (").append(metricCode).append(")\n");
            sb.append("- 归因模式: ").append("PERIOD_COMPARISON".equals(analysisMode)
                    ? "双期变化贡献归因" : "单期加权横向诊断").append("\n");
            sb.append("- 诊断方向: ")
                    .append("LOW_ANOMALY".equals(direction) ? "排查偏低/下降异常源头" : "排查偏高/飙升异常源头")
                    .append("（指标极性: ").append(polarity).append("）\n");
            if (currentPeriodLabel != null && previousPeriodLabel != null) {
                sb.append("- 对比区间: 本期 [").append(currentPeriodLabel)
                        .append("] vs 基期 [").append(previousPeriodLabel).append("]\n");
            }
            if (baselineValue != null) {
                sb.append("- 整体数值: 本期 ").append(baselineValue).append(unitSuffix);
                if (previousBaselineValue != null) {
                    sb.append("，基期 ").append(previousBaselineValue).append(unitSuffix);
                }
                if (overallDelta != null) {
                    sb.append("，整体变化 ").append(signed(overallDelta)).append(unitSuffix);
                }
                sb.append("\n");
            }
            if (drilldowns.isEmpty()) {
                sb.append("- 未找到可下钻的有效维度数据。\n");
                return sb.toString();
            }

            for (DimensionDrilldown d : drilldowns) {
                sb.append("\n**按维度「").append(d.getDimensionName()).append("」拆解 Top 驱动项：**\n");
                for (DriverItem item : d.getTopDrivers()) {
                    sb.append("- **").append(item.getSegmentValue()).append("**: ");
                    if ("PERIOD_COMPARISON".equals(analysisMode) && "RATIO_DECOMPOSITION".equals(attributionMethod)) {
                        sb.append("本期 ").append(item.getMetricValue() != null ? item.getMetricValue() + unitSuffix : "无产出")
                                .append("（基期 ").append(item.getPreviousValue() != null ? item.getPreviousValue() + unitSuffix : "无产出").append("）");
                        if (item.getWeightPct() != null) {
                            sb.append("，产量权重 ").append(item.getWeightPct()).append("%");
                        }
                        if (item.getDeltaFromBaseline() != null) {
                            sb.append(" → **总拉动 ").append(signed(item.getDeltaFromBaseline())).append("pp**");
                            if (item.getRateEffect() != null && item.getMixEffect() != null) {
                                sb.append("（自身变化 ").append(signed(item.getRateEffect()))
                                        .append("pp + 结构影响 ").append(signed(item.getMixEffect())).append("pp");
                                if (item.getContributionPct() != null) {
                                    sb.append("，贡献 ").append(item.getContributionPct()).append("%");
                                }
                                sb.append("）");
                            }
                        }
                    } else if ("PERIOD_COMPARISON".equals(analysisMode)) {
                        sb.append("本期 ").append(item.getMetricValue()).append(unitSuffix)
                                .append("（基期 ").append(item.getPreviousValue()).append(unitSuffix).append("）");
                        if (item.getDeltaFromBaseline() != null) {
                            sb.append("，变化 ").append(signed(item.getDeltaFromBaseline())).append(unitSuffix);
                        }
                        if (item.getContributionPct() != null) {
                            sb.append("（占整体变化 ").append(item.getContributionPct()).append("%）");
                        }
                    } else if ("RATIO_DECOMPOSITION".equals(attributionMethod)) {
                        sb.append(item.getMetricValue()).append(unitSuffix);
                        if (item.getWeightPct() != null) {
                            sb.append("（权重 ").append(item.getWeightPct()).append("%）");
                        }
                        if (item.getRawGapFromBaseline() != null) {
                            sb.append("，相对整体 ").append(signed(item.getRawGapFromBaseline())).append("pp");
                        }
                        if (item.getDeltaFromBaseline() != null) {
                            sb.append("，加权拉动 ").append(signed(item.getDeltaFromBaseline())).append("pp");
                        }
                    } else if ("ADDITIVE_CONTRIBUTION".equals(attributionMethod)) {
                        sb.append(item.getMetricValue()).append(unitSuffix);
                        if (item.getWeightPct() != null) {
                            sb.append("（占总量 ").append(item.getWeightPct()).append("%）");
                        }
                        if (item.getDeltaFromBaseline() != null) {
                            sb.append("，相对组均值 ").append(signed(item.getDeltaFromBaseline())).append(unitSuffix);
                        }
                    } else {
                        sb.append(item.getMetricValue()).append(unitSuffix);
                        if (item.getDeltaFromBaseline() != null) {
                            sb.append("（相对基线 ").append(signed(item.getDeltaFromBaseline())).append(unitSuffix).append("）");
                        }
                    }
                    if (item.isSmallSample()) {
                        sb.append(" [小样本]");
                    }
                    sb.append("\n");
                }
            }
            if ("SNAPSHOT_WEIGHTED".equals(analysisMode) && "ADDITIVE_CONTRIBUTION".equals(attributionMethod)
                    && "LOW_ANOMALY".equals(direction)) {
                sb.append("\n> 提示：当前为单期横向诊断；如需精准定位环比/同比下降元凶，请补充时间窗口（如 `LAST_7_DAYS` / `THIS_MONTH`）。\n");
            }
            return sb.toString();
        }

        private static String signed(BigDecimal v) {
            if (v == null) {
                return "0";
            }
            return v.compareTo(BigDecimal.ZERO) > 0 ? "+" + v : v.toString();
        }
    }

    public RootCauseReport analyze(
            String metricCodeOrName,
            String directionHint,
            String timeRangePreset,
            String domainCode,
            Map<String, String> userContext) {
        return analyze(metricCodeOrName, directionHint, timeRangePreset, "MOM", null, null, null, domainCode, userContext);
    }

    public RootCauseReport analyze(
            String metricCodeOrName,
            String directionHint,
            String timeRangePreset,
            String compareMode,
            String filterDimension,
            String filterValue,
            String anchorDate,
            String domainCode,
            Map<String, String> userContext) {
        DslMetric metric = resolveMetric(metricCodeOrName, domainCode);
        if (metric == null) {
            throw new IllegalArgumentException("未找到可归因的目标指标: " + metricCodeOrName);
        }

        DslCandidate fullCandidate = buildCandidate(metric, domainCode);
        Map<String, String> safeUserCtx = userContext == null ? Map.of() : userContext;
        SemanticTimeRange timeRange = buildOptionalTimeRange(timeRangePreset, anchorDate);
        String normCompareMode = (compareMode != null && "YOY".equalsIgnoreCase(compareMode.trim())) ? "YOY" : "MOM";

        List<SemanticFilter> contextFilters = buildContextFilters(filterDimension, filterValue);
        List<DslDimension> dims = selectDrillDimensions(metric, fullCandidate, filterDimension);

        RatioParts ratioParts = resolveRatioParts(metric);
        boolean additive = isAdditiveMetric(metric);

        RootCauseReport report = new RootCauseReport();
        report.setMetricCode(metric.getMetricCode());
        report.setMetricName(metric.getMetricName() != null ? metric.getMetricName() : metric.getMetricCode());
        report.setUnit(metric.getUnit());
        report.setPolarity(metric.resolvedPolarity());

        if (timeRange != null) {
            runPeriodComparisonAnalysis(
                    metric, directionHint, timeRange, normCompareMode,
                    ratioParts, additive, dims, contextFilters, fullCandidate, safeUserCtx, report);
        } else {
            runSnapshotAnalysis(
                    metric, directionHint, ratioParts, additive,
                    dims, contextFilters, fullCandidate, safeUserCtx, report);
        }

        // Rank dimensions by explanatory score (highest explanatory power first)
        report.getDrilldowns().sort(Comparator.comparing(
                DimensionDrilldown::getExplanatoryScore,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return report;
    }

    // =========================================================================
    // Mode A: Period-over-Period Contribution Analysis
    // =========================================================================

    private void runPeriodComparisonAnalysis(
            DslMetric metric,
            String directionHint,
            SemanticTimeRange timeRange,
            String compareMode,
            RatioParts ratioParts,
            boolean additive,
            List<DslDimension> dims,
            List<SemanticFilter> contextFilters,
            DslCandidate candidate,
            Map<String, String> userContext,
            RootCauseReport report) {
        report.setAnalysisMode("PERIOD_COMPARISON");
        SemanticTimeRange.DateBounds curBounds = timeRange.resolveBounds();
        SemanticTimeRange.DateBounds prevBounds = curBounds.shiftPrevious(timeRange.normalizedPreset(), compareMode);
        report.setCurrentPeriodLabel(formatBounds(curBounds));
        report.setPreviousPeriodLabel(formatBounds(prevBounds));

        SemanticTimeRange curRange = toCustomRange(curBounds, timeRange.getField());
        SemanticTimeRange prevRange = toCustomRange(prevBounds, timeRange.getField());

        if (ratioParts != null) {
            report.setAttributionMethod("RATIO_DECOMPOSITION");
            DslCandidate ratioCand = withSyntheticRatioMetrics(candidate, metric, ratioParts);
            NumDen curOverall = queryOverallNumDen(metric, curRange, contextFilters, ratioCand, userContext);
            NumDen prevOverall = queryOverallNumDen(metric, prevRange, contextFilters, ratioCand, userContext);

            BigDecimal rCur = curOverall.rate(ratioParts.scaleFactor());
            BigDecimal rPrev = prevOverall.rate(ratioParts.scaleFactor());
            BigDecimal overallDelta = (rCur != null && rPrev != null)
                    ? rCur.subtract(rPrev).setScale(2, RoundingMode.HALF_UP)
                    : null;

            String direction = resolveDirection(directionHint, metric, overallDelta);
            report.setDirection(direction);
            report.setBaselineValue(rCur != null ? rCur.setScale(2, RoundingMode.HALF_UP) : null);
            report.setPreviousBaselineValue(rPrev != null ? rPrev.setScale(2, RoundingMode.HALF_UP) : null);
            report.setOverallDelta(overallDelta);

            for (DslDimension dim : dims) {
                try {
                    DimensionDrilldown dd = drillRatioPeriodOverPeriod(
                            metric, dim, direction, curRange, prevRange,
                            curOverall, prevOverall, ratioParts.scaleFactor(),
                            contextFilters, ratioCand, userContext);
                    if (!dd.getTopDrivers().isEmpty()) {
                        report.getDrilldowns().add(dd);
                    }
                } catch (Exception e) {
                    log.debug("[RootCause] 跳过不可下钻维度 {}: {}", dim.getDimensionCode(), e.getMessage());
                }
            }
            return;
        }

        // Additive (SUM/COUNT) or general scalar metric period-over-period attribution
        report.setAttributionMethod("ADDITIVE_CONTRIBUTION");
        BigDecimal overallCur = queryScalarMetric(metric, curRange, contextFilters, candidate, userContext);
        BigDecimal overallPrev = queryScalarMetric(metric, prevRange, contextFilters, candidate, userContext);
        BigDecimal safeCur = overallCur != null ? overallCur : BigDecimal.ZERO;
        BigDecimal safePrev = overallPrev != null ? overallPrev : BigDecimal.ZERO;
        BigDecimal overallDelta = (overallCur != null || overallPrev != null)
                ? safeCur.subtract(safePrev).setScale(2, RoundingMode.HALF_UP)
                : null;

        String direction = resolveDirection(directionHint, metric, overallDelta);
        report.setDirection(direction);
        report.setBaselineValue(overallCur != null ? overallCur.setScale(2, RoundingMode.HALF_UP) : null);
        report.setPreviousBaselineValue(overallPrev != null ? overallPrev.setScale(2, RoundingMode.HALF_UP) : null);
        report.setOverallDelta(overallDelta);

        for (DslDimension dim : dims) {
            try {
                DimensionDrilldown dd = drillAdditivePeriodOverPeriod(
                        metric, dim, direction, curRange, prevRange,
                        safeCur, overallDelta, additive, contextFilters, candidate, userContext);
                if (!dd.getTopDrivers().isEmpty()) {
                    report.getDrilldowns().add(dd);
                }
            } catch (Exception e) {
                log.debug("[RootCause] 跳过不可下钻维度 {}: {}", dim.getDimensionCode(), e.getMessage());
            }
        }
    }

    private DimensionDrilldown drillRatioPeriodOverPeriod(
            DslMetric metric,
            DslDimension dim,
            String direction,
            SemanticTimeRange curRange,
            SemanticTimeRange prevRange,
            NumDen curOverall,
            NumDen prevOverall,
            BigDecimal scale,
            List<SemanticFilter> contextFilters,
            DslCandidate ratioCand,
            Map<String, String> userContext) {
        Map<String, NumDen> curMap = queryDimensionNumDen(metric, dim, curRange, contextFilters, ratioCand, userContext);
        Map<String, NumDen> prevMap = queryDimensionNumDen(metric, dim, prevRange, contextFilters, ratioCand, userContext);

        // If baseline query wasn't available separately, derive overall totals directly from segment sums
        BigDecimal totalCurDen = curOverall.den().compareTo(BigDecimal.ZERO) > 0
                ? curOverall.den()
                : sumValues(curMap, NumDen::den);
        BigDecimal totalCurNum = curOverall.den().compareTo(BigDecimal.ZERO) > 0
                ? curOverall.num()
                : sumValues(curMap, NumDen::num);
        BigDecimal totalPrevDen = prevOverall.den().compareTo(BigDecimal.ZERO) > 0
                ? prevOverall.den()
                : sumValues(prevMap, NumDen::den);
        BigDecimal totalPrevNum = prevOverall.den().compareTo(BigDecimal.ZERO) > 0
                ? prevOverall.num()
                : sumValues(prevMap, NumDen::num);

        BigDecimal rCurOverall = safeDivide(totalCurNum.multiply(scale), totalCurDen);
        BigDecimal rPrevOverall = safeDivide(totalPrevNum.multiply(scale), totalPrevDen);
        BigDecimal overallDelta = (rCurOverall != null && rPrevOverall != null)
                ? rCurOverall.subtract(rPrevOverall)
                : null;

        Set<String> allSegments = new LinkedHashSet<>();
        allSegments.addAll(curMap.keySet());
        allSegments.addAll(prevMap.keySet());

        List<DriverItem> allItems = new ArrayList<>();
        for (String seg : allSegments) {
            NumDen cur = curMap.getOrDefault(seg, NumDen.ZERO);
            NumDen prev = prevMap.getOrDefault(seg, NumDen.ZERO);
            if (cur.den().compareTo(BigDecimal.ZERO) <= 0 && prev.den().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal wCur = totalCurDen.compareTo(BigDecimal.ZERO) > 0
                    ? cur.den().divide(totalCurDen, SCALE_CALC, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;
            BigDecimal wPrev = totalPrevDen.compareTo(BigDecimal.ZERO) > 0
                    ? prev.den().divide(totalPrevDen, SCALE_CALC, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;

            BigDecimal rCur = cur.rate(scale);
            BigDecimal rPrev = prev.rate(scale);

            BigDecimal rateEffect;
            BigDecimal mixEffect;
            if (rCur != null && rPrev != null) {
                rateEffect = wCur.multiply(rCur.subtract(rPrev));
                mixEffect = rPrevOverall != null
                        ? wCur.subtract(wPrev).multiply(rPrev.subtract(rPrevOverall))
                        : BigDecimal.ZERO;
            } else if (rCur != null) {
                rateEffect = BigDecimal.ZERO;
                mixEffect = rPrevOverall != null
                        ? wCur.multiply(rCur.subtract(rPrevOverall))
                        : BigDecimal.ZERO;
            } else {
                rateEffect = BigDecimal.ZERO;
                mixEffect = (rPrev != null && rPrevOverall != null)
                        ? wPrev.negate().multiply(rPrev.subtract(rPrevOverall))
                        : BigDecimal.ZERO;
            }
            BigDecimal totalImpact = rateEffect.add(mixEffect);

            DriverItem item = new DriverItem();
            item.setSegmentValue(seg);
            item.setMetricValue(rCur != null ? rCur.setScale(2, RoundingMode.HALF_UP) : null);
            item.setPreviousValue(rPrev != null ? rPrev.setScale(2, RoundingMode.HALF_UP) : null);
            item.setRateEffect(rateEffect.setScale(2, RoundingMode.HALF_UP));
            item.setMixEffect(mixEffect.setScale(2, RoundingMode.HALF_UP));
            item.setDeltaFromBaseline(totalImpact.setScale(2, RoundingMode.HALF_UP));
            BigDecimal weightPct = wCur.multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP);
            item.setWeightPct(weightPct);
            item.setSmallSample(weightPct.compareTo(SMALL_SAMPLE_WEIGHT_PCT) < 0 && wPrev.multiply(HUNDRED).compareTo(SMALL_SAMPLE_WEIGHT_PCT) < 0);
            if (overallDelta != null && overallDelta.abs().compareTo(new BigDecimal("0.0001")) > 0) {
                BigDecimal contrib = totalImpact.multiply(HUNDRED)
                        .divide(overallDelta, 2, RoundingMode.HALF_UP);
                item.setContributionPct(contrib);
            }
            allItems.add(item);
        }

        return buildRankedDrilldown(dim, direction, allItems);
    }

    private DimensionDrilldown drillAdditivePeriodOverPeriod(
            DslMetric metric,
            DslDimension dim,
            String direction,
            SemanticTimeRange curRange,
            SemanticTimeRange prevRange,
            BigDecimal overallCur,
            BigDecimal overallDelta,
            boolean additive,
            List<SemanticFilter> contextFilters,
            DslCandidate candidate,
            Map<String, String> userContext) {
        Map<String, BigDecimal> curMap = queryDimensionScalar(metric, dim, curRange, contextFilters, candidate, userContext);
        Map<String, BigDecimal> prevMap = queryDimensionScalar(metric, dim, prevRange, contextFilters, candidate, userContext);

        Set<String> allSegments = new LinkedHashSet<>();
        allSegments.addAll(curMap.keySet());
        allSegments.addAll(prevMap.keySet());

        List<DriverItem> allItems = new ArrayList<>();
        for (String seg : allSegments) {
            BigDecimal cur = curMap.getOrDefault(seg, BigDecimal.ZERO);
            BigDecimal prev = prevMap.getOrDefault(seg, BigDecimal.ZERO);
            BigDecimal delta = cur.subtract(prev);

            DriverItem item = new DriverItem();
            item.setSegmentValue(seg);
            item.setMetricValue(cur.setScale(2, RoundingMode.HALF_UP));
            item.setPreviousValue(prev.setScale(2, RoundingMode.HALF_UP));
            item.setDeltaFromBaseline(delta.setScale(2, RoundingMode.HALF_UP));
            if (additive && overallCur != null && overallCur.compareTo(BigDecimal.ZERO) > 0) {
                item.setWeightPct(cur.multiply(HUNDRED).divide(overallCur, 2, RoundingMode.HALF_UP));
            }
            if (overallDelta != null && overallDelta.abs().compareTo(new BigDecimal("0.0001")) > 0) {
                item.setContributionPct(delta.multiply(HUNDRED).divide(overallDelta, 2, RoundingMode.HALF_UP));
            }
            allItems.add(item);
        }

        return buildRankedDrilldown(dim, direction, allItems);
    }

    // =========================================================================
    // Mode B: Single-Period Weighted Snapshot Diagnosis
    // =========================================================================

    private void runSnapshotAnalysis(
            DslMetric metric,
            String directionHint,
            RatioParts ratioParts,
            boolean additive,
            List<DslDimension> dims,
            List<SemanticFilter> contextFilters,
            DslCandidate candidate,
            Map<String, String> userContext,
            RootCauseReport report) {
        report.setAnalysisMode("SNAPSHOT_WEIGHTED");
        String direction = resolveDirection(directionHint, metric, null);
        report.setDirection(direction);

        if (ratioParts != null) {
            report.setAttributionMethod("RATIO_DECOMPOSITION");
            DslCandidate ratioCand = withSyntheticRatioMetrics(candidate, metric, ratioParts);
            NumDen overall = queryOverallNumDen(metric, null, contextFilters, ratioCand, userContext);
            BigDecimal overallRate = overall.rate(ratioParts.scaleFactor());
            report.setBaselineValue(overallRate != null ? overallRate.setScale(2, RoundingMode.HALF_UP) : null);

            for (DslDimension dim : dims) {
                try {
                    DimensionDrilldown dd = drillRatioSnapshot(
                            metric, dim, direction, overall, ratioParts.scaleFactor(),
                            contextFilters, ratioCand, userContext);
                    if (!dd.getTopDrivers().isEmpty()) {
                        report.getDrilldowns().add(dd);
                    }
                } catch (Exception e) {
                    log.debug("[RootCause] 跳过不可下钻维度 {}: {}", dim.getDimensionCode(), e.getMessage());
                }
            }
            return;
        }

        BigDecimal baseline = queryScalarMetric(metric, null, contextFilters, candidate, userContext);
        report.setBaselineValue(baseline != null ? baseline.setScale(2, RoundingMode.HALF_UP) : null);
        report.setAttributionMethod(additive ? "ADDITIVE_CONTRIBUTION" : "SNAPSHOT_SIMPLE");

        for (DslDimension dim : dims) {
            try {
                DimensionDrilldown dd = drillScalarSnapshot(
                        metric, dim, direction, baseline, additive, contextFilters, candidate, userContext);
                if (!dd.getTopDrivers().isEmpty()) {
                    report.getDrilldowns().add(dd);
                }
            } catch (Exception e) {
                log.debug("[RootCause] 跳过不可下钻维度 {}: {}", dim.getDimensionCode(), e.getMessage());
            }
        }
    }

    private DimensionDrilldown drillRatioSnapshot(
            DslMetric metric,
            DslDimension dim,
            String direction,
            NumDen overall,
            BigDecimal scale,
            List<SemanticFilter> contextFilters,
            DslCandidate ratioCand,
            Map<String, String> userContext) {
        Map<String, NumDen> segMap = queryDimensionNumDen(metric, dim, null, contextFilters, ratioCand, userContext);
        BigDecimal totalDen = overall.den().compareTo(BigDecimal.ZERO) > 0
                ? overall.den()
                : sumValues(segMap, NumDen::den);
        BigDecimal totalNum = overall.den().compareTo(BigDecimal.ZERO) > 0
                ? overall.num()
                : sumValues(segMap, NumDen::num);
        BigDecimal overallRate = safeDivide(totalNum.multiply(scale), totalDen);
        if (overallRate == null) {
            return emptyDrilldown(dim);
        }

        List<DriverItem> allItems = new ArrayList<>();
        for (Map.Entry<String, NumDen> e : segMap.entrySet()) {
            NumDen nd = e.getValue();
            if (nd.den().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal rate = nd.rate(scale);
            if (rate == null) {
                continue;
            }
            BigDecimal weight = nd.den().divide(totalDen, SCALE_CALC, RoundingMode.HALF_UP);
            BigDecimal rawGap = rate.subtract(overallRate);
            BigDecimal weightedDrag = weight.multiply(rawGap);

            DriverItem item = new DriverItem();
            item.setSegmentValue(e.getKey());
            item.setMetricValue(rate.setScale(2, RoundingMode.HALF_UP));
            item.setRawGapFromBaseline(rawGap.setScale(2, RoundingMode.HALF_UP));
            item.setDeltaFromBaseline(weightedDrag.setScale(2, RoundingMode.HALF_UP));
            BigDecimal weightPct = weight.multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP);
            item.setWeightPct(weightPct);
            item.setSmallSample(weightPct.compareTo(SMALL_SAMPLE_WEIGHT_PCT) < 0);
            allItems.add(item);
        }

        return buildRankedDrilldown(dim, direction, allItems);
    }

    private DimensionDrilldown drillScalarSnapshot(
            DslMetric metric,
            DslDimension dim,
            String direction,
            BigDecimal baseline,
            boolean additive,
            List<SemanticFilter> contextFilters,
            DslCandidate candidate,
            Map<String, String> userContext) {
        Map<String, BigDecimal> segMap = queryDimensionScalar(metric, dim, null, contextFilters, candidate, userContext);
        if (segMap.isEmpty()) {
            return emptyDrilldown(dim);
        }

        BigDecimal sum = segMap.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal mean = sum.divide(BigDecimal.valueOf(segMap.size()), SCALE_CALC, RoundingMode.HALF_UP);

        List<DriverItem> allItems = new ArrayList<>();
        for (Map.Entry<String, BigDecimal> e : segMap.entrySet()) {
            BigDecimal val = e.getValue();
            DriverItem item = new DriverItem();
            item.setSegmentValue(e.getKey());
            item.setMetricValue(val.setScale(2, RoundingMode.HALF_UP));
            if (additive) {
                if (sum.compareTo(BigDecimal.ZERO) > 0) {
                    item.setWeightPct(val.multiply(HUNDRED).divide(sum, 2, RoundingMode.HALF_UP));
                }
                item.setDeltaFromBaseline(val.subtract(mean).setScale(2, RoundingMode.HALF_UP));
            } else if (baseline != null) {
                item.setDeltaFromBaseline(val.subtract(baseline).setScale(2, RoundingMode.HALF_UP));
            }
            allItems.add(item);
        }

        return buildRankedDrilldown(dim, direction, allItems);
    }

    private DimensionDrilldown buildRankedDrilldown(
            DslDimension dim, String direction, List<DriverItem> allItems) {
        DimensionDrilldown dd = emptyDrilldown(dim);
        if (allItems.isEmpty()) {
            return dd;
        }
        boolean lowAnomaly = "LOW_ANOMALY".equals(direction);
        Comparator<DriverItem> comparator = Comparator.comparing(
                DriverItem::getDeltaFromBaseline,
                lowAnomaly
                        ? Comparator.nullsLast(Comparator.naturalOrder())
                        : Comparator.nullsLast(Comparator.reverseOrder()));
        allItems.sort(comparator);

        // Prefer segments aligned with the anomaly direction; fall back to top-N overall if none aligned
        List<DriverItem> aligned = allItems.stream()
                .filter(i -> i.getDeltaFromBaseline() != null && (lowAnomaly
                        ? i.getDeltaFromBaseline().compareTo(BigDecimal.ZERO) < 0
                        : i.getDeltaFromBaseline().compareTo(BigDecimal.ZERO) > 0))
                .limit(TOP_SEGMENTS_PER_DIM)
                .toList();

        List<DriverItem> chosen = aligned.isEmpty()
                ? allItems.stream().limit(TOP_SEGMENTS_PER_DIM).toList()
                : aligned;
        dd.setTopDrivers(new ArrayList<>(chosen));

        BigDecimal score = chosen.stream()
                .map(DriverItem::getDeltaFromBaseline)
                .filter(v -> v != null)
                .map(BigDecimal::abs)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        dd.setExplanatoryScore(score);
        return dd;
    }

    private static DimensionDrilldown emptyDrilldown(DslDimension dim) {
        DimensionDrilldown dd = new DimensionDrilldown();
        dd.setDimensionCode(dim.getDimensionCode());
        dd.setDimensionName(dim.getDimensionName() != null ? dim.getDimensionName() : dim.getDimensionCode());
        return dd;
    }

    // =========================================================================
    // Query Helpers (100% through SemanticDslEnricher + Translator + SqlExecuteTool)
    // =========================================================================

    private BigDecimal queryScalarMetric(
            DslMetric metric,
            SemanticTimeRange timeRange,
            List<SemanticFilter> filters,
            DslCandidate candidate,
            Map<String, String> userContext) {
        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity(metric.getEntityCode());
        dsl.setMetric(metric.getMetricCode());
        dsl.setTimeRange(timeRange);
        dsl.setFilters(filters);
        List<Map<String, Object>> rows = executeDsl(dsl, candidate, userContext);
        if (rows.isEmpty()) {
            return null;
        }
        return toBigDecimal(rows.get(0).get(metric.getMetricCode()));
    }

    private Map<String, BigDecimal> queryDimensionScalar(
            DslMetric metric,
            DslDimension dim,
            SemanticTimeRange timeRange,
            List<SemanticFilter> filters,
            DslCandidate candidate,
            Map<String, String> userContext) {
        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity(metric.getEntityCode());
        dsl.setMetric(metric.getMetricCode());
        dsl.setDimensions(List.of(dim.getDimensionCode()));
        dsl.setTimeRange(timeRange);
        dsl.setFilters(filters);
        dsl.setLimit(200);
        List<Map<String, Object>> rows = executeDsl(dsl, candidate, userContext);
        Map<String, BigDecimal> map = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object seg = row.get(dim.getDimensionCode());
            BigDecimal val = toBigDecimal(row.get(metric.getMetricCode()));
            if (seg != null && val != null) {
                map.put(String.valueOf(seg), val);
            }
        }
        return map;
    }

    private NumDen queryOverallNumDen(
            DslMetric metric,
            SemanticTimeRange timeRange,
            List<SemanticFilter> filters,
            DslCandidate ratioCandidate,
            Map<String, String> userContext) {
        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity(metric.getEntityCode());
        dsl.setMetrics(List.of(RCA_NUM_CODE, RCA_DEN_CODE));
        dsl.setTimeRange(timeRange);
        dsl.setFilters(filters);
        List<Map<String, Object>> rows = executeDsl(dsl, ratioCandidate, userContext);
        if (rows.isEmpty()) {
            return NumDen.ZERO;
        }
        BigDecimal n = toBigDecimal(rows.get(0).get(RCA_NUM_CODE));
        BigDecimal d = toBigDecimal(rows.get(0).get(RCA_DEN_CODE));
        return new NumDen(n != null ? n : BigDecimal.ZERO, d != null ? d : BigDecimal.ZERO);
    }

    private Map<String, NumDen> queryDimensionNumDen(
            DslMetric metric,
            DslDimension dim,
            SemanticTimeRange timeRange,
            List<SemanticFilter> filters,
            DslCandidate ratioCandidate,
            Map<String, String> userContext) {
        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity(metric.getEntityCode());
        dsl.setMetrics(List.of(RCA_NUM_CODE, RCA_DEN_CODE));
        dsl.setDimensions(List.of(dim.getDimensionCode()));
        dsl.setTimeRange(timeRange);
        dsl.setFilters(filters);
        dsl.setLimit(200);
        List<Map<String, Object>> rows = executeDsl(dsl, ratioCandidate, userContext);
        Map<String, NumDen> map = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object seg = row.get(dim.getDimensionCode());
            BigDecimal n = toBigDecimal(row.get(RCA_NUM_CODE));
            BigDecimal d = toBigDecimal(row.get(RCA_DEN_CODE));
            if (seg != null && d != null) {
                map.put(String.valueOf(seg), new NumDen(n != null ? n : BigDecimal.ZERO, d));
            }
        }
        return map;
    }

    private List<Map<String, Object>> executeDsl(
            SemanticQueryDSL dsl,
            DslCandidate candidate,
            Map<String, String> userContext) {
        EnrichedQueryDSL enriched = enricher.enrich(dsl, candidate, userContext);
        DslTranslator translator = dataSourceRouter.resolveTranslator(enriched.getDatasourceCode());
        DslTranslator.TranslatedSql translated = translator.translate(enriched);
        return sqlExecuteTool.executeSql(
                enriched.getDatasourceCode(), translated.sql(), translated.parameters(), enriched);
    }

    // =========================================================================
    // Metadata & Direction Helpers
    // =========================================================================

    static RatioParts resolveRatioParts(DslMetric metric) {
        if (metric == null) {
            return null;
        }
        BigDecimal scale = ("%".equals(metric.getUnit())
                || (metric.getExpression() != null && metric.getExpression().contains("* 100")))
                ? HUNDRED
                : BigDecimal.ONE;

        if (metric.getNumeratorExpression() != null && !metric.getNumeratorExpression().isBlank()
                && metric.getDenominatorExpression() != null && !metric.getDenominatorExpression().isBlank()) {
            return new RatioParts(
                    metric.getNumeratorExpression().trim(),
                    metric.getDenominatorExpression().trim(),
                    scale);
        }

        String agg = metric.getAggregationType() == null ? "" : metric.getAggregationType().trim().toUpperCase(Locale.ROOT);
        String expr = metric.getExpression();
        if (expr != null && ("RATIO".equals(agg) || expr.contains("/"))) {
            Matcher m = RATIO_EXPR_PATTERN.matcher(expr);
            if (m.find()) {
                return new RatioParts(m.group(1).trim(), m.group(2).trim(), scale);
            }
        }
        return null;
    }

    private static boolean isAdditiveMetric(DslMetric metric) {
        if (metric == null) {
            return false;
        }
        String agg = metric.getAggregationType() == null ? "" : metric.getAggregationType().trim().toUpperCase(Locale.ROOT);
        if ("SUM".equals(agg) || "COUNT".equals(agg)) {
            return true;
        }
        if ("RATIO".equals(agg) || "AVG".equals(agg) || "MAX".equals(agg) || "MIN".equals(agg)) {
            return false;
        }
        String expr = metric.getExpression() == null ? "" : metric.getExpression().trim().toUpperCase(Locale.ROOT);
        return (expr.startsWith("SUM(") || expr.startsWith("COUNT(")) && !expr.contains("/");
    }

    /**
     * Resolves anomaly direction strictly from explicit user hint, metric metadata {@code polarity},
     * or actual overall period delta sign (zero hardcoded domain keywords).
     */
    static String resolveDirection(String hint, DslMetric metric, BigDecimal overallDelta) {
        if (hint != null && !hint.isBlank()) {
            String h = hint.trim().toUpperCase(Locale.ROOT);
            if (h.contains("DROP") || h.contains("LOW") || h.contains("DOWN") || h.contains("降") || h.contains("低")) {
                return "LOW_ANOMALY";
            }
            if (h.contains("SPIKE") || h.contains("HIGH") || h.contains("UP") || h.contains("升") || h.contains("高")) {
                return "HIGH_ANOMALY";
            }
        }
        String polarity = metric != null ? metric.resolvedPolarity() : "POSITIVE";
        if ("NEGATIVE".equals(polarity)) {
            return "HIGH_ANOMALY";
        }
        if ("POSITIVE".equals(polarity)) {
            return "LOW_ANOMALY";
        }
        if (overallDelta != null && overallDelta.compareTo(BigDecimal.ZERO) > 0) {
            return "HIGH_ANOMALY";
        }
        return "LOW_ANOMALY";
    }

    private DslCandidate withSyntheticRatioMetrics(
            DslCandidate base, DslMetric metric, RatioParts parts) {
        DslCandidate copy = new DslCandidate();
        copy.setEntities(base.getEntities());
        copy.setDimensions(base.getDimensions());
        copy.setRelations(base.getRelations());
        copy.setSystemFilters(base.getSystemFilters());
        copy.setRowPermissionFilters(base.getRowPermissionFilters());
        copy.setNamedFilters(base.getNamedFilters());

        DslMetric num = new DslMetric();
        num.setMetricCode(RCA_NUM_CODE);
        num.setMetricName(metric.getMetricName() + "_numerator");
        num.setEntityCode(metric.getEntityCode());
        num.setAggregationType("SUM");
        num.setExpression(parts.numeratorExpr());
        num.setFilterExpression(metric.getFilterExpression());
        num.setDependentEntities(metric.getDependentEntities());

        DslMetric den = new DslMetric();
        den.setMetricCode(RCA_DEN_CODE);
        den.setMetricName(metric.getMetricName() + "_denominator");
        den.setEntityCode(metric.getEntityCode());
        den.setAggregationType("SUM");
        den.setExpression(parts.denominatorExpr());
        den.setFilterExpression(metric.getFilterExpression());
        den.setDependentEntities(metric.getDependentEntities());

        List<DslMetric> metrics = new ArrayList<>();
        if (base.getMetrics() != null) {
            metrics.addAll(base.getMetrics());
        }
        metrics.add(num);
        metrics.add(den);
        copy.setMetrics(metrics);
        return copy;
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
            if ((m.getMetricName() != null && m.getMetricName().equalsIgnoreCase(q))
                    || (m.getMetricCode() != null && m.getMetricCode().equalsIgnoreCase(q))) {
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
            if ((m.getMetricName() != null && (m.getMetricName().contains(q) || q.contains(m.getMetricName())))
                    || (m.getMetricCode() != null && m.getMetricCode().toLowerCase(Locale.ROOT)
                    .contains(q.toLowerCase(Locale.ROOT)))) {
                return m;
            }
        }
        return null;
    }

    private List<DslDimension> selectDrillDimensions(
            DslMetric metric, DslCandidate candidate, String skipDimensionCode) {
        String skip = skipDimensionCode == null ? "" : skipDimensionCode.trim();
        List<DslDimension> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        List<DslMetricDimension> compat = metaDataService.getMetricDimensionsByMetricCode(metric.getMetricCode());
        if (compat != null) {
            for (DslMetricDimension md : compat) {
                if (md == null || md.getDimensionCode() == null || md.getDimensionCode().equalsIgnoreCase(skip)) {
                    continue;
                }
                DslDimension d = findDim(md.getDimensionCode(), candidate);
                if (d != null && !Boolean.FALSE.equals(d.getIsQueryable()) && seen.add(d.getDimensionCode())) {
                    result.add(d);
                }
                if (result.size() >= MAX_DRILL_DIMENSIONS) {
                    return result;
                }
            }
        }
        if (candidate.getDimensions() != null) {
            for (DslDimension d : candidate.getDimensions()) {
                if (d == null || d.getDimensionCode() == null || Boolean.FALSE.equals(d.getIsQueryable())) {
                    continue;
                }
                if (d.getDimensionCode().equalsIgnoreCase(skip)) {
                    continue;
                }
                if (metric.getEntityCode().equals(d.getEntityCode()) && seen.add(d.getDimensionCode())) {
                    result.add(d);
                }
                if (result.size() >= MAX_DRILL_DIMENSIONS) {
                    break;
                }
            }
        }
        return result;
    }

    private DslCandidate buildCandidate(DslMetric metric, String domainCode) {
        DslCandidate candidate = new DslCandidate();
        candidate.setMetrics(List.of(metric));
        List<DslEntity> entities = metaDataService.getAllEntities();
        candidate.setEntities(entities != null ? entities : List.of());
        List<DslDimension> dims = metaDataService.getAllDimensions();
        candidate.setDimensions(dims != null ? dims : List.of());
        var rels = metaDataService.getAllRelations();
        candidate.setRelations(rels != null ? rels : List.of());

        List<DslFilter> sysFilters = new ArrayList<>();
        List<DslFilter> rlsFilters = new ArrayList<>();
        if (entities != null) {
            Set<String> domainEntities = resolveDomainEntityCodes(domainCode);
            for (DslEntity e : entities) {
                if (e == null || e.getEntityCode() == null) {
                    continue;
                }
                if (domainEntities != null && !domainEntities.contains(e.getEntityCode())) {
                    continue;
                }
                List<DslFilter> sf = metaDataService.getSystemFilters(e.getEntityCode());
                if (sf != null) {
                    sysFilters.addAll(sf);
                }
                List<DslFilter> rf = metaDataService.getRowPermissionFilters(e.getEntityCode());
                if (rf != null) {
                    rlsFilters.addAll(rf);
                }
            }
        }
        candidate.setSystemFilters(sysFilters);
        candidate.setRowPermissionFilters(rlsFilters);
        return candidate;
    }

    private Set<String> resolveDomainEntityCodes(String domainCode) {
        if (domainCode == null || domainCode.isBlank()) {
            return null;
        }
        String target = domainCode.trim();
        List<DslEntity> entities = metaDataService.getAllEntities();
        if (entities == null) {
            return Set.of();
        }
        Set<String> codes = new LinkedHashSet<>();
        for (DslEntity e : entities) {
            if (e != null && target.equalsIgnoreCase(e.resolvedDomainCode())) {
                codes.add(e.getEntityCode());
            }
        }
        return codes;
    }

    private static DslDimension findDim(String code, DslCandidate candidate) {
        if (candidate.getDimensions() == null) {
            return null;
        }
        for (DslDimension d : candidate.getDimensions()) {
            if (d != null && code.equals(d.getDimensionCode())) {
                return d;
            }
        }
        return null;
    }

    private static List<SemanticFilter> buildContextFilters(String filterDimension, String filterValue) {
        if (filterDimension == null || filterDimension.isBlank()
                || filterValue == null || filterValue.isBlank()) {
            return null;
        }
        SemanticFilter f = new SemanticFilter();
        f.setDimension(filterDimension.trim());
        f.setOperator("EQ");
        f.setValue(filterValue.trim());
        return List.of(f);
    }

    private static SemanticTimeRange buildOptionalTimeRange(String preset, String anchorDate) {
        if (preset == null || preset.isBlank()) {
            return null;
        }
        String norm = preset.trim().toUpperCase(Locale.ROOT);
        if (!SemanticTimeRange.SUPPORTED_PRESETS.contains(norm) || "CUSTOM".equals(norm)) {
            return null;
        }
        SemanticTimeRange tr = new SemanticTimeRange();
        tr.setPreset(norm);
        if (anchorDate != null && !anchorDate.isBlank()) {
            tr.setAnchorDate(anchorDate.trim());
        }
        return tr;
    }

    private static SemanticTimeRange toCustomRange(SemanticTimeRange.DateBounds bounds, String field) {
        SemanticTimeRange tr = new SemanticTimeRange();
        tr.setField(field);
        tr.setPreset("CUSTOM");
        tr.setStartDate(bounds.startInclusive().toString());
        tr.setEndDate(bounds.endExclusive().minusDays(1).toString());
        return tr;
    }

    private static String formatBounds(SemanticTimeRange.DateBounds bounds) {
        return bounds.startInclusive() + " ~ " + bounds.endExclusive().minusDays(1);
    }

    private static BigDecimal safeDivide(BigDecimal num, BigDecimal den) {
        if (num == null || den == null || den.compareTo(BigDecimal.ZERO) == 0) {
            return null;
        }
        return num.divide(den, SCALE_CALC, RoundingMode.HALF_UP);
    }

    private static BigDecimal sumValues(
            Map<String, NumDen> map, java.util.function.Function<NumDen, BigDecimal> extractor) {
        BigDecimal total = BigDecimal.ZERO;
        for (NumDen nd : map.values()) {
            BigDecimal v = extractor.apply(nd);
            if (v != null) {
                total = total.add(v);
            }
        }
        return total;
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

    private record NumDen(BigDecimal num, BigDecimal den) {
        static final NumDen ZERO = new NumDen(BigDecimal.ZERO, BigDecimal.ZERO);

        BigDecimal rate(BigDecimal scale) {
            if (den == null || den.compareTo(BigDecimal.ZERO) <= 0) {
                return null;
            }
            return num.multiply(scale).divide(den, SCALE_CALC, RoundingMode.HALF_UP);
        }
    }
}
