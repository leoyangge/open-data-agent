package io.opendataagent.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.agent.DataAgentModelRouter;
import io.opendataagent.agent.trace.HostTraceRecord;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.DataAgentMcpProperties;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslMetricDimension;
import io.opendataagent.semantic.analysis.RootCauseAnalysisService;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Spec-compliant Dual-Mode Model Context Protocol (MCP) JSON-RPC 2.0 server
 * supporting Streamable HTTP ({@code 2025-03-26} / {@code 2025-06-18} / {@code 2024-11-05}),
 * Zero-LLM semantic mode, structured evidence-chain outputs, {@code dryRun}, and MCP {@code resources}.
 * <p>
 * Tool exposure modes ({@code data-agent.mcp.mode}):
 * <ul>
 *   <li>{@code managed} (4 tools): {@code query_business_data}, {@code analyze_root_cause}, {@code list_metrics}, {@code list_metadata}</li>
 *   <li>{@code semantic} (4 tools, 0-LLM): {@code search_semantic_context}, {@code execute_semantic_dsl}, {@code list_metrics}, {@code analyze_root_cause}</li>
 *   <li>{@code full} (6 tools): all 6 capabilities</li>
 *   <li>{@code auto} (default): {@code managed} when LLM is configured, {@code semantic} in Zero-LLM mode</li>
 * </ul>
 * Enforces the LLM-to-SQL hard boundary: raw SQL and internal execution artifacts are unconditionally
 * rejected at any JSON nesting depth.
 */
@Slf4j
@Service
public class McpServerService {

    public static final String MODE_AUTO = "auto";
    public static final String MODE_MANAGED = "managed";
    public static final String MODE_SEMANTIC = "semantic";
    public static final String MODE_FULL = "full";

    public static final String TOOL_QUERY_BUSINESS_DATA = "query_business_data";
    public static final String TOOL_SEARCH_SEMANTIC_CONTEXT = "search_semantic_context";
    public static final String TOOL_EXECUTE_SEMANTIC_DSL = "execute_semantic_dsl";
    public static final String TOOL_ANALYZE_ROOT_CAUSE = "analyze_root_cause";
    public static final String TOOL_LIST_METRICS = "list_metrics";
    public static final String TOOL_LIST_METADATA = "list_metadata";

    private static final List<String> MANAGED_MODE_TOOLS = List.of(
            TOOL_QUERY_BUSINESS_DATA,
            TOOL_ANALYZE_ROOT_CAUSE,
            TOOL_LIST_METRICS,
            TOOL_LIST_METADATA);
    private static final List<String> SEMANTIC_MODE_TOOLS = List.of(
            TOOL_SEARCH_SEMANTIC_CONTEXT,
            TOOL_EXECUTE_SEMANTIC_DSL,
            TOOL_LIST_METRICS,
            TOOL_ANALYZE_ROOT_CAUSE);
    private static final List<String> FULL_MODE_TOOLS = List.of(
            TOOL_QUERY_BUSINESS_DATA,
            TOOL_SEARCH_SEMANTIC_CONTEXT,
            TOOL_EXECUTE_SEMANTIC_DSL,
            TOOL_ANALYZE_ROOT_CAUSE,
            TOOL_LIST_METRICS,
            TOOL_LIST_METADATA);
    private static final Set<String> ALL_KNOWN_TOOLS = Set.copyOf(FULL_MODE_TOOLS);

    public static final String DEFAULT_PROTOCOL_VERSION = "2025-03-26";
    public static final List<String> SUPPORTED_PROTOCOL_VERSIONS = List.of(
            "2025-06-18", "2025-03-26", "2024-11-05");

    public static final String RESOURCE_DSL_SCHEMA_URI = "oda://dsl-schema";
    public static final String RESOURCE_METRICS_URI = "oda://metrics";

    private static final String JSONRPC_VERSION = "2.0";
    private static final String SERVER_NAME = "open-data-agent";
    private static final int DEFAULT_LIST_METRICS_LIMIT = 50;
    private static final int MAX_LIST_METRICS_LIMIT = 200;

    private static final int ERR_PARSE = -32700;
    private static final int ERR_INVALID_REQUEST = -32600;
    private static final int ERR_METHOD_NOT_FOUND = -32601;
    private static final int ERR_INVALID_PARAMS = -32602;
    private static final int ERR_INTERNAL = -32603;

    private static final Set<String> FORBIDDEN_SQL_ARG_KEYS = Set.of(
            "sql", "raw_sql", "rawsql", "sql_query", "sqlquery", "sql_text", "sqltext",
            "jdbc_params", "compiled_plan", "enriched_dsl");

    private final SemanticQueryPipeline pipeline;
    private final RootCauseAnalysisService rootCauseAnalysisService;
    private final IDslMetaDataService metaDataService;
    private final DataAgentConfirmProperties confirmProperties;
    private final DataAgentMcpProperties mcpProperties;
    private final DataAgentModelRouter modelRouter;
    private final String serverVersion;

    private volatile McpCallTraceHook traceHook;
    private volatile HostTraceRecorder traceRecorder;

    /**
     * HTTP-level MCP JSON-RPC dispatch result (supports HTTP 202 Accepted for notifications
     * and {@code MCP-Protocol-Version} header negotiation).
     */
    public record RpcResponse(int httpStatus, String protocolVersion, Map<String, Object> body) {
    }

    /**
     * Structured audit event emitted after every MCP {@code tools/call} invocation
     * for host trace / observability integration.
     */
    public record McpToolAuditEvent(
            String toolName,
            String mode,
            String domain,
            String questionOrSummary,
            String dslJson,
            String compiledSql,
            Double explainCost,
            Long explainPlanRows,
            Integer rowCount,
            boolean dryRun,
            boolean success,
            String status,
            String errorMessage,
            long durationMs,
            Map<String, String> userContext) {
    }

    /**
     * Optional callback hook notified on every MCP tool call (wired to HostTraceRecorder in Wave 2).
     */
    @FunctionalInterface
    public interface McpCallTraceHook {
        void onToolCall(McpToolAuditEvent event);
    }

    public McpServerService(
            SemanticQueryPipeline pipeline,
            RootCauseAnalysisService rootCauseAnalysisService,
            IDslMetaDataService metaDataService,
            DataAgentConfirmProperties confirmProperties) {
        this(pipeline, rootCauseAnalysisService, metaDataService, confirmProperties,
                new DataAgentMcpProperties(), null, "0.6.1");
    }

    public McpServerService(
            SemanticQueryPipeline pipeline,
            RootCauseAnalysisService rootCauseAnalysisService,
            IDslMetaDataService metaDataService,
            DataAgentConfirmProperties confirmProperties,
            String serverVersion) {
        this(pipeline, rootCauseAnalysisService, metaDataService, confirmProperties,
                new DataAgentMcpProperties(), null, serverVersion);
    }

