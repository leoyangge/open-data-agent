package io.opendataagent.semantic.clarify;

import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslMetric;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Low-confidence / ambiguous query clarification detector.
 * <p>
 * Only triggers when a question is genuinely ambiguous (ultra-vague prompt with no matched metric/detail intent,
 * or ambiguous root noun matching multiple competing metrics without exact match), returning concrete clickable
 * options so the agent can ask a concise clarifying question instead of guessing blindly.
 */
@Component
public class QueryClarificationService {

    private static final Pattern DETAIL_HINT = Pattern.compile(
            "(明细|列表|清单|记录|详情|列出|展示所有|哪些工单|哪些设备)");
    private static final Pattern SPECIFIC_FILTER_HINT = Pattern.compile(
            "(异常|延期|停机|故障|白班|夜班|车间|产线|按天|按周|按月|按季|按年|最高|最低|排名|前\\d|Top|同比|环比|占比)");

    @Value("${dsl.clarification.enabled:true}")
    private boolean enabled = true;

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public record ClarificationResult(
            boolean needsClarification,
            String reason,
            List<String> suggestedQuestions) {

        public static ClarificationResult clear() {
            return new ClarificationResult(false, null, List.of());
        }

        public String formatPromptHint() {
            if (!needsClarification) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("【澄清提示】").append(reason).append("。若上下文也无法确定用户意图，请先简洁反问用户确认以下选项之一，不要盲目猜测执行SQL：\n");
            for (int i = 0; i < suggestedQuestions.size(); i++) {
                sb.append(i + 1).append(". ").append(suggestedQuestions.get(i)).append("\n");
            }
            return sb.toString();
        }
    }

    public ClarificationResult analyze(String question, DslCandidate candidate) {
        if (!enabled || question == null || question.isBlank() || candidate == null) {
            return ClarificationResult.clear();
        }
        String q = question.trim();
        if (DETAIL_HINT.matcher(q).find()) {
            return ClarificationResult.clear();
        }
        List<DslMetric> metrics = candidate.getMetrics() == null ? List.of() : candidate.getMetrics();
        if (metrics.size() < 2) {
            return ClarificationResult.clear();
        }

        String lowerQ = q.toLowerCase(Locale.ROOT);
        // Check if any candidate metric name or code or synonym is directly named in the question
        for (DslMetric m : metrics) {
            if (m == null) {
                continue;
            }
            if ((m.getMetricName() != null && !m.getMetricName().isBlank() && q.contains(m.getMetricName().trim()))
                    || (m.getMetricCode() != null && !m.getMetricCode().isBlank()
                    && lowerQ.contains(m.getMetricCode().trim().toLowerCase(Locale.ROOT)))) {
                return ClarificationResult.clear();
            }
        }
        if (candidate.getSynonyms() != null) {
            for (var syn : candidate.getSynonyms()) {
                if (syn != null && syn.getSynonymText() != null && !syn.getSynonymText().isBlank()
                        && lowerQ.contains(syn.getSynonymText().trim().toLowerCase(Locale.ROOT))) {
                    return ClarificationResult.clear();
                }
            }
        }
        if (candidate.getNamedFilters() != null) {
            for (var nf : candidate.getNamedFilters()) {
                if (nf != null && nf.getFilterName() != null && !nf.getFilterName().isBlank()
                        && q.contains(nf.getFilterName().trim())) {
                    return ClarificationResult.clear();
                }
            }
        }

        // Case 1: Competing metrics sharing a 2-char suffix (e.g. user only says "查产量" -> 总产量 / 已完工产量 / 良品产量)
        List<DslMetric> competing = findCompetingMetricsByShortStem(q, metrics);
        if (competing.size() >= 2) {
            List<String> options = new ArrayList<>();
            for (int i = 0; i < Math.min(3, competing.size()); i++) {
                DslMetric m = competing.get(i);
                options.add("查询「" + m.getMetricName() + "」"
                        + (m.getDescription() != null && !m.getDescription().isBlank()
                        ? "（" + abbreviate(m.getDescription(), 24) + "）" : ""));
            }
            return new ClarificationResult(
                    true,
                    "检测到多个口径相近的候选指标（" + competing.stream()
                            .limit(3).map(DslMetric::getMetricName).reduce((a, b) -> a + " / " + b).orElse("")
                            + "），原问题未指明具体口径",
                    options);
        }

        // Case 2: Ultra-vague short prompt without any metric, filter, or analysis dimension hint
        if (q.length() <= 10 && !SPECIFIC_FILTER_HINT.matcher(q).find()) {
            List<String> options = new ArrayList<>();
            String firstDim = pickFirstDimensionName(candidate.getDimensions());
            for (int i = 0; i < Math.min(3, metrics.size()); i++) {
                DslMetric m = metrics.get(i);
                String opt = firstDim != null
                        ? "按" + firstDim + "查看「" + m.getMetricName() + "」"
                        : "查看「" + m.getMetricName() + "」汇总";
                options.add(opt);
            }
            return new ClarificationResult(
                    true,
                    "问题较为宽泛且未指定具体指标或分析维度",
                    options);
        }

        return ClarificationResult.clear();
    }

    private static List<DslMetric> findCompetingMetricsByShortStem(String q, List<DslMetric> metrics) {
        // Check common 2-char Chinese business stems present in the question
        List<DslMetric> matched = new ArrayList<>();
        for (int len = 2; len <= 3; len++) {
            for (int i = 0; i + len <= q.length(); i++) {
                String stem = q.substring(i, i + len);
                if (!stem.matches("[\\u4e00-\\u9fa5]{2,3}")) {
                    continue;
                }
                if (isStopStem(stem)) {
                    continue;
                }
                List<DslMetric> hits = metrics.stream()
                        .filter(m -> m != null && m.getMetricName() != null && m.getMetricName().contains(stem))
                        .toList();
                if (hits.size() >= 2 && hits.size() > matched.size()) {
                    matched = hits;
                }
            }
        }
        return matched;
    }

    private static boolean isStopStem(String stem) {
        return List.of("查询", "查看", "帮我", "一下", "多少", "最近", "统计", "分析", "数据", "情况", "怎么", "什么")
                .contains(stem);
    }

    private static String pickFirstDimensionName(List<DslDimension> dims) {
        if (dims == null || dims.isEmpty()) {
            return null;
        }
        for (DslDimension d : dims) {
            if (d != null && d.getDimensionName() != null && !d.getDimensionName().isBlank()) {
                return d.getDimensionName().trim();
            }
        }
        return null;
    }

    private static String abbreviate(String text, int max) {
        String t = text.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
