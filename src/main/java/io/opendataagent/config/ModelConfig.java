package io.opendataagent.config;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.spring.boot.openai.OpenAIProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * Primary OpenAI-compatible chat model configuration with graceful Zero-LLM startup support.
 */
@Slf4j
@Configuration
public class ModelConfig {

    public static final String DISABLED_API_KEY_SENTINEL = "__ODA_LLM_DISABLED__";
    private static final String DISABLED_MODEL_NAME = "disabled-zero-llm";
    private static final String LOCAL_NO_KEY_PLACEHOLDER = "local-no-key";

    private static final Set<String> PLACEHOLDER_KEYS = Set.of(
            "your-llm-key",
            "your-llm-api-key",
            "changeme",
            "sk-xxx",
            DISABLED_API_KEY_SENTINEL.toLowerCase(Locale.ROOT)
    );

    private static final Set<String> LOCAL_HOSTS = Set.of(
            "localhost",
            "127.0.0.1",
            "0.0.0.0",
            "host.docker.internal"
    );

    /**
     * Checks whether an OpenAI-compatible LLM connection is configured via either a real API key
     * or a local inference endpoint (e.g. Ollama / vLLM / LM Studio).
     */
    public static boolean isLlmKeyConfigured(String apiKey, String baseUrl) {
        String key = trimToNull(apiKey);
        if (key != null && !PLACEHOLDER_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
            return true;
        }
        return isLocalBaseUrl(baseUrl);
    }

    @Bean(name = "openAIChatModel")
    @Primary
    public OpenAIChatModel openAIChatModel(OpenAIProperties props) {
        String apiKey = trimToNull(props.getApiKey());
        String baseUrl = trimToNull(props.getBaseUrl());
        String modelName = trimToNull(props.getModelName());

        if (!isLlmKeyConfigured(apiKey, baseUrl)) {
            log.warn("[ModelConfig] LLM_API_KEY is not configured; starting in Zero-LLM mode (MCP semantic mode active). "
                    + "Set LLM_API_KEY to enable NL chat & managed MCP.");
            OpenAIChatModel.Builder disabledBuilder = OpenAIChatModel.builder()
                    .apiKey(DISABLED_API_KEY_SENTINEL)
                    .modelName(modelName != null ? modelName : DISABLED_MODEL_NAME)
                    .stream(props.isStream());
            if (baseUrl != null) {
                disabledBuilder.baseUrl(baseUrl);
            }
            if (trimToNull(props.getEndpointPath()) != null) {
                disabledBuilder.endpointPath(props.getEndpointPath().trim());
            }
            return disabledBuilder.build();
        }

        if (modelName == null) {
            throw new IllegalStateException(
                    "agentscope.openai.model-name must be configured");
        }
        OpenAIChatModel.Builder builder = OpenAIChatModel.builder()
                .apiKey(apiKey != null ? apiKey : LOCAL_NO_KEY_PLACEHOLDER)
                .modelName(modelName)
                .stream(props.isStream());
        if (baseUrl != null) {
            builder.baseUrl(baseUrl);
        }
        if (trimToNull(props.getEndpointPath()) != null) {
            builder.endpointPath(props.getEndpointPath().trim());
        }
        return builder.build();
    }

    private static boolean isLocalBaseUrl(String baseUrl) {
        String trimmed = trimToNull(baseUrl);
        if (trimmed == null) {
            return false;
        }
        try {
            String candidate = trimmed.contains("://") ? trimmed : ("http://" + trimmed);
            URI uri = URI.create(candidate);
            String host = uri.getHost();
            return host != null && LOCAL_HOSTS.contains(host.toLowerCase(Locale.ROOT));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
