package io.opendataagent.agent;

import io.agentscope.core.a2a.agent.A2aAgent;
import io.agentscope.core.a2a.agent.card.WellKnownAgentCardResolver;
import io.opendataagent.config.A2aClientProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Configures A2A client beans:
 * - {@code sqlQueryA2aAgent}: loopback SQL A2A server client (always registered)
 * - {@code externalA2aAgent}: optional pluggable external A2A client (only when enabled)
 */
@Configuration
public class A2aClientConfig {

    @Bean(name = "sqlQueryA2aAgent")
    public A2aAgent sqlQueryA2aAgent(A2aClientProperties props) {
        A2aClientProperties.AgentEndpoint ep = props.getSqlAgent();
        return A2aAgent.builder()
                .name("sql-query-agent")
                .agentCardResolver(WellKnownAgentCardResolver.builder()
                        .baseUrl(ep.getBaseUrl())
                        .relativeCardPath(ep.getAgentCardPath())
                        .authHeaders(Map.of())
                        .build())
                .build();
    }

    @Bean(name = "externalA2aAgent")
    @ConditionalOnProperty(prefix = "a2a.external-agent", name = "enabled", havingValue = "true")
    public A2aAgent externalA2aAgent(A2aClientProperties props) {
        A2aClientProperties.ExternalAgentEndpoint ep = props.getExternalAgent();
        return A2aAgent.builder()
                .name(ep.getName())
                .agentCardResolver(WellKnownAgentCardResolver.builder()
                        .baseUrl(ep.getBaseUrl())
                        .relativeCardPath(ep.getAgentCardPath())
                        .authHeaders(Map.of())
                        .build())
                .build();
    }
}
