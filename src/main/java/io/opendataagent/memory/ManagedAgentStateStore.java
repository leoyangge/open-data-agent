package io.opendataagent.memory;

import io.agentscope.core.state.AgentStateStore;

/**
 * Managed short-term {@link AgentStateStore} supporting per-agent namespacing,
 * message-count introspection, and pluggable storage backends ({@code memory} for
 * standalone zero-Redis deployments, {@code redis} for multi-node deployments).
 */
public interface ManagedAgentStateStore extends AgentStateStore {

    /** Default state key used by ReActAgent for {@code AgentState}. */
    String DEFAULT_AGENT_STATE_KEY = "agent_state";

    /**
     * Returns a namespaced {@link AgentStateStore} view isolated by {@code agentName}.
     */
    AgentStateStore forAgent(String agentName);

    /**
     * Returns the current cached context message count for a session and agent.
     */
    int getContextMessageCount(String sessionId, String agentName);

    /**
     * Identifies the active backing store ({@code "memory"} or {@code "redis"}).
     */
    default String storeMode() {
        return "memory";
    }
}
