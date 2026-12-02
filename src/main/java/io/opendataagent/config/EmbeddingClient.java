package io.opendataagent.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible Embedding API client (supports OpenAI, SiliconFlow, DashScope, Ollama, local BGE).
 */
@Slf4j
@Component
public class EmbeddingClient {

    private final RestClient restClient;
    private final String embeddingModel;
    private final String endpointPath;

    public EmbeddingClient(
            @Value("${embedding.base-url:http://localhost:8082}") String baseUrl,
            @Value("${embedding.api-key:}") String apiKey,
            @Value("${embedding.model:BAAI/bge-m3}") String embeddingModel,
            @Value("${embedding.endpoint-path:/v1/embeddings}") String endpointPath) {
        RestClient.Builder builder = RestClient.builder().baseUrl(baseUrl);
        if (StringUtils.hasText(apiKey)) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey.trim());
        }
        this.restClient = builder.build();
        this.embeddingModel = embeddingModel;
        this.endpointPath = endpointPath;
    }

    /**
     * Compute embedding vector for input text.
     */
    public float[] embed(String text) {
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
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vec[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