    @Autowired
    public McpServerService(
            SemanticQueryPipeline pipeline,
            @Autowired(required = false) RootCauseAnalysisService rootCauseAnalysisService,
            IDslMetaDataService metaDataService,
            @Autowired(required = false) DataAgentConfirmProperties confirmProperties,
            @Autowired(required = false) DataAgentMcpProperties mcpProperties,
            @Autowired(required = false) DataAgentModelRouter modelRouter,
            @Value("${info.app.version:0.6.1}") String serverVersion) {
        this.pipeline = pipeline;
        this.rootCauseAnalysisService = rootCauseAnalysisService;
        this.metaDataService = metaDataService;
        this.confirmProperties = confirmProperties;
        this.mcpProperties = mcpProperties != null ? mcpProperties : new DataAgentMcpProperties();
        this.modelRouter = modelRouter;
        this.serverVersion = (serverVersion == null || serverVersion.isBlank()) ? "0.6.1" : serverVersion.trim();
    }

    @Autowired(required = false)
    public void setTraceHook(McpCallTraceHook traceHook) {
        this.traceHook = traceHook;
    }

    @Autowired(required = false)
    public void setTraceRecorder(HostTraceRecorder traceRecorder) {
        this.traceRecorder = traceRecorder;
    }

    /**
     * Resolves the active MCP tool exposure mode: {@code managed}, {@code semantic}, or {@code full}.
     */
    public String resolveEffectiveMode() {
        String configured = mcpProperties.getMode();
        if (configured == null || configured.isBlank()) {
            configured = MODE_AUTO;
        }
        return switch (configured.trim().toLowerCase(Locale.ROOT)) {
            case MODE_MANAGED -> MODE_MANAGED;
            case MODE_SEMANTIC -> MODE_SEMANTIC;
            case MODE_FULL -> MODE_FULL;
            default -> (modelRouter == null || modelRouter.isLlmConfigured())
                    ? MODE_MANAGED
                    : MODE_SEMANTIC;
        };
    }

    /**
     * Backward-compatible JSON-RPC entry point returning the JSON-RPC response body directly.
     */
    public Map<String, Object> handleRpc(String rawBody, Map<String, String> userContext) {
        RpcResponse response = handleRpcDetailed(rawBody, userContext, null);
        return response.body() != null ? response.body() : Map.of();
    }

    /**
     * Detailed JSON-RPC 2.0 entry point supporting protocol negotiation and HTTP 202 notifications.
     */
    public RpcResponse handleRpcDetailed(String rawBody, Map<String, String> userContext) {
        return handleRpcDetailed(rawBody, userContext, null);
    }

    /**
     * Detailed JSON-RPC 2.0 entry point accepting optional incoming {@code MCP-Protocol-Version} header.
     */
    public RpcResponse handleRpcDetailed(
            String rawBody, Map<String, String> userContext, String headerProtocolVersion) {
        String defaultVersion = negotiateProtocolVersion(headerProtocolVersion);

        if (!mcpProperties.isEnabled()) {
            return new RpcResponse(404, defaultVersion,
                    errorResponse(null, ERR_INVALID_REQUEST, "MCP server is disabled"));
        }
        if (rawBody == null || rawBody.isBlank()) {
            return new RpcResponse(200, defaultVersion,
                    errorResponse(null, ERR_INVALID_REQUEST, "Empty JSON-RPC request body"));
        }

        JSONObject req;
        try {
            req = JSON.parseObject(rawBody);
        } catch (Exception e) {
            return new RpcResponse(200, defaultVersion,
                    errorResponse(null, ERR_PARSE, "Invalid JSON payload"));
        }
        if (req == null) {
            return new RpcResponse(200, defaultVersion,
                    errorResponse(null, ERR_INVALID_REQUEST, "JSON-RPC payload must be an object"));
        }

        boolean hasId = req.containsKey("id") && req.get("id") != null;
        Object id = req.get("id");
        String version = req.getString("jsonrpc");
        String method = req.getString("method");
        if (!JSONRPC_VERSION.equals(version) || method == null || method.isBlank()) {
            return new RpcResponse(200, defaultVersion,
                    errorResponse(id, ERR_INVALID_REQUEST, "Invalid JSON-RPC 2.0 envelope"));
        }

        JSONObject params = req.getJSONObject("params");
        if (params == null) {
            params = new JSONObject();
        }

        String trimmedMethod = method.trim();
        if (trimmedMethod.startsWith("notifications/")) {
            if (!hasId) {
                return new RpcResponse(202, defaultVersion, null);
            }
            return new RpcResponse(200, defaultVersion, successResponse(id, Map.of()));
        }

        try {
            return switch (trimmedMethod) {
                case "initialize" -> {
                    String negotiated = negotiateProtocolVersion(params.getString("protocolVersion"));
                    yield new RpcResponse(200, negotiated,
                            successResponse(id, buildInitializeResult(negotiated)));
                }
                case "ping" -> new RpcResponse(200, defaultVersion, successResponse(id, Map.of()));
                case "tools/list" -> new RpcResponse(200, defaultVersion,
                        successResponse(id, Map.of("tools", buildToolDescriptors(resolveEffectiveMode()))));
                case "tools/call" -> new RpcResponse(200, defaultVersion,
                        handleToolCall(id, params, userContext == null ? Map.of() : userContext));
                case "resources/list" -> new RpcResponse(200, defaultVersion,
                        successResponse(id, Map.of("resources", buildResourceDescriptors())));
                case "resources/read" -> new RpcResponse(200, defaultVersion,
                        handleResourceRead(id, params));
                default -> new RpcResponse(200, defaultVersion,
                        errorResponse(id, ERR_METHOD_NOT_FOUND, "Method not found: " + method));
            };
        } catch (Exception e) {
            log.error("[MCP] Unexpected error handling method={}", method, e);
            return new RpcResponse(200, defaultVersion,
                    errorResponse(id, ERR_INTERNAL, "Internal error: " + e.getMessage()));
        }
    }

    private String negotiateProtocolVersion(String requested) {
        if (requested != null && !requested.isBlank()) {
            String trimmed = requested.trim();
            if (SUPPORTED_PROTOCOL_VERSIONS.contains(trimmed)) {
                return trimmed;
            }
        }
        return DEFAULT_PROTOCOL_VERSION;
    }

    private Map<String, Object> buildInitializeResult(String negotiatedVersion) {
        String effectiveMode = resolveEffectiveMode();
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("tools", Map.of("listChanged", false));
        capabilities.put("resources", Map.of("subscribe", false, "listChanged", false));

        Map<String, Object> serverInfo = new LinkedHashMap<>();
        serverInfo.put("name", SERVER_NAME);
        serverInfo.put("version", serverVersion);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", negotiatedVersion);
        result.put("capabilities", capabilities);
        result.put("serverInfo", serverInfo);
        result.put("instructions", buildServerInstructions(effectiveMode));
        return result;
    }

