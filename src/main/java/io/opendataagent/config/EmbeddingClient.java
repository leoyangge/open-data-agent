package io.opendataagent.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible Embedding API client with bounded LRU vector caching,
 * explicit HTTP timeouts, and a short failure circuit breaker to avoid repeated
 * connection stalls when the embedding endpoint is offline.
 */
@Slf4j
@Component
public class EmbeddingClient {

    private static final int VECTOR_CACHE_MAX_SIZE = 512;
    private static final long VECTOR_CACHE_TTL_MS = 10 * 60_000L;
    private static final long CIRCUIT_OPEN_MS = 30_000L;

    private final RestClient restClient;
    private final String embeddingModel;
    private final String endpointPath;

    private volatile long circuitOpenUntilMs = 0L;
    private final Map<String, CachedVector> vectorCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedVector> eldest) {
                    return size() > VECTOR_CACHE_MAX_SIZE;
                }
            });

    public EmbeddingClient(
            String baseUrl,
            String apiKey,
            String embeddingModel,
            String endpointPath) {
        this(baseUrl, apiKey, embeddingModel, endpointPath, 1500, 5000);
    }

    @Autowired
    public EmbeddingClient(
            @Value("${embedding.base-url:http://localhost:8082}") String baseUrl,
            @Value("${embedding.api-key:}") String apiKey,
            @Value("${embedding.model:BAAI/bge-m3}") String embeddingModel,
            @Value("${embedding.endpoint-path:/v1/embeddings}") String endpointPath,
            @Value("${embedding.connect-timeout-ms:1500}") int connectTimeoutMs,
            @Value("${embedding.read-timeout-ms:5000}") int readTimeoutMs) {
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
        this.embeddingModel = embeddingModel;
        this.endpointPath = endpointPath;
    }

    /**
     * Compute embedding vector for input text (served from bounded LRU cache when warm).
     */
    public float[] embed(String text) {
        String key = text == null ? "" : text.trim();
        long now = System.currentTimeMillis();
        CachedVector cached = vectorCache.get(key);
        if (cached != null && cached.expireAtMs > now) {
            return cached.vector;
        }
        if (now < circuitOpenUntilMs) {
            throw new RuntimeException("Embedding service circuit open (cooldown active)");
        }
        try {
            float[] vec = fetchEmbedding(key);
            vectorCache.put(key, new CachedVector(vec, now + VECTOR_CACHE_TTL_MS));
            return vec;
        } catch (RuntimeException e) {
            circuitOpenUntilMs = System.currentTimeMillis() + CIRCUIT_OPEN_MS;
            throw e;
        }
    }

    /**
     * Reset offline circuit breaker (e.g. before explicit reindex).
     */
    public void resetCircuit() {
        circuitOpenUntilMs = 0L;
    }

    protected float[] fetchEmbedding(String text) {
        @SuppressWarnings("unchecked")
        Map<String, Object> resp = restClient.post()
                .uri(endpointPath)
                .body(Map.of("model", embeddingModel, "input", text))
                .retrieve()
                .body(Map.class);
        if (resp != null && resp.containsKey("data")) {
            List<?> data = (List<?>) resp.get("data");
            if (data != null && !data.isEmpty()) {
                @SuppressWarnings("unchecked")
                List<Number> embedding = (List<Number>) ((Map<String, Object>) data.get(0)).get("embedding");
                float[] result = new float[embedding.size()];
                for (int i = 0; i < embedding.size(); i++) {
                    result[i] = embedding.get(i).floatValue();
                }
                return result;
            }
        }
        throw new RuntimeException("Embedding service returned empty response");
    }

    /**
     * Convert float[] to pgvector literal string: [x,y,z]
     */
    public static String toVectorStr(float[] vec) {
        StringBuilder sb = new StringBuilder(vec.length * 12 + 2);
        sb.append('[');
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vec[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    private record CachedVector(float[] vector, long expireAtMs) {
    }
}
