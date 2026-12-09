package io.opendataagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Open Data Agent tiered LLM routing properties (fast vs strong model by question complexity).
 */
@Data
@Component
@ConfigurationProperties(prefix = "data-agent.model")
public class DataAgentModelProperties {

    /** Default tier when no complexity keyword matches */
    private String defaultTier = "strong";

    /** Tier key -> Model specification */
    private Map<String, ModelSpec> tiers = new LinkedHashMap<>();

    /** Complexity rule settings */
    private Complexity complexity = new Complexity();

    @Data
    public static class ModelSpec {
        private String modelName;
        private String apiKey;
        private String baseUrl;
    }

    @Data
    public static class Complexity {
        /** Domain-agnostic simple query indicators */
        private List<String> simpleKeywords = List.of(
                "是多少", "有多少", "数量", "总数", "总计", "均值", "平均", "最高", "最低");

        /** Domain-agnostic complex query indicators */
        private List<String> complexKeywords = List.of(
                "对比", "比较", "分别", "各个", "同比", "环比",
                "明细", "列出", "清单", "以及", "并且", "同时");

        /** Length threshold above which a question is routed to strong tier */
        private int lengthThreshold = 60;
    }
}
