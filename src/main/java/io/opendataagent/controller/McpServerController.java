package io.opendataagent.controller;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.DefaultUserContextResolver;
import io.opendataagent.config.UserContextResolver;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.semantic.analysis.RootCauseAnalysisService;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Standard Model Context Protocol (MCP) JSON-RPC 2.0 server endpoint ({@code POST /mcp}).
 * <p>
 * Exposes four strictly read-only, pipeline-enforced semantic analytics tools:
 * <ul>
 *   <li>{@code query_business_data}: deterministic NL2DSL2SQL execution via {@link SemanticQueryPipeline}</li>
 *   <li>{@code analyze_root_cause}: deterministic multi-dimension attribution via {@link RootCauseAnalysisService}</li>
 *   <li>{@code list_metrics}: catalog inspection of semantic metrics</li>
 *   <li>{@code list_metadata}: catalog inspection of semantic entities, dimensions, and named filters</li>
 * </ul>
 * Enforces the LLM-to-SQL hard boundary: raw SQL parameters are unconditionally rejected.
 */
@Slf4j
@RestController
@RequestMapping("/mcp")
public class McpServerController {

    private static final String JSONRPC_VERSION = "2.0";
    private static final String MCP_PROTOCOL_VERSION = "2024-11-05";
    private static final String SERVER_NAME = "open-data-agent";
    private static final String SERVER_VERSION = "0.5.0";

    private static final int ERR_PARSE = -32700;
    private static final int ERR_INVALID_REQUEST = -32600;
    private static final int ERR_METHOD_NOT_FOUND = -32601;
    private static final int ERR_INVALID_PARAMS = -32602;
    private static final int ERR_INTERNAL = -32603;

    private static final Set<String> FORBIDDEN_SQL_ARG_KEYS = Set.of(
            "sql", "raw_sql", "rawsql", "sql_query", "sqlquery", "sql_text", "sqltext", "jdbc_params");

    private final SemanticQueryPipeline pipeline;
    private final RootCauseAnalysisService rootCauseAnalysisService;
    private final IDslMetaDataService metaDataService;
    private final DataAgentConfirmProperties confirmProperties;
    private final UserContextResolver userContextResolver;

    @Autowired
    public McpServerController(
            SemanticQueryPipeline pipeline,
            @Autowired(required = false) RootCauseAnalysisService rootCauseAnalysisService,
            IDslMetaDataService metaDataService,
            @Autowired(required = false) DataAgentConfirmProperties confirmProperties,
            @Autowired(required = false) UserContextResolver userContextResolver) {
        this.pipeline = pipeline;
        this.rootCauseAnalysisService = rootCauseAnalysisService;
        this.metaDataService = metaDataService;
        this.confirmProperties = confirmProperties;
        this.userContextResolver = userContextResolver != null
                ? userContextResolver
                : new DefaultUserContextResolver();
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> handleRpc(
            @RequestBody(required = false) String rawBody,
            HttpServletRequest httpRequest) {
        if (rawBody == null || rawBody.isBlank()) {
            return ResponseEntity.ok(errorResponse(null, ERR_INVALID_REQUEST, "Empty JSON-RPC request body"));
        }

        JSONObject req;
        try {
            req = JSON.parseObject(rawBody);
        } catch (Exception e) {
            return ResponseEntity.ok(errorResponse(null, ERR_PARSE, "Invalid JSON payload"));
        }
        if (req == null) {
            return ResponseEntity.ok(errorResponse(null, ERR_INVALID_REQUEST, "JSON-RPC payload must be an object"));
        }

        Object id = req.get("id");
        String version = req.getString("jsonrpc");
        String method = req.getString("method");
        if (!JSONRPC_VERSION.equals(version) || method == null || method.isBlank()) {
            return ResponseEntity.ok(errorResponse(id, ERR_INVALID_REQUEST, "Invalid JSON-RPC 2.0 envelope"));
        }

        JSONObject params = req.getJSONObject("params");
        if (params == null) {
            params = new JSONObject();
        }

        try {
            return switch (method.trim()) {
                case "initialize" -> ResponseEntity.ok(successResponse(id, buildInitializeResult()));
                case "notifications/initialized" -> ResponseEntity.ok(successResponse(id, Map.of()));
                case "ping" -> ResponseEntity.ok(successResponse(id, Map.of()));
                case "tools/list" -> ResponseEntity.ok(successResponse(id, Map.of("tools", buildToolDescriptors())));
                case "tools/call" -> ResponseEntity.ok(handleToolCall(id, params, httpRequest));
                default -> ResponseEntity.ok(errorResponse(id, ERR_METHOD_NOT_FOUND, "Method not found: " + method));
            };
        } catch (Exception e) {
            log.error("[MCP] Unexpected error handling method={}", method, e);
            return ResponseEntity.ok(errorResponse(id, ERR_INTERNAL, "Internal error: " + e.getMessage()));
        }
    }

    private Map<String, Object> buildInitializeResult() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", MCP_PROTOCOL_VERSION);
        result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        result.put("serverInfo", Map.of(
                "name", SERVER_NAME,
                "version", SERVER_VERSION));
        return result;
    }

