package io.opendataagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration properties for Open Data Agent's Dual-Mode MCP Server
 * ({@code auto} | {@code managed} | {@code semantic} | {@code full}).
 */
@Data
@Component
@ConfigurationProperties(prefix = "data-agent.mcp")
public class DataAgentMcpProperties {

    /** Master switch for MCP endpoints (/mcp, /mcp/sse, /mcp/messages). */
    private boolean enabled = true;

    /**
     * Tool exposure mode:
     * <ul>
     *   <li>{@code auto}: {@code managed} when LLM is configured, {@code semantic} in Zero-LLM mode</li>
     *   <li>{@code managed}: 4 high-level tools (query_business_data, analyze_root_cause, list_metrics, list_metadata)</li>
     *   <li>{@code semantic}: 4 zero-LLM tools (search_semantic_context, execute_semantic_dsl, list_metrics, analyze_root_cause)</li>
     *   <li>{@code full}: all 6 tools</li>
     * </ul>
     */
    private String mode = "auto";

    /** Enables legacy HTTP+SSE transport (/mcp/sse + /mcp/messages) alongside Streamable HTTP (/mcp). */
    private boolean sseEnabled = true;

    /** Max PostgreSQL EXPLAIN total cost allowed for auto-execution (&lt;= 0 disables cost cap). */
    private double maxAutoCost = 50_000.0;

    /** Max PostgreSQL EXPLAIN estimated plan rows allowed for auto-execution (&lt;= 0 disables row cap). */
    private long maxAutoPlanRows = 500_000L;

    /** Default row cap returned by MCP query tools when caller omits maxRows. */
    private int defaultMaxRows = 100;

    /** Idle timeout in milliseconds for legacy /mcp/sse streams (default 30 minutes). */
    private long sseTimeoutMs = 1_800_000L;
}
