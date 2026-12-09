package io.opendataagent.config;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.time.Duration;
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

    private static final long CIRCUIT_OPEN_MS = 30_000L;

    @Getter
    private final boolean enabled;
    private final String model;
    private final RestClient restClient;
    private volatile long circuitOpenUntilMs = 0L;

    public RerankClient(boolean enabled, String baseUrl, String apiKey, String model) {
        this(enabled, baseUrl, apiKey, model, 1500, 5000);
    }

    @Autowired
    public RerankClient(
            @Value("${rerank.enabled:false}") boolean enabled,
            @Value("${rerank.base-url:http://localhost:8083}") String baseUrl,
            @Value("${rerank.api-key:}") String apiKey,
            @Value("${rerank.model:BAAI/bge-reranker-v2-m3}") String model,
            @Value("${rerank.connect-timeout-ms:1500}") int connectTimeoutMs,
            @Value("${rerank.read-timeout-ms:5000}") int readTimeoutMs) {
        this.enabled = enabled;
        this.model = model;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(Math.max(200, connectTimeoutMs)));
        factory.setReadTimeout(Duration.ofMillis(Math.max(500, readTimeoutMs)));
        RestClient.Builder builder = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory);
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
        if (System.currentTimeMillis() < circuitOpenUntilMs) {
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
            circuitOpenUntilMs = System.currentTimeMillis() + CIRCUIT_OPEN_MS;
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
