package io.opendataagent.semantic.intent;

import io.opendataagent.model.dto.dsl.IntentResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuleIntentClassifierTest {

    private final RuleIntentClassifier classifier = new RuleIntentClassifier();

    @Test
    void matchesGenericBusinessAndChitchatIntents() {
        var metric = classifier.tryMatch("总产量是多少？");
        assertTrue(metric.isPresent());
        assertEquals(IntentResult.IntentType.METRIC_QUERY.name(), metric.get().getIntent());

        var dimension = classifier.tryMatch("各车间产量对比");
        assertTrue(dimension.isPresent());
        assertEquals(IntentResult.IntentType.DIMENSION_ANALYSIS.name(), dimension.get().getIntent());

        var detail = classifier.tryMatch("列出已延期的生产工单明细");
        assertTrue(detail.isPresent());
        assertEquals(IntentResult.IntentType.DETAIL_QUERY.name(), detail.get().getIntent());

        var chitchat = classifier.tryMatch("你好");
        assertTrue(chitchat.isPresent());
        assertEquals(IntentResult.IntentType.NON_BUSINESS.name(), chitchat.get().getIntent());

        var englishMetric = classifier.tryMatch("hello, what is the total output?");
        assertTrue(englishMetric.isPresent());
        assertEquals(IntentResult.IntentType.METRIC_QUERY.name(), englishMetric.get().getIntent());
    }

    @Test
    void returnsEmptyOnDimensionAndDetailConflict() {
        var conflict = classifier.tryMatch("列出各车间产量对比明细");
        assertTrue(conflict.isEmpty());
    }

    @Test
    void matchesDomainAgnosticRatesAndExpandedEnglishIntents() {
        var cnRate = classifier.tryMatch("本月整体转化率");
        assertTrue(cnRate.isPresent());
        assertEquals(IntentResult.IntentType.METRIC_QUERY.name(), cnRate.get().getIntent());

        var enMetric = classifier.tryMatch("What is the conversion rate last month?");
        assertTrue(enMetric.isPresent());
        assertEquals(IntentResult.IntentType.METRIC_QUERY.name(), enMetric.get().getIntent());

        var enByDim = classifier.tryMatch("Total revenue by region");
        assertTrue(enByDim.isPresent());
        assertEquals(IntentResult.IntentType.DIMENSION_ANALYSIS.name(), enByDim.get().getIntent());

        var enTrend = classifier.tryMatch("Show monthly sales trend");
        assertTrue(enTrend.isPresent());
        assertEquals(IntentResult.IntentType.DIMENSION_ANALYSIS.name(), enTrend.get().getIntent());

        var enTop = classifier.tryMatch("Top 5 customers by sales");
        assertTrue(enTop.isPresent());
        assertEquals(IntentResult.IntentType.DIMENSION_ANALYSIS.name(), enTop.get().getIntent());

        var enDetail = classifier.tryMatch("List all orders from yesterday");
        assertTrue(enDetail.isPresent());
        assertEquals(IntentResult.IntentType.DETAIL_QUERY.name(), enDetail.get().getIntent());

        var enChitchat = classifier.tryMatch("Thanks!");
        assertTrue(enChitchat.isPresent());
        assertEquals(IntentResult.IntentType.NON_BUSINESS.name(), enChitchat.get().getIntent());

        // Word-boundary check: "hi" must not falsely trigger chitchat inside "highest"
        var highest = classifier.tryMatch("which product has the highest score");
        assertTrue(highest.isEmpty()
                || !IntentResult.IntentType.NON_BUSINESS.name().equals(highest.get().getIntent()));
    }
}
