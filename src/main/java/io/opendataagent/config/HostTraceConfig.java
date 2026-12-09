package io.opendataagent.config;

import io.opendataagent.agent.trace.JsonlTraceMiddleware;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;

/**
 * Registers {@link JsonlTraceMiddleware} when tracing is enabled.
 */
@Configuration
@ConditionalOnProperty(
        prefix = "data-agent.trace",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class HostTraceConfig {

    @Bean(destroyMethod = "close")
    public JsonlTraceMiddleware dataAgentJsonlTraceMiddleware(
            DataAgentTraceProperties properties) throws IOException {
        return new JsonlTraceMiddleware(
                properties.getJsonlFile(), true, properties.isFlushEveryLine());
    }
}