    private static String buildServerInstructions(String mode) {
        return switch (mode) {
            case MODE_SEMANTIC -> "Open Data Agent MCP Server (semantic 0-LLM mode). "
                    + "Call search_semantic_context first to retrieve valid metric/dimension/entity/filter codes and DSL schema hints, "
                    + "then construct a structured SemanticQueryDSL JSON and invoke execute_semantic_dsl "
                    + "(optionally with dryRun=true to inspect compiled SQL and PostgreSQL EXPLAIN cost). "
                    + "Raw SQL is never accepted.";
            case MODE_FULL -> "Open Data Agent MCP Server (full dual mode). "
                    + "Use query_business_data for end-to-end natural-language analytics, or search_semantic_context + "
                    + "execute_semantic_dsl for direct 0-LLM semantic DSL execution. Raw SQL is never accepted.";
            default -> "Open Data Agent MCP Server (managed mode). "
                    + "Use query_business_data for natural-language queries (supports dryRun=true), "
                    + "analyze_root_cause for multi-dimension anomaly attribution, and list_metrics / list_metadata for catalog discovery. "
                    + "Raw SQL is never accepted.";
        };
    }

    /**
     * Returns the ordered whitelist of tool names exposed and permitted in the given MCP mode.
     * Single source of truth shared by {@code tools/list} and {@code tools/call}.
     */
    public List<String> allowedToolsForMode(String mode) {
        String normalized = mode == null ? MODE_MANAGED : mode.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case MODE_SEMANTIC -> SEMANTIC_MODE_TOOLS;
            case MODE_FULL -> FULL_MODE_TOOLS;
            default -> MANAGED_MODE_TOOLS;
        };
    }

    /**
     * Checks whether {@code toolName} is allowed in the given MCP mode.
     */
    public boolean isToolAllowedInMode(String toolName, String mode) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        return allowedToolsForMode(mode).contains(toolName.trim());
    }

    private List<Map<String, Object>> buildToolDescriptors(String mode) {
        return allowedToolsForMode(mode).stream()
                .map(this::descriptorForTool)
                .toList();
    }

    private Map<String, Object> descriptorForTool(String toolName) {
        return switch (toolName) {
            case TOOL_QUERY_BUSINESS_DATA -> descriptorQueryBusinessData();
            case TOOL_SEARCH_SEMANTIC_CONTEXT -> descriptorSearchSemanticContext();
            case TOOL_EXECUTE_SEMANTIC_DSL -> descriptorExecuteSemanticDsl();
            case TOOL_ANALYZE_ROOT_CAUSE -> descriptorAnalyzeRootCause();
            case TOOL_LIST_METRICS -> descriptorListMetrics();
            case TOOL_LIST_METADATA -> descriptorListMetadata();
            default -> throw new IllegalArgumentException("Unknown MCP tool descriptor: " + toolName);
        };
    }

    private Map<String, Object> descriptorQueryBusinessData() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("question", prop("string", "Natural language business data question"));
        props.put("domain", prop("string", "Optional business domain code to scope semantic metadata"));
        props.put("dryRun", prop("boolean", "When true, compiles DSL to SQL and runs EXPLAIN only without executing"));
        props.put("maxRows", prop("integer", "Optional maximum number of rows to return (capped by server safety limit)"));
        return toolDescriptor(
                "query_business_data",
                "Query business metrics, comparisons, trends, or details in natural language via Open Data Agent's "
                        + "deterministic PostgreSQL NL2DSL2SQL read-only pipeline (RLS enforced; returns structured evidence chain; raw SQL is never accepted).",
                props,
                List.of("question"));
    }

    private Map<String, Object> descriptorSearchSemanticContext() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("question", prop("string", "Natural language question or analytics topic to retrieve relevant semantic metadata"));
        props.put("domain", prop("string", "Optional business domain code to scope candidate metrics, dimensions, and entities"));
        return toolDescriptor(
                "search_semantic_context",
                "0-LLM hybrid retrieval (lexical + synonym + enum + optional pgvector HNSW) returning candidate metrics, "
                        + "dimensions (with enum values), entities, named filters, golden cases, and SemanticQueryDSL schema hints.",
                props,
                List.of("question"));
    }

    private Map<String, Object> descriptorExecuteSemanticDsl() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("dsl", prop("object", "Structured SemanticQueryDSL JSON object (see search_semantic_context or oda://dsl-schema)"));
        props.put("domain", prop("string", "Optional business domain code; enforces fail-closed domain isolation"));
        props.put("dryRun", prop("boolean", "When true, runs validation, enrichment, SQL translation, AST safety, and EXPLAIN without executing"));
        props.put("maxRows", prop("integer", "Optional maximum number of rows to return (capped by server safety limit)"));
        props.put("question", prop("string", "Optional natural language question or label for trace and audit logging"));
        return toolDescriptor(
                "execute_semantic_dsl",
                "0-LLM deterministic semantic DSL compiler and read-only executor. Validates, enriches (BFS JOIN + 1:N fan-out guard + "
                        + "SYSTEM & fail-closed RLS), translates to PostgreSQL SQL, checks AST safety + EXPLAIN cost, and executes read-only.",
                props,
                List.of("dsl"));
    }

    private Map<String, Object> descriptorAnalyzeRootCause() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("metric", prop("string", "Target metric code or name (e.g. oee, yield_rate, total_output, equipment_downtime)"));
        props.put("direction", prop("string", "Optional anomaly direction: DROP or SPIKE"));
        props.put("timeRangePreset", prop("string", "Optional period window: LAST_24_HOURS, YESTERDAY, LAST_7_DAYS, LAST_30_DAYS, THIS_MONTH, LAST_MONTH"));
        props.put("compareMode", prop("string", "Optional comparison mode: MOM (default) or YOY"));
        props.put("filterDimension", prop("string", "Optional dimension code to scope drill-down"));
        props.put("filterValue", prop("string", "Optional dimension value (paired with filterDimension)"));
        props.put("domain", prop("string", "Optional business domain code"));
        return toolDescriptor(
                "analyze_root_cause",
                "Run deterministic multi-dimension root-cause attribution (period-over-period Rate+Mix decomposition or weighted snapshot) "
                        + "for a semantic metric using read-only execution and RLS enforcement.",
                props,
                List.of("metric"));
    }

    private Map<String, Object> descriptorListMetrics() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("domain", prop("string", "Optional business domain code filter"));
        props.put("keyword", prop("string", "Optional keyword substring filter matching metric code, name, entity, or description"));
        props.put("limit", prop("integer", "Optional max items to return (default 50, max 200)"));
        return toolDescriptor(
                "list_metrics",
                "List registered semantic metrics (code, name, entity, unit, polarity, description, allowedDimensions).",
                props,
                List.of());
    }

    private Map<String, Object> descriptorListMetadata() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("domain", prop("string", "Optional business domain code filter"));
        props.put("entity", prop("string", "Optional entity code filter"));
        props.put("includeEnumValues", prop("boolean", "Whether to include dimension enum values (default true)"));
        return toolDescriptor(
                "list_metadata",
                "List registered semantic entities (with defaultTimeColumn), dimensions (with optional enumValues), and named business filters.",
                props,
                List.of());
    }

    private List<Map<String, Object>> buildResourceDescriptors() {
        Map<String, Object> dslSchema = new LinkedHashMap<>();
        dslSchema.put("uri", RESOURCE_DSL_SCHEMA_URI);
        dslSchema.put("name", "SemanticQueryDSL Schema Reference");
        dslSchema.put("description", "Structured SemanticQueryDSL field reference, time presets, filter operators, and examples");
        dslSchema.put("mimeType", "application/json");

        Map<String, Object> metricsCatalog = new LinkedHashMap<>();
        metricsCatalog.put("uri", RESOURCE_METRICS_URI);
        metricsCatalog.put("name", "Registered Semantic Metrics Catalog");
        metricsCatalog.put("description", "Catalog of registered business metrics with units, polarities, entities, and compatible dimensions");
        metricsCatalog.put("mimeType", "application/json");

        return List.of(dslSchema, metricsCatalog);
    }

    private Map<String, Object> handleResourceRead(Object id, JSONObject params) {
        String uri = trimToNull(params.getString("uri"));
        if (uri == null) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Missing required parameter: uri");
        }
        return switch (uri) {
            case RESOURCE_DSL_SCHEMA_URI -> {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("uri", RESOURCE_DSL_SCHEMA_URI);
                payload.put("serverName", SERVER_NAME);
                payload.put("serverVersion", serverVersion);
                payload.putAll(SemanticQueryPipeline.buildDslSchemaHint());

                Map<String, Object> content = new LinkedHashMap<>();
                content.put("uri", RESOURCE_DSL_SCHEMA_URI);
                content.put("mimeType", "application/json");
                content.put("text", JSON.toJSONString(payload));
                yield successResponse(id, Map.of("contents", List.of(content)));
            }
            case RESOURCE_METRICS_URI -> {
                Map<String, Object> catalog = buildMetricsCatalog(null, null, MAX_LIST_METRICS_LIMIT);
                Map<String, Object> content = new LinkedHashMap<>();
                content.put("uri", RESOURCE_METRICS_URI);
                content.put("mimeType", "application/json");
                content.put("text", JSON.toJSONString(catalog));
                yield successResponse(id, Map.of("contents", List.of(content)));
            }
            default -> errorResponse(id, ERR_INVALID_PARAMS, "Unknown resource URI: " + uri);
        };
    }

    private Map<String, Object> handleToolCall(Object id, JSONObject params, Map<String, String> userContext) {
        String toolName = params.getString("name");
        if (toolName == null || toolName.isBlank()) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Missing required parameter: name");
        }
        String name = toolName.trim();
        String effectiveMode = resolveEffectiveMode();
        if (!ALL_KNOWN_TOOLS.contains(name)) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Unknown tool: " + name);
        }
        if (!isToolAllowedInMode(name, effectiveMode)) {
            String allowed = String.join(", ", allowedToolsForMode(effectiveMode));
            String msg = "Tool '" + name + "' is not allowed in MCP mode '" + effectiveMode
                    + "'. Allowed tools: [" + allowed + "].";
            log.warn("[MCP] Blocked disallowed tool call: tool={}, mode={}", name, effectiveMode);
            return errorResponse(id, ERR_INVALID_PARAMS, msg);
        }

        JSONObject args = params.getJSONObject("arguments");
        if (args == null) {
            args = new JSONObject();
        }
        String forbiddenKey = findForbiddenSqlKey(args);
        if (forbiddenKey != null) {
            return errorResponse(id, ERR_INVALID_PARAMS,
                    "Raw SQL / internal execution parameter '" + forbiddenKey
                            + "' is forbidden; use natural language questions or structured SemanticQueryDSL only.");
        }

        return switch (name) {
            case TOOL_QUERY_BUSINESS_DATA -> executeQueryBusinessData(id, args, userContext);
            case TOOL_SEARCH_SEMANTIC_CONTEXT -> executeSearchSemanticContext(id, args, userContext);
            case TOOL_EXECUTE_SEMANTIC_DSL -> executeSemanticDsl(id, args, userContext);
            case TOOL_ANALYZE_ROOT_CAUSE -> executeAnalyzeRootCause(id, args, userContext);
            case TOOL_LIST_METRICS -> executeListMetrics(id, args, userContext);
            case TOOL_LIST_METADATA -> executeListMetadata(id, args, userContext);
            default -> errorResponse(id, ERR_INVALID_PARAMS, "Unknown tool: " + name);
        };
    }

    private Map<String, Object> executeQueryBusinessData(
            Object id, JSONObject args, Map<String, String> userContext) {
        long startNs = System.nanoTime();
        String question = trimToNull(args.getString("question"));
        if (question == null) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Missing required argument: question");
        }
        String domain = trimToNull(args.getString("domain"));
        boolean dryRun = Boolean.TRUE.equals(args.getBoolean("dryRun"));
        Integer maxRows = resolveRequestedMaxRows(args);

        if (modelRouter != null && !modelRouter.isLlmConfigured()) {
            String msg = "LLM_API_KEY is not configured (Zero-LLM mode active). "
                    + "Use search_semantic_context + execute_semantic_dsl instead, or configure LLM_API_KEY.";
            Map<String, Object> errPayload = new LinkedHashMap<>();
            errPayload.put("status", "ERROR");
            errPayload.put("failureStage", "LLM_NOT_CONFIGURED");
            errPayload.put("failureReason", msg);
            errPayload.put("message", msg);
            String traceId = recordToolTrace(new McpToolAuditEvent(
                    "query_business_data", resolveEffectiveMode(), domain, question,
                    null, null, null, null, 0, dryRun, false, "ERROR", msg,
                    elapsedMs(startNs), userContext), "LLM_NOT_CONFIGURED");
            if (traceId != null) {
                errPayload.put("traceId", traceId);
            }
            return successResponse(id, toolResult(JSON.toJSONString(errPayload), errPayload, true));
        }

        AgentSessionContext session = new AgentSessionContext();
        session.setSessionId("mcp-" + UUID.randomUUID());
        session.setDomainCode(domain);
        session.setUserContext(userContext);
        session.setQuestion(question);

        try {
            SemanticQueryPipeline.PipelineExecutionReport report = pipeline.runNaturalLanguageDetailed(
                    question, session, dryRun, maxRows,
                    mcpProperties.getMaxAutoCost(), mcpProperties.getMaxAutoPlanRows());
            Map<String, Object> structured = toStructuredExecutionResult(report);
            boolean isError = isErrorStatus(report.status());
            String traceId = recordToolTrace(new McpToolAuditEvent(
                    "query_business_data", resolveEffectiveMode(), domain, question,
                    report.dslJson(), report.compiledSql(), report.explainCost(), report.explainPlanRows(),
                    report.rowCount(), dryRun, !isError, report.status(), report.failureReason(),
                    elapsedMs(startNs), userContext), report.failureStage());
            if (traceId != null) {
                structured.put("traceId", traceId);
            }
            return successResponse(id, toolResult(JSON.toJSONString(structured), structured, isError));
        } catch (Exception e) {
            log.warn("[MCP] query_business_data failed: {}", e.getMessage());
            String msg = "Query failed: " + e.getMessage();
            Map<String, Object> errPayload = errorResultPayload("INTERNAL_ERROR", msg);
            String traceId = recordToolTrace(new McpToolAuditEvent(
                    "query_business_data", resolveEffectiveMode(), domain, question,
                    null, null, null, null, 0, dryRun, false, "ERROR", msg,
                    elapsedMs(startNs), userContext), "INTERNAL_ERROR");
            if (traceId != null) {
                errPayload.put("traceId", traceId);
            }
            return successResponse(id, toolResult(JSON.toJSONString(errPayload), errPayload, true));
        }
    }

    private Map<String, Object> executeSearchSemanticContext(
            Object id, JSONObject args, Map<String, String> userContext) {
        long startNs = System.nanoTime();
        String question = trimToNull(args.getString("question"));
        if (question == null) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Missing required argument: question");
        }
        String domain = trimToNull(args.getString("domain"));

        try {
            SemanticQueryPipeline.SemanticContextReport ctx = pipeline.searchSemanticContext(question, domain);
            Map<String, Object> structured = new LinkedHashMap<>();
            structured.put("domain", ctx.domain());
            structured.put("metrics", ctx.metrics());
            structured.put("dimensions", ctx.dimensions());
            structured.put("entities", ctx.entities());
            structured.put("namedFilters", ctx.namedFilters());
            structured.put("goldenCases", ctx.goldenCases());
            structured.put("dslSchemaHint", ctx.dslSchemaHint());
            structured.put("formattedContext", ctx.formattedContext());

            String traceId = recordToolTrace(new McpToolAuditEvent(
                    "search_semantic_context", resolveEffectiveMode(), domain, question,
                    null, null, null, null,
                    ctx.metrics() != null ? ctx.metrics().size() : 0,
                    false, true, "OK", null, elapsedMs(startNs), userContext), null);
            if (traceId != null) {
                structured.put("traceId", traceId);
            }

            StringBuilder readable = new StringBuilder();
            if (ctx.formattedContext() != null && !ctx.formattedContext().isBlank()) {
                readable.append(ctx.formattedContext().trim()).append("\n\n");
            }
            readable.append("SemanticQueryDSL Schema Hint:\n")
                    .append(JSON.toJSONString(ctx.dslSchemaHint()));

            return successResponse(id, toolResult(readable.toString(), structured, false));
        } catch (Exception e) {
            log.warn("[MCP] search_semantic_context failed: {}", e.getMessage());
            String msg = "Semantic context search failed: " + e.getMessage();
            Map<String, Object> errPayload = errorResultPayload("RETRIEVAL_FAILED", msg);
            String traceId = recordToolTrace(new McpToolAuditEvent(
                    "search_semantic_context", resolveEffectiveMode(), domain, question,
                    null, null, null, null, 0, false, false, "ERROR", msg,
                    elapsedMs(startNs), userContext), "RETRIEVAL_FAILED");
            if (traceId != null) {
                errPayload.put("traceId", traceId);
            }
            return successResponse(id, toolResult(JSON.toJSONString(errPayload), errPayload, true));
        }
    }

    private Map<String, Object> executeSemanticDsl(
            Object id, JSONObject args, Map<String, String> userContext) {
        long startNs = System.nanoTime();
        Object rawDslObj = args.get("dsl");
        if (!(rawDslObj instanceof Map<?, ?> rawMap) || rawMap.isEmpty()) {
            return errorResponse(id, ERR_INVALID_PARAMS,
                    "Missing or invalid required argument: dsl (must be a non-empty SemanticQueryDSL JSON object)");
        }
        String rawDslJson = JSON.toJSONString(rawDslObj);
        SemanticQueryDSL dsl;
        try {
            dsl = JSON.parseObject(rawDslJson, SemanticQueryDSL.class);
        } catch (Exception e) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Failed to parse SemanticQueryDSL: " + e.getMessage());
        }
        if (dsl == null) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Parsed SemanticQueryDSL is empty");
        }

        String domain = trimToNull(args.getString("domain"));
        boolean dryRun = Boolean.TRUE.equals(args.getBoolean("dryRun"));
        Integer maxRows = resolveRequestedMaxRows(args);
        String question = trimToNull(args.getString("question"));
        String auditQuestion = question != null ? question : summarizeDsl(dsl);

        AgentSessionContext session = new AgentSessionContext();
        session.setSessionId("mcp-dsl-" + UUID.randomUUID());
        session.setDomainCode(domain);
        session.setUserContext(userContext);
        if (question != null) {
            session.setQuestion(question);
        }
        session.setDsl(dsl);
        session.setDslJson(rawDslJson);

        try {
            SemanticQueryPipeline.PipelineExecutionReport report = pipeline.runSemanticDslDetailed(
                    dsl, session, dryRun, maxRows,
                    mcpProperties.getMaxAutoCost(), mcpProperties.getMaxAutoPlanRows());
            Map<String, Object> structured = toStructuredExecutionResult(report);
            boolean isError = isErrorStatus(report.status());
            String traceId = recordToolTrace(new McpToolAuditEvent(
                    TOOL_EXECUTE_SEMANTIC_DSL, resolveEffectiveMode(), domain, auditQuestion,
                    report.dslJson() != null ? report.dslJson() : rawDslJson,
                    report.compiledSql(), report.explainCost(), report.explainPlanRows(),
                    report.rowCount(), dryRun, !isError, report.status(), report.failureReason(),
                    elapsedMs(startNs), userContext), report.failureStage());
            if (traceId != null) {
                structured.put("traceId", traceId);
            }
            return successResponse(id, toolResult(JSON.toJSONString(structured), structured, isError));
        } catch (Exception e) {
            log.warn("[MCP] execute_semantic_dsl failed: {}", e.getMessage());
            String msg = "Semantic DSL execution failed: " + e.getMessage();
            Map<String, Object> errPayload = errorResultPayload("DSL_EXEC_FAILED", msg);
            String traceId = recordToolTrace(new McpToolAuditEvent(
                    TOOL_EXECUTE_SEMANTIC_DSL, resolveEffectiveMode(), domain, auditQuestion,
                    rawDslJson, null, null, null, 0, dryRun, false, "ERROR", msg,
                    elapsedMs(startNs), userContext), "DSL_EXEC_FAILED");
            if (traceId != null) {
                errPayload.put("traceId", traceId);
            }
            return successResponse(id, toolResult(JSON.toJSONString(errPayload), errPayload, true));
        }
    }

    private Map<String, Object> executeAnalyzeRootCause(
            Object id, JSONObject args, Map<String, String> userContext) {
        long startNs = System.nanoTime();
        String metric = trimToNull(args.getString("metric"));
        if (metric == null) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Missing required argument: metric");
        }
        String domain = trimToNull(args.getString("domain"));
        if (rootCauseAnalysisService == null) {
            String msg = "Root-cause analysis service is unavailable";
            Map<String, Object> errPayload = errorResultPayload("SERVICE_UNAVAILABLE", msg);
            String traceId = recordToolTrace(new McpToolAuditEvent(
                    "analyze_root_cause", resolveEffectiveMode(), domain, metric,
                    null, null, null, null, 0, false, false, "ERROR", msg,
                    elapsedMs(startNs), userContext), "SERVICE_UNAVAILABLE");
            if (traceId != null) {
                errPayload.put("traceId", traceId);
            }
            return successResponse(id, toolResult(msg, errPayload, true));
        }
        try {
            RootCauseAnalysisService.RootCauseReport report = rootCauseAnalysisService.analyze(
                    metric,
                    trimToNull(args.getString("direction")),
                    trimToNull(args.getString("timeRangePreset")),
                    trimToNull(args.getString("compareMode")),
                    trimToNull(args.getString("filterDimension")),
                    trimToNull(args.getString("filterValue")),
                    null,
                    domain,
                    userContext);
            Map<String, Object> structured = toStructuredRootCauseReport(report);
            int drillCount = report.getDrilldowns() != null ? report.getDrilldowns().size() : 0;
            String traceId = recordToolTrace(new McpToolAuditEvent(
                    "analyze_root_cause", resolveEffectiveMode(), domain, metric,
                    null, null, null, null, drillCount, false, true, "OK", null,
                    elapsedMs(startNs), userContext), null);
            if (traceId != null) {
                structured.put("traceId", traceId);
            }
            return successResponse(id, toolResult(report.toMarkdownSummary(), structured, false));
        } catch (Exception e) {
            log.warn("[MCP] analyze_root_cause failed: metric={}, error={}", metric, e.getMessage());
            String msg = "Root-cause analysis failed: " + e.getMessage();
            Map<String, Object> errPayload = errorResultPayload("RCA_FAILED", msg);
            String traceId = recordToolTrace(new McpToolAuditEvent(
                    "analyze_root_cause", resolveEffectiveMode(), domain, metric,
                    null, null, null, null, 0, false, false, "ERROR", msg,
                    elapsedMs(startNs), userContext), "RCA_FAILED");
            if (traceId != null) {
                errPayload.put("traceId", traceId);
            }
            return successResponse(id, toolResult(msg, errPayload, true));
        }
    }

    private Map<String, Object> executeListMetrics(
            Object id, JSONObject args, Map<String, String> userContext) {
        long startNs = System.nanoTime();
        String domain = trimToNull(args.getString("domain"));
        String keyword = trimToNull(args.getString("keyword"));
        int limit = DEFAULT_LIST_METRICS_LIMIT;
        Integer reqLimit = args.getInteger("limit");
        if (reqLimit != null && reqLimit > 0) {
            limit = Math.min(reqLimit, MAX_LIST_METRICS_LIMIT);
        }

        Map<String, Object> payload = buildMetricsCatalog(domain, keyword, limit);
        int count = payload.get("count") instanceof Integer c ? c : 0;
        String traceId = recordToolTrace(new McpToolAuditEvent(
                "list_metrics", resolveEffectiveMode(), domain,
                keyword != null ? ("keyword=" + keyword) : "list_metrics",
                null, null, null, null, count, false, true, "OK", null,
                elapsedMs(startNs), userContext), null);
        if (traceId != null) {
            payload.put("traceId", traceId);
        }
        return successResponse(id, toolResult(JSON.toJSONString(payload), payload, false));
    }

    private Map<String, Object> buildMetricsCatalog(String domain, String keyword, int limit) {
        Set<String> allowedEntities = resolveDomainEntityCodes(domain);
        String lowerKw = keyword != null ? keyword.toLowerCase(Locale.ROOT) : null;

        List<DslMetric> metrics = metaDataService.getAllMetrics();
        List<Map<String, Object>> items = new ArrayList<>();
        int totalMatched = 0;
        if (metrics != null) {
            for (DslMetric m : metrics) {
                if (m == null) {
                    continue;
                }
                if (allowedEntities != null && !allowedEntities.contains(m.getEntityCode())) {
                    continue;
                }
                if (lowerKw != null && !matchesMetricKeyword(m, lowerKw)) {
                    continue;
                }
                totalMatched++;
                if (items.size() >= limit) {
                    continue;
                }
                List<String> allowedDims = resolveAllowedDimensions(m.getMetricCode());
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("metricCode", m.getMetricCode());
                item.put("metricName", m.getMetricName());
                item.put("entityCode", m.getEntityCode());
                item.put("metricType", m.getMetricType());
                item.put("unit", m.getUnit());
                item.put("polarity", m.resolvedPolarity());
                item.put("description", m.getDescription());
                item.put("allowedDimensions", allowedDims);
                items.add(item);
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("domain", domain);
        if (keyword != null) {
            payload.put("keyword", keyword);
        }
        payload.put("count", items.size());
        payload.put("totalMatched", totalMatched);
        payload.put("truncated", totalMatched > items.size());
        payload.put("metrics", items);
        return payload;
    }

    private List<String> resolveAllowedDimensions(String metricCode) {
        if (metricCode == null || metricCode.isBlank()) {
            return List.of();
        }
        List<DslMetricDimension> rels = metaDataService.getMetricDimensionsByMetricCode(metricCode);
        if (rels == null || rels.isEmpty()) {
            return List.of();
        }
        return rels.stream()
                .filter(Objects::nonNull)
                .map(DslMetricDimension::getDimensionCode)
                .filter(c -> c != null && !c.isBlank())
                .distinct()
                .toList();
    }

    private Map<String, Object> executeListMetadata(
            Object id, JSONObject args, Map<String, String> userContext) {
        long startNs = System.nanoTime();
        String domain = trimToNull(args.getString("domain"));
        String entityFilter = trimToNull(args.getString("entity"));
        boolean includeEnumValues = !Boolean.FALSE.equals(args.getBoolean("includeEnumValues"));

        List<DslEntity> allEntities = metaDataService.getAllEntities();
        List<DslEntity> entities = allEntities == null ? List.of() : allEntities.stream()
                .filter(e -> e != null
                        && matchesDomain(e, domain)
                        && (entityFilter == null || (e.getEntityCode() != null
                        && entityFilter.equalsIgnoreCase(e.getEntityCode().trim()))))
                .toList();
        Set<String> entityCodes = (domain == null && entityFilter == null)
                ? null
                : entities.stream().map(DslEntity::getEntityCode).filter(Objects::nonNull).collect(Collectors.toSet());

        List<Map<String, Object>> entityViews = new ArrayList<>();
        for (DslEntity e : entities) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("entityCode", e.getEntityCode());
            ev.put("entityName", e.getEntityName());
            ev.put("domainCode", e.getDomainCode());
            ev.put("datasourceCode", e.getDatasourceCode());
            ev.put("defaultTimeColumn", e.getDefaultTimeColumn());
            ev.put("description", e.getDescription());
            entityViews.add(ev);
        }

        List<DslDimension> allDims = metaDataService.getAllDimensions();
        List<DslDimension> filteredDims = allDims == null ? List.of() : allDims.stream()
                .filter(d -> d != null && (entityCodes == null || entityCodes.contains(d.getEntityCode())))
                .toList();

        Map<String, List<Map<String, Object>>> enumValuesByDim = new LinkedHashMap<>();
        if (includeEnumValues && !filteredDims.isEmpty()) {
            List<String> dimCodes = filteredDims.stream()
                    .map(DslDimension::getDimensionCode)
                    .filter(c -> c != null && !c.isBlank())
                    .distinct()
                    .toList();
            if (!dimCodes.isEmpty()) {
                List<DslDimensionValue> dimVals = metaDataService.getDimensionValuesByCodes(dimCodes);
                if (dimVals != null) {
                    for (DslDimensionValue dv : dimVals) {
                        if (dv == null || dv.getDimensionCode() == null) {
                            continue;
                        }
                        Map<String, Object> vMap = new LinkedHashMap<>();
                        vMap.put("valueCode", dv.getValueCode());
                        vMap.put("valueName", dv.getValueName());
                        vMap.put("physicalValue", dv.getPhysicalValue());
                        enumValuesByDim.computeIfAbsent(dv.getDimensionCode(), k -> new ArrayList<>()).add(vMap);
                    }
                }
            }
        }

        List<Map<String, Object>> dimViews = new ArrayList<>();
        for (DslDimension d : filteredDims) {
            Map<String, Object> dv = new LinkedHashMap<>();
            dv.put("dimensionCode", d.getDimensionCode());
            dv.put("dimensionName", d.getDimensionName());
            dv.put("entityCode", d.getEntityCode());
            dv.put("dimensionType", d.getDimensionType());
            dv.put("description", d.getDescription());
            if (includeEnumValues) {
                dv.put("enumValues", enumValuesByDim.getOrDefault(d.getDimensionCode(), List.of()));
            }
            dimViews.add(dv);
        }

        List<DslFilter> allNamedFilters = metaDataService.getAllNamedFilters();
        List<Map<String, Object>> filterViews = new ArrayList<>();
        if (allNamedFilters != null) {
            for (DslFilter f : allNamedFilters) {
                if (f == null) {
                    continue;
                }
                if (entityCodes != null && !entityCodes.contains(f.getEntityCode())) {
                    continue;
                }
                Map<String, Object> fv = new LinkedHashMap<>();
                fv.put("filterCode", f.getFilterCode());
                fv.put("filterName", f.getFilterName());
                fv.put("entityCode", f.getEntityCode());
                fv.put("description", f.getDescription());
                filterViews.add(fv);
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("domain", domain);
        if (entityFilter != null) {
            payload.put("entity", entityFilter);
        }
        payload.put("entities", entityViews);
        payload.put("dimensions", dimViews);
        payload.put("namedFilters", filterViews);

        String traceId = recordToolTrace(new McpToolAuditEvent(
                "list_metadata", resolveEffectiveMode(), domain,
                entityFilter != null ? ("entity=" + entityFilter) : "list_metadata",
                null, null, null, null, entityViews.size(), false, true, "OK", null,
                elapsedMs(startNs), userContext), null);
        if (traceId != null) {
            payload.put("traceId", traceId);
        }
        return successResponse(id, toolResult(JSON.toJSONString(payload), payload, false));
    }

    private String recordToolTrace(McpToolAuditEvent event, String failureStage) {
        if (event == null) {
            return null;
        }
        String traceId = null;
        HostTraceRecorder recorder = this.traceRecorder;
        if (recorder != null) {
            try {
                String sessionId = "mcp-" + event.toolName();
                String userId = extractCallerId(event.userContext());
                traceId = recorder.start(
                        sessionId,
                        userId,
                        HostTraceRecord.CHANNEL_MCP,
                        event.toolName(),
                        event.domain(),
                        event.questionOrSummary());
                if (traceId != null) {
                    recorder.recordModel(traceId, "mcp-" + event.mode(), event.dryRun() ? "dry-run" : "mcp");
                    recorder.queryMeta(
                            traceId,
                            null,
                            event.dslJson(),
                            event.compiledSql(),
                            event.explainCost(),
                            event.explainPlanRows());
                    if (event.rowCount() != null) {
                        recorder.rowCount(traceId, event.rowCount());
                    }
                    recorder.step(traceId, "mcp-tool:" + event.toolName(),
                            "mode=" + event.mode() + ", dryRun=" + event.dryRun()
                                    + ", status=" + event.status() + ", durationMs=" + event.durationMs());
                    if (event.success()) {
                        recorder.finish(traceId, HostTraceRecord.STATUS_COMPLETED);
                    } else {
                        recorder.fail(traceId, HostTraceRecord.STATUS_FAILED, failureStage, event.errorMessage());
                    }
                }
            } catch (Exception e) {
                log.debug("[MCP] HostTraceRecorder persistence failed for tool={}: {}", event.toolName(), e.getMessage());
            }
        }
        McpCallTraceHook hook = this.traceHook;
        if (hook != null) {
            try {
                hook.onToolCall(event);
            } catch (Exception e) {
                log.debug("[MCP] Trace hook failed for tool={}: {}", event.toolName(), e.getMessage());
            }
        }
        return traceId;
    }

    private static String extractCallerId(Map<String, String> userContext) {
        if (userContext == null || userContext.isEmpty()) {
            return "mcp-client";
        }
        for (String key : List.of("userId", "sub", "username", "tenantId")) {
            String val = userContext.get(key);
            if (val != null && !val.isBlank()) {
                return val.trim();
            }
        }
        return "mcp-client";
    }

    private Integer resolveRequestedMaxRows(JSONObject args) {
        Integer req = args.getInteger("maxRows");
        if (req != null && req > 0) {
            return req;
        }
        int def = mcpProperties.getDefaultMaxRows();
        return def > 0 ? def : 100;
    }

    private static Map<String, Object> toStructuredExecutionResult(
            SemanticQueryPipeline.PipelineExecutionReport report) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("status", report.status());
        map.put("message", report.message());
        if (report.intent() != null) {
            map.put("intent", report.intent());
        }
        if (report.dsl() != null) {
            map.put("dsl", report.dsl());
        }
        if (report.compiledSql() != null) {
            map.put("compiledSql", report.compiledSql());
        }
        if (report.explainCost() != null) {
            map.put("explainCost", report.explainCost());
        }
        if (report.explainPlanRows() != null) {
            map.put("explainPlanRows", report.explainPlanRows());
        }
        if (report.datasourceCode() != null) {
            map.put("datasourceCode", report.datasourceCode());
        }
        map.put("rows", report.rows() != null ? report.rows() : List.of());
        map.put("rowCount", report.rowCount());
        map.put("truncated", report.truncated());
        if (report.metricDefinitions() != null && !report.metricDefinitions().isEmpty()) {
            map.put("metricDefinitions", report.metricDefinitions());
        }
        if (report.clarificationQuestions() != null && !report.clarificationQuestions().isEmpty()) {
            map.put("clarificationQuestions", report.clarificationQuestions());
        }
        if (report.failureStage() != null) {
            map.put("failureStage", report.failureStage());
        }
        if (report.failureReason() != null) {
            map.put("failureReason", report.failureReason());
        }
        return map;
    }

    private static Map<String, Object> toStructuredRootCauseReport(
            RootCauseAnalysisService.RootCauseReport report) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("metricCode", report.getMetricCode());
        map.put("metricName", report.getMetricName());
        map.put("unit", report.getUnit());
        map.put("polarity", report.getPolarity());
        map.put("analysisMode", report.getAnalysisMode());
        map.put("direction", report.getDirection());
        map.put("attributionMethod", report.getAttributionMethod());
        map.put("currentPeriodLabel", report.getCurrentPeriodLabel());
        map.put("previousPeriodLabel", report.getPreviousPeriodLabel());
        map.put("baselineValue", report.getBaselineValue());
        map.put("previousBaselineValue", report.getPreviousBaselineValue());
        map.put("overallDelta", report.getOverallDelta());
        map.put("drilldowns", report.getDrilldowns() != null ? report.getDrilldowns() : List.of());
        return map;
    }

    private static Map<String, Object> errorResultPayload(String stage, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("status", "ERROR");
        err.put("failureStage", stage);
        err.put("failureReason", message);
        err.put("message", message);
        return err;
    }

    private static boolean isErrorStatus(String status) {
        return "ERROR".equals(status) || "BLOCKED".equals(status);
    }

    private static String findForbiddenSqlKey(Object node) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object rawKey = entry.getKey();
                if (rawKey != null) {
                    String keyStr = rawKey.toString();
                    if (FORBIDDEN_SQL_ARG_KEYS.contains(keyStr.trim().toLowerCase(Locale.ROOT))) {
                        return keyStr;
                    }
                }
                String nested = findForbiddenSqlKey(entry.getValue());
                if (nested != null) {
                    return nested;
                }
            }
        } else if (node instanceof Iterable<?> list) {
            for (Object item : list) {
                String nested = findForbiddenSqlKey(item);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static String summarizeDsl(SemanticQueryDSL dsl) {
        List<String> metrics = dsl.resolveMetrics();
        if (!metrics.isEmpty()) {
            return "dsl:metrics=" + String.join(",", metrics);
        }
        if (dsl.getEntity() != null && !dsl.getEntity().isBlank()) {
            return "dsl:entity=" + dsl.getEntity().trim();
        }
        return "dsl";
    }

    private static boolean matchesMetricKeyword(DslMetric m, String lowerKw) {
        return containsIgnoreCase(m.getMetricCode(), lowerKw)
                || containsIgnoreCase(m.getMetricName(), lowerKw)
                || containsIgnoreCase(m.getEntityCode(), lowerKw)
                || containsIgnoreCase(m.getDescription(), lowerKw);
    }

    private static boolean containsIgnoreCase(String field, String lowerKw) {
        return field != null && field.toLowerCase(Locale.ROOT).contains(lowerKw);
    }

    private Set<String> resolveDomainEntityCodes(String domain) {
        if (domain == null) {
            return null;
        }
        List<DslEntity> entities = metaDataService.getAllEntities();
        if (entities == null) {
            return Set.of();
        }
        return entities.stream()
                .filter(e -> e != null && matchesDomain(e, domain))
                .map(DslEntity::getEntityCode)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    private static boolean matchesDomain(DslEntity entity, String domain) {
        if (domain == null) {
            return true;
        }
        return entity.getDomainCode() != null && domain.equalsIgnoreCase(entity.getDomainCode().trim());
    }

    private static Map<String, Object> toolDescriptor(
            String name,
            String description,
            Map<String, Object> properties,
            List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            schema.put("required", required);
        }
        Map<String, Object> annotations = new LinkedHashMap<>();
        annotations.put("readOnlyHint", true);
        annotations.put("destructiveHint", false);
        annotations.put("idempotentHint", true);
        annotations.put("openWorldHint", false);

        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        tool.put("description", description);
        tool.put("inputSchema", schema);
        tool.put("annotations", annotations);
        return tool;
    }

    private static Map<String, Object> prop(String type, String description) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", type);
        p.put("description", description);
        return p;
    }

    private static Map<String, Object> toolResult(
            String text, Map<String, Object> structuredContent, boolean isError) {
        Map<String, Object> contentItem = new LinkedHashMap<>();
        contentItem.put("type", "text");
        contentItem.put("text", text == null ? "" : text);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(contentItem));
        if (structuredContent != null) {
            result.put("structuredContent", structuredContent);
        }
        result.put("isError", isError);
        return result;
    }

    private static Map<String, Object> successResponse(Object id, Object result) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", JSONRPC_VERSION);
        resp.put("id", id);
        resp.put("result", result);
        return resp;
    }

    private static Map<String, Object> errorResponse(Object id, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", JSONRPC_VERSION);
        resp.put("id", id);
        resp.put("error", err);
        return resp;
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
