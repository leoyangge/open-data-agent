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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * OpenAI-compatible Embedding API client with explicit enable/auto-detect mode,
 * batch embedding support, bounded LRU vector caching, explicit HTTP timeouts,
 * and a short failure circuit breaker.
 * <p>
 * When {@code embedding.enabled=auto} (default), embedding is automatically disabled
 * if no valid endpoint/credential is configured — enabling zero-error, zero-latency
 * startup in standalone lexical/RRF mode.
 */
@Slf4j
@Component
public class EmbeddingClient {

    private static final int VECTOR_CACHE_MAX_SIZE = 512;
    private static final long VECTOR_CACHE_TTL_MS = 10 * 60_000L;
    private static final long CIRCUIT_OPEN_MS = 30_000L;
    private static final String PLACEHOLDER_KEY = "your-embedding-api-key";

    private final RestClient restClient;
    private final String embeddingModel;
    private final String endpointPath;
    private final boolean disabled;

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
        this("true", baseUrl, apiKey, embeddingModel, endpointPath, 1500, 5000);
    }

    @Autowired
    public EmbeddingClient(
            @Value("${embedding.enabled:auto}") String enabledMode,
            @Value("${embedding.base-url:}") String baseUrl,
            @Value("${embedding.api-key:}") String apiKey,
            @Value("${embedding.model:BAAI/bge-m3}") String embeddingModel,
            @Value("${embedding.endpoint-path:/v1/embeddings}") String endpointPath,
            @Value("${embedding.connect-timeout-ms:1500}") int connectTimeoutMs,
            @Value("${embedding.read-timeout-ms:5000}") int readTimeoutMs) {
        String normalizedBaseUrl = baseUrl == null ? "" : baseUrl.trim();
        String normalizedApiKey = apiKey == null ? "" : apiKey.trim();
        this.disabled = !resolveEnabled(enabledMode, normalizedBaseUrl, normalizedApiKey);
        this.embeddingModel = embeddingModel;
        this.endpointPath = endpointPath;

        if (this.disabled) {
            this.restClient = null;
            log.info("[Embedding] Disabled (mode={}, zero-embedding lexical/RRF mode active)",
                    enabledMode == null ? "auto" : enabledMode.trim());
        } else {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofMillis(Math.max(200, connectTimeoutMs)));
            factory.setReadTimeout(Duration.ofMillis(Math.max(500, readTimeoutMs)));

            RestClient.Builder builder = RestClient.builder()
                    .baseUrl(normalizedBaseUrl)
                    .requestFactory(factory);
            if (StringUtils.hasText(normalizedApiKey)) {
                builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + normalizedApiKey);
            }
            this.restClient = builder.build();
            log.info("[Embedding] Enabled: baseUrl={}, model={}", normalizedBaseUrl, embeddingModel);
        }
    }

    public boolean isEnabled() {
        return !disabled;
    }

    public boolean isDisabled() {
        return disabled;
    }

    static boolean resolveEnabled(String enabledMode, String baseUrl, String apiKey) {
        String mode = enabledMode == null ? "auto" : enabledMode.trim().toLowerCase(Locale.ROOT);
        if ("false".equals(mode) || "off".equals(mode) || "0".equals(mode) || "disabled".equals(mode)) {
            return false;
        }
        if ("true".equals(mode) || "on".equals(mode) || "1".equals(mode) || "enabled".equals(mode)) {
            return StringUtils.hasText(baseUrl);
        }
        // auto mode: require non-blank baseUrl AND either a real API key or a local/private endpoint
        if (!StringUtils.hasText(baseUrl)) {
            return false;
        }
        if (StringUtils.hasText(apiKey) && !PLACEHOLDER_KEY.equalsIgnoreCase(apiKey)) {
            return true;
        }
        String lowerUrl = baseUrl.toLowerCase(Locale.ROOT);
        return lowerUrl.contains("://localhost")
                || lowerUrl.contains("://127.0.0.1")
                || lowerUrl.contains("://host.docker.internal");
    }

    /**
     * Compute embedding vector for input text (served from bounded LRU cache when warm).
     */
    public float[] embed(String text) {
        if (disabled) {
            throw new IllegalStateException("Embedding service is disabled");
        }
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
     * Compute embedding vectors for a batch of texts using a single OpenAI-compatible HTTP call
     * for cache misses, falling back gracefully when single-item overrides or partial caches apply.
     */
    public List<float[]> embedBatch(List<String> texts) {
        if (disabled) {
            throw new IllegalStateException("Embedding service is disabled");
        }
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (texts.size() == 1) {
            return List.of(embed(texts.get(0)));
        }

        long now = System.currentTimeMillis();
        float[][] results = new float[texts.size()][];
        List<Integer> missIndices = new ArrayList<>();
        List<String> missTexts = new ArrayList<>();

        for (int i = 0; i < texts.size(); i++) {
            String key = texts.get(i) == null ? "" : texts.get(i).trim();
            CachedVector cached = vectorCache.get(key);
            if (cached != null && cached.expireAtMs > now) {
                results[i] = cached.vector;
            } else {
                missIndices.add(i);
                missTexts.add(key);
            }
        }

        if (!missTexts.isEmpty()) {
            if (now < circuitOpenUntilMs) {
                throw new RuntimeException("Embedding service circuit open (cooldown active)");
            }
            try {
                List<float[]> fetched = fetchEmbeddingBatch(missTexts);
                if (fetched.size() != missTexts.size()) {
                    throw new RuntimeException("Embedding batch size mismatch: expected "
                            + missTexts.size() + ", got " + fetched.size());
                }
                long expireAt = System.currentTimeMillis() + VECTOR_CACHE_TTL_MS;
                for (int i = 0; i < missTexts.size(); i++) {
                    float[] vec = fetched.get(i);
                    results[missIndices.get(i)] = vec;
                    vectorCache.put(missTexts.get(i), new CachedVector(vec, expireAt));
                }
            } catch (RuntimeException e) {
                circuitOpenUntilMs = System.currentTimeMillis() + CIRCUIT_OPEN_MS;
                throw e;
            }
        }

        List<float[]> out = new ArrayList<>(results.length);
        Collections.addAll(out, results);
        return out;
    }

    /**
     * Reset offline circuit breaker (e.g. before explicit reindex).
     */
    public void resetCircuit() {
        circuitOpenUntilMs = 0L;
    }

    protected float[] fetchEmbedding(String text) {
        List<float[]> batch = fetchEmbeddingBatch(List.of(text));
        if (!batch.isEmpty()) {
            return batch.get(0);
        }
        throw new RuntimeException("Embedding service returned empty response");
    }

    @SuppressWarnings("unchecked")
    protected List<float[]> fetchEmbeddingBatch(List<String> texts) {
        if (restClient == null) {
            throw new IllegalStateException("Embedding service is disabled");
        }
        Object inputPayload = texts.size() == 1 ? texts.get(0) : texts;
        Map<String, Object> resp = restClient.post()
                .uri(endpointPath)
                .body(Map.of("model", embeddingModel, "input", inputPayload))
                .retrieve()
                .body(Map.class);
        if (resp != null && resp.containsKey("data")) {
            List<?> rawData = (List<?>) resp.get("data");
            if (rawData != null && !rawData.isEmpty()) {
                List<Map<String, Object>> items = new ArrayList<>(rawData.size());
                for (Object obj : rawData) {
                    if (obj instanceof Map<?, ?> map) {
                        items.add((Map<String, Object>) map);
                    }
                }
                items.sort(Comparator.comparingInt(m -> {
                    Object idx = m.get("index");
                    return idx instanceof Number n ? n.intValue() : 0;
                }));
                List<float[]> vectors = new ArrayList<>(items.size());
                for (Map<String, Object> item : items) {
                    List<Number> embedding = (List<Number>) item.get("embedding");
                    if (embedding == null || embedding.isEmpty()) {
                        throw new RuntimeException("Embedding service returned empty vector entry");
                    }
                    float[] result = new float[embedding.size()];
                    for (int i = 0; i < embedding.size(); i++) {
                        result[i] = embedding.get(i).floatValue();
                    }
                    vectors.add(result);
                }
                return vectors;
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
