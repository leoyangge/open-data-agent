package io.opendataagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * A2A remote/loopback agent endpoint properties.
 * Supports optional pluggable external A2A agents (disabled by default).
 */
@Data
@Component
@ConfigurationProperties(prefix = "a2a")
public class A2aClientProperties {

    /** Loopback SQL A2A server endpoint */
    private AgentEndpoint sqlAgent = new AgentEndpoint();

    /** Optional pluggable external A2A agent endpoint */
    private ExternalAgentEndpoint externalAgent = new ExternalAgentEndpoint();

    @Data
    public static class AgentEndpoint {
        private String baseUrl = "http://127.0.0.1:8080";
        private String agentCardPath = "/.well-known/agent-card.json";
        private long timeoutMs = 60_000L;
    }

    @Data
    public static class ExternalAgentEndpoint {
        private boolean enabled = false;
        private String name = "external-agent";
        private String description = "External domain knowledge or workflow agent via A2A";
        private String baseUrl = "http://127.0.0.1:9003";
        private String agentCardPath = "/.well-known/agent-card.json";
        private long timeoutMs = 60_000L;
    }
}
