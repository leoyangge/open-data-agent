package io.opendataagent.controller;

import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.DefaultUserContextResolver;
import io.opendataagent.config.UserContextResolver;
import io.opendataagent.semantic.analysis.RootCauseAnalysisService;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import io.opendataagent.service.McpServerService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Thin REST controller for the standard Model Context Protocol (MCP) JSON-RPC 2.0 endpoint ({@code POST /mcp}).
 * Delegates all JSON-RPC dispatch and semantic tool execution to {@link McpServerService}.
 */
@RestController
@RequestMapping("/mcp")
public class McpServerController {

    private final McpServerService mcpServerService;
    private final UserContextResolver userContextResolver;

    public McpServerController(
            SemanticQueryPipeline pipeline,
            RootCauseAnalysisService rootCauseAnalysisService,
            IDslMetaDataService metaDataService,
            DataAgentConfirmProperties confirmProperties,
            UserContextResolver userContextResolver) {
        this(new McpServerService(pipeline, rootCauseAnalysisService, metaDataService, confirmProperties),
                userContextResolver);
    }

    @Autowired
    public McpServerController(
            McpServerService mcpServerService,
            @Autowired(required = false) UserContextResolver userContextResolver) {
        this.mcpServerService = mcpServerService;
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
        return ResponseEntity.ok(
                mcpServerService.handleRpc(rawBody, userContextResolver.resolve(httpRequest)));
    }
}
