package io.opendataagent.config;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Optional Rerank client. Disabled by default so users can run Open Data Agent
 * without deploying a separate reranker model; falls back gracefully on errors.
 */
@Slf4j
@Component
public class RerankClient {

    @Getter
    private final boolean enabled;
    private final String model;
    private final RestClient restClient;

    public RerankClient(
            @Value("${rerank.enabled:false}") boolean enabled,
            @Value("${rerank.base-url:http://localhost:8083}") String baseUrl,
            @Value("${rerank.api-key:}") String apiKey,
            @Value("${rerank.model:BAAI/bge-reranker-v2-m3}") String model) {
        this.enabled = enabled;
        this.model = model;
        RestClient.Builder builder = RestClient.builder().baseUrl(baseUrl);
        if (StringUtils.hasText(apiKey)) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey.trim());
        }
        this.restClient = builder.build();
    }

    @SuppressWarnings("unchecked")
    public List<Double> rerank(String query, List<String> documents) {
        if (!enabled || documents == null || documents.isEmpty()) {
            return zeroScores(documents);
        }
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("model", model);
            body.put("query", query);
            body.put("documents", documents);
            Map<String, Object> resp = restClient.post()
                    .uri("/rerank")
                    .body(body)
                    .retrieve()
                    .body(Map.class);
            if (resp != null && resp.containsKey("scores")) {
                return ((List<Number>) resp.get("scores")).stream()
                        .map(Number::doubleValue)
                        .collect(Collectors.toList());
            }
        } catch (Exception e) {
            log.warn("Rerank call failed, falling back to vector order: {}", e.getMessage());
        }
        return zeroScores(documents);
    }

    private List<Double> zeroScores(List<String> documents) {
        if (documents == null) {
            return List.of();
        }
        return documents.stream().map(d -> 0.0).collect(Collectors.toList());
    }
}
