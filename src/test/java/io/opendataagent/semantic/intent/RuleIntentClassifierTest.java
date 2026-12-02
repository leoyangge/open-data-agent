package io.opendataagent.semantic.intent;

import io.opendataagent.model.dto.dsl.IntentResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuleIntentClassifierTest {

    private final RuleIntentClassifier classifier = new RuleIntentClassifier();

    @Test
    void matchesGenericBusinessAndChitchatIntents() {
        var metric = classifier.tryMatch("总成交额是多少？");
        assertTrue(metric.isPresent());
        assertEquals(IntentResult.IntentType.METRIC_QUERY.name(), metric.get().getIntent());

        var dimension = classifier.tryMatch("各地区销售额对比");
        assertTrue(dimension.isPresent());
        assertEquals(IntentResult.IntentType.DIMENSION_ANALYSIS.name(), dimension.get().getIntent());

        var detail = classifier.tryMatch("列出VIP客户订单明细");
        assertTrue(detail.isPresent());
        assertEquals(IntentResult.IntentType.DETAIL_QUERY.name(), detail.get().getIntent());

        var chitchat = classifier.tryMatch("你好");
        assertTrue(chitchat.isPresent());
        assertEquals(IntentResult.IntentType.NON_BUSINESS.name(), chitchat.get().getIntent());
    }

    @Test
    void returnsEmptyOnDimensionAndDetailConflict() {
        var conflict = classifier.tryMatch("列出各地区销售额对比明细");
        assertTrue(conflict.isEmpty());
    }
}
