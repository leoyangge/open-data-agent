package io.opendataagent.semantic.intent;

import io.opendataagent.model.dto.dsl.IntentResult;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Domain-agnostic rule-based intent classifier (Chinese &amp; English).
 * Falls back to LLM when rules miss or when DIMENSION_ANALYSIS and DETAIL_QUERY conflict.
 */
@Component
public class RuleIntentClassifier {

    private static final double RULE_CONFIDENCE = 0.9;

    private static final Set<String> CHITCHAT = Set.of(
            "你好", "您好", "你是谁", "谢谢", "天气", "hello", "hi", "hey", "thanks");
    private static final Set<String> DIMENSION = Set.of(
            "对比", "比较", "分别", "各个", "分组", "趋势", "占比", "同比", "环比", "排名", "分布",
            "按天", "按日", "按周", "按月", "按季", "按年", "top",
            "compare", "comparison", "group by", "breakdown", "by each", "trend", "ranking");
    private static final Set<String> DETAIL = Set.of(
            "列出", "明细", "清单", "详细列表", "逐条", "详情", "记录列表",
            "list all", "show records", "details", "detail list");
    private static final Set<String> METRIC = Set.of(
            "是多少", "有多少", "数量", "总数", "总计", "合计", "总量", "总和", "汇总", "累计",
            "均值", "平均", "最高", "最低", "最大", "最小", "比率", "比例", "合格率", "良品率", "不良率",
            "how many", "total", "average", "avg", "sum", "count", "max", "min", "rate");
    private static final Set<String> BUSINESS = Set.of(
            "多少", "对比", "比较", "列出", "明细", "清单", "统计", "查询", "分析",
            "总数", "总计", "合计", "总量", "数量", "均值", "平均", "最高", "最低", "最大", "最小",
            "趋势", "分布", "排名", "占比", "率", "记录", "数据", "指标",
            "how many", "total", "count", "sum", "avg", "average", "compare", "list", "show", "query", "trend", "top");

    public Optional<IntentResult> tryMatch(String question) {
        if (question == null || question.isBlank()) {
            return Optional.empty();
        }
        String text = question.trim();
        String lower = text.toLowerCase(Locale.ROOT);

        List<Hit> hits = new ArrayList<>();
        if (matchChitchat(lower)) {
            hits.add(hit(IntentResult.IntentType.NON_BUSINESS, "闲聊关键词"));
        }
        String dimKw = firstKeyword(lower, DIMENSION);
        if (dimKw != null) {
            hits.add(hit(IntentResult.IntentType.DIMENSION_ANALYSIS, dimKw));
        }
        String distributionKw = matchDistribution(text);
        if (distributionKw != null) {
            hits.add(hit(IntentResult.IntentType.DIMENSION_ANALYSIS, distributionKw));
        }
        String detKw = firstKeyword(lower, DETAIL);
        if (detKw != null) {
            hits.add(hit(IntentResult.IntentType.DETAIL_QUERY, detKw));
        }
        String metKw = firstKeyword(lower, METRIC);
        if (metKw != null) {
            hits.add(hit(IntentResult.IntentType.METRIC_QUERY, metKw));
        }

        hits.removeIf(h ->
                h.type == IntentResult.IntentType.NON_BUSINESS
                        && containsAny(lower, BUSINESS));

        List<Hit> businessHits = hits.stream()
                .filter(h -> h.type != IntentResult.IntentType.NON_BUSINESS)
                .toList();
        if (isBusinessConflict(businessHits)) {
            return Optional.empty();
        }
        Hit businessHit = selectBusinessHit(businessHits);
        if (businessHit != null) {
            return Optional.of(toResult(businessHit));
        }
        if (hits.size() == 1
                && hits.get(0).type == IntentResult.IntentType.NON_BUSINESS) {
            return Optional.of(toResult(hits.get(0)));
        }
        return Optional.empty();
    }

    private boolean isBusinessConflict(List<Hit> businessHits) {
        if (businessHits.size() <= 1) {
            return false;
        }
        boolean hasDimension = hasIntentType(
                businessHits, IntentResult.IntentType.DIMENSION_ANALYSIS);
        boolean hasDetail = hasIntentType(
                businessHits, IntentResult.IntentType.DETAIL_QUERY);
        return hasDimension && hasDetail;
    }

    private Hit selectBusinessHit(List<Hit> businessHits) {
        if (businessHits.isEmpty()) {
            return null;
        }
        if (businessHits.size() == 1) {
            return businessHits.get(0);
        }
        return businessHits.stream()
                .min(this::compareIntentPriority)
                .orElse(null);
    }

    private int compareIntentPriority(Hit left, Hit right) {
        return Integer.compare(
                intentPriority(left.type), intentPriority(right.type));
    }

    private int intentPriority(IntentResult.IntentType type) {
        return switch (type) {
            case DIMENSION_ANALYSIS -> 0;
            case DETAIL_QUERY -> 1;
            case METRIC_QUERY -> 2;
            default -> 3;
        };
    }

    private boolean hasIntentType(
            List<Hit> hits, IntentResult.IntentType type) {
        return hits.stream().anyMatch(h -> h.type == type);
    }

    private boolean matchChitchat(String text) {
        return firstKeyword(text, CHITCHAT) != null;
    }

    private String matchDistribution(String text) {
        if (text.contains("按")
                && (text.contains("分布") || text.contains("统计")
                || text.contains("汇总") || text.contains("查")
                || text.contains("看") || text.contains("分析"))) {
            return "按…统计/分布";
        }
        return null;
    }

    private String firstKeyword(String text, Set<String> keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return keyword;
            }
        }
        return null;
    }

    private boolean containsAny(String text, Set<String> keywords) {
        return firstKeyword(text, keywords) != null;
    }

    private Hit hit(IntentResult.IntentType type, String keyword) {
        return new Hit(type, keyword);
    }

    private IntentResult toResult(Hit hit) {
        IntentResult result = new IntentResult();
        result.setIntent(hit.type.name());
        result.setConfidence(RULE_CONFIDENCE);
        result.setReason("Rule matched: " + hit.keyword);
        return result;
    }

    private record Hit(IntentResult.IntentType type, String keyword) {
    }
}