    private List<Map<String, Object>> buildToolDescriptors() {
        List<Map<String, Object>> tools = new ArrayList<>();

        tools.add(toolDescriptor(
                "query_business_data",
                "Query business metrics, comparisons, trends, or details in natural language via Open Data Agent's "
                        + "deterministic NL2DSL2SQL read-only pipeline (RLS enforced; raw SQL is never accepted).",
                Map.of(
                        "question", prop("string", "Natural language business data question"),
                        "domain", prop("string", "Optional business domain code to scope semantic metadata")),
                List.of("question")));

        Map<String, Object> rcaProps = new LinkedHashMap<>();
        rcaProps.put("metric", prop("string", "Target metric code or name (e.g. yield_rate, total_output)"));
        rcaProps.put("direction", prop("string", "Optional anomaly direction: DROP or SPIKE"));
        rcaProps.put("timeRangePreset", prop("string", "Optional period window: YESTERDAY, LAST_7_DAYS, LAST_30_DAYS, THIS_MONTH, LAST_MONTH"));
        rcaProps.put("compareMode", prop("string", "Optional comparison mode: MOM (default) or YOY"));
        rcaProps.put("filterDimension", prop("string", "Optional dimension code to scope drill-down"));
        rcaProps.put("filterValue", prop("string", "Optional dimension value (paired with filterDimension)"));
        rcaProps.put("domain", prop("string", "Optional business domain code"));
        tools.add(toolDescriptor(
                "analyze_root_cause",
                "Run deterministic multi-dimension root-cause attribution (period-over-period or weighted snapshot) "
                        + "for a semantic metric using read-only execution and RLS enforcement.",
                rcaProps,
                List.of("metric")));

        tools.add(toolDescriptor(
                "list_metrics",
                "List registered semantic metrics (code, name, entity, unit, polarity, description).",
                Map.of("domain", prop("string", "Optional business domain code filter")),
                List.of()));

        tools.add(toolDescriptor(
                "list_metadata",
                "List registered semantic entities, dimensions, and named business filters.",
                Map.of("domain", prop("string", "Optional business domain code filter")),
                List.of()));

        return tools;
    }

    private Map<String, Object> handleToolCall(Object id, JSONObject params, HttpServletRequest httpRequest) {
        String toolName = params.getString("name");
        if (toolName == null || toolName.isBlank()) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Missing required parameter: name");
        }
        JSONObject args = params.getJSONObject("arguments");
        if (args == null) {
            args = new JSONObject();
        }
        for (String key : args.keySet()) {
            if (key != null && FORBIDDEN_SQL_ARG_KEYS.contains(key.trim().toLowerCase(Locale.ROOT))) {
                return errorResponse(id, ERR_INVALID_PARAMS,
                        "Raw SQL parameter '" + key + "' is forbidden; use natural language questions only.");
            }
        }

        Map<String, String> userContext = userContextResolver.resolve(httpRequest);
        String name = toolName.trim();

