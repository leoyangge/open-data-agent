package io.opendataagent.config;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.spring.boot.openai.OpenAIProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Primary OpenAI-compatible chat model configuration.
 */
@Configuration
public class ModelConfig {

    @Bean(name = "openAIChatModel")
    @Primary
    public OpenAIChatModel openAIChatModel(OpenAIProperties props) {
        String apiKey = trimToNull(props.getApiKey());
        if (apiKey == null) {
            throw new IllegalStateException(
                    "agentscope.openai.api-key must be configured (set LLM_API_KEY env or config/application-local.yaml)");
        }
        String modelName = trimToNull(props.getModelName());
        if (modelName == null) {
            throw new IllegalStateException(
                    "agentscope.openai.model-name must be configured");
        }
        OpenAIChatModel.Builder builder = OpenAIChatModel.builder()
                .apiKey(apiKey)
                .modelName(modelName)
                .stream(props.isStream());
        if (trimToNull(props.getBaseUrl()) != null) {
            builder.baseUrl(props.getBaseUrl().trim());
        }
        if (trimToNull(props.getEndpointPath()) != null) {
            builder.endpointPath(props.getEndpointPath().trim());
        }
        return builder.build();
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