        return switch (name) {
            case "query_business_data" -> executeQueryBusinessData(id, args, userContext);
            case "analyze_root_cause" -> executeAnalyzeRootCause(id, args, userContext);
            case "list_metrics" -> executeListMetrics(id, args);
            case "list_metadata" -> executeListMetadata(id, args);
            default -> errorResponse(id, ERR_INVALID_PARAMS, "Unknown tool: " + name);
        };
    }

    private Map<String, Object> executeQueryBusinessData(
            Object id, JSONObject args, Map<String, String> userContext) {
        String question = trimToNull(args.getString("question"));
        if (question == null) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Missing required argument: question");
        }
        String domain = trimToNull(args.getString("domain"));

        AgentSessionContext session = new AgentSessionContext();
        session.setSessionId("mcp-" + UUID.randomUUID());
        session.setDomainCode(domain);
        session.setUserContext(userContext);
        session.setQuestion(question);

        try {
            String output = pipeline.runNonInteractive(question, session, confirmProperties);
            return successResponse(id, toolTextResult(output, false));
        } catch (Exception e) {
            log.warn("[MCP] query_business_data failed: {}", e.getMessage());
            return successResponse(id, toolTextResult("Query failed: " + e.getMessage(), true));
        }
    }

    private Map<String, Object> executeAnalyzeRootCause(
            Object id, JSONObject args, Map<String, String> userContext) {
        String metric = trimToNull(args.getString("metric"));
        if (metric == null) {
            return errorResponse(id, ERR_INVALID_PARAMS, "Missing required argument: metric");
        }
        if (rootCauseAnalysisService == null) {
            return successResponse(id, toolTextResult("Root-cause analysis service is unavailable", true));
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
                    trimToNull(args.getString("domain")),
                    userContext);
            return successResponse(id, toolTextResult(report.toMarkdownSummary(), false));
        } catch (Exception e) {
            log.warn("[MCP] analyze_root_cause failed: metric={}, error={}", metric, e.getMessage());
            return successResponse(id, toolTextResult("Root-cause analysis failed: " + e.getMessage(), true));
        }
    }

    private Map<String, Object> executeListMetrics(Object id, JSONObject args) {
        String domain = trimToNull(args.getString("domain"));
        Set<String> allowedEntities = resolveDomainEntityCodes(domain);

        List<DslMetric> metrics = metaDataService.getAllMetrics();
        List<Map<String, Object>> items = new ArrayList<>();
        if (metrics != null) {
            for (DslMetric m : metrics) {
                if (m == null) {
                    continue;
                }
                if (allowedEntities != null && !allowedEntities.contains(m.getEntityCode())) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("metricCode", m.getMetricCode());
                item.put("metricName", m.getMetricName());
                item.put("entityCode", m.getEntityCode());
                item.put("metricType", m.getMetricType());
                item.put("unit", m.getUnit());
                item.put("polarity", m.resolvedPolarity());
                item.put("description", m.getDescription());
                items.add(item);
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("domain", domain);
        payload.put("count", items.size());
        payload.put("metrics", items);
        return successResponse(id, toolTextResult(JSON.toJSONString(payload), false));
    }

    private Map<String, Object> executeListMetadata(Object id, JSONObject args) {
        String domain = trimToNull(args.getString("domain"));
        List<DslEntity> allEntities = metaDataService.getAllEntities();
        List<DslEntity> entities = allEntities == null ? List.of() : allEntities.stream()
                .filter(e -> e != null && matchesDomain(e, domain))
                .toList();
        Set<String> entityCodes = domain == null
                ? null
                : entities.stream().map(DslEntity::getEntityCode).collect(Collectors.toSet());

        List<Map<String, Object>> entityViews = new ArrayList<>();
        for (DslEntity e : entities) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("entityCode", e.getEntityCode());
            ev.put("entityName", e.getEntityName());
            ev.put("domainCode", e.getDomainCode());
            ev.put("datasourceCode", e.getDatasourceCode());
            ev.put("description", e.getDescription());
            entityViews.add(ev);
        }

        List<DslDimension> allDims = metaDataService.getAllDimensions();
        List<Map<String, Object>> dimViews = new ArrayList<>();
        if (allDims != null) {
            for (DslDimension d : allDims) {
                if (d == null) {
                    continue;
                }
                if (entityCodes != null && !entityCodes.contains(d.getEntityCode())) {
                    continue;
                }
                Map<String, Object> dv = new LinkedHashMap<>();
                dv.put("dimensionCode", d.getDimensionCode());
                dv.put("dimensionName", d.getDimensionName());
                dv.put("entityCode", d.getEntityCode());
                dv.put("dimensionType", d.getDimensionType());
                dv.put("description", d.getDescription());
                dimViews.add(dv);
            }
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
        payload.put("entities", entityViews);
        payload.put("dimensions", dimViews);
        payload.put("namedFilters", filterViews);
        return successResponse(id, toolTextResult(JSON.toJSONString(payload), false));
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
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        tool.put("description", description);
        tool.put("inputSchema", schema);
        return tool;
    }

    private static Map<String, Object> prop(String type, String description) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", type);
        p.put("description", description);
        return p;
    }

    private static Map<String, Object> toolTextResult(String text, boolean isError) {
        Map<String, Object> contentItem = new LinkedHashMap<>();
        contentItem.put("type", "text");
        contentItem.put("text", text == null ? "" : text);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(contentItem));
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

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
