package io.opendataagent.controller;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.DataAgentMcpProperties;
import io.opendataagent.config.DefaultUserContextResolver;
import io.opendataagent.config.UserContextResolver;
import io.opendataagent.semantic.analysis.RootCauseAnalysisService;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import io.opendataagent.service.McpServerService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thin REST controller for the Model Context Protocol (MCP) Server:
 * <ul>
 *   <li>Streamable HTTP ({@code 2025-03-26}): {@code POST /mcp}, {@code GET /mcp} (405), {@code DELETE /mcp} (204)</li>
 *   <li>Legacy HTTP+SSE compatibility ({@code 2024-11-05}): {@code GET /mcp/sse} + {@code POST /mcp/messages?sessionId=...}</li>
 * </ul>
 * Delegates all JSON-RPC dispatch and semantic tool execution to {@link McpServerService}.
 */
@Slf4j
@RestController
@RequestMapping("/mcp")
public class McpServerController {

    private static final String HEADER_MCP_PROTOCOL_VERSION = "MCP-Protocol-Version";
    private static final int MAX_SSE_SESSIONS = 256;

    private final McpServerService mcpServerService;
    private final UserContextResolver userContextResolver;
    private final DataAgentMcpProperties mcpProperties;
    private final ConcurrentHashMap<String, SseEmitter> sseSessions = new ConcurrentHashMap<>();

    public McpServerController(
            SemanticQueryPipeline pipeline,
            RootCauseAnalysisService rootCauseAnalysisService,
            IDslMetaDataService metaDataService,
            DataAgentConfirmProperties confirmProperties,
            UserContextResolver userContextResolver) {
        this(new McpServerService(pipeline, rootCauseAnalysisService, metaDataService, confirmProperties),
                userContextResolver,
                new DataAgentMcpProperties());
    }

    public McpServerController(
            McpServerService mcpServerService,
            UserContextResolver userContextResolver) {
        this(mcpServerService, userContextResolver, new DataAgentMcpProperties());
    }

    @Autowired
    public McpServerController(
            McpServerService mcpServerService,
            @Autowired(required = false) UserContextResolver userContextResolver,
            @Autowired(required = false) DataAgentMcpProperties mcpProperties) {
        this.mcpServerService = mcpServerService;
        this.userContextResolver = userContextResolver != null
                ? userContextResolver
                : new DefaultUserContextResolver();
        this.mcpProperties = mcpProperties != null ? mcpProperties : new DataAgentMcpProperties();
    }

    /**
     * Streamable HTTP JSON-RPC 2.0 endpoint ({@code POST /mcp}).
     * Intentionally omits {@code produces} restriction so clients sending
     * {@code Accept: application/json, text/event-stream} never receive HTTP 406.
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> handleRpc(
            @RequestBody(required = false) String rawBody,
            HttpServletRequest httpRequest) {
        String headerProto = httpRequest != null ? httpRequest.getHeader(HEADER_MCP_PROTOCOL_VERSION) : null;
        McpServerService.RpcResponse rpcResp = mcpServerService.handleRpcDetailed(
                rawBody, userContextResolver.resolve(httpRequest), headerProto);

        if (rpcResp.httpStatus() == HttpStatus.ACCEPTED.value()) {
            return ResponseEntity.accepted()
                    .header(HEADER_MCP_PROTOCOL_VERSION, rpcResp.protocolVersion())
                    .build();
        }
        return ResponseEntity.status(rpcResp.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .header(HEADER_MCP_PROTOCOL_VERSION, rpcResp.protocolVersion())
                .body(rpcResp.body());
    }

    /**
     * Stateless Streamable HTTP root rejects standalone GET SSE streams with 405 Method Not Allowed.
     */
    @GetMapping
    public ResponseEntity<Void> methodNotAllowedOnRoot() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .header(HttpHeaders.ALLOW, "POST")
                .build();
    }

    /**
     * Stateless Streamable HTTP session termination acknowledgement.
     */
    @DeleteMapping
    public ResponseEntity<Void> deleteSession() {
        return ResponseEntity.noContent().build();
    }

    /**
     * Legacy HTTP+SSE transport stream ({@code GET /mcp/sse}) for older MCP clients.
     * Emits an immediate {@code endpoint} event pointing to {@code /mcp/messages?sessionId=<id>}.
     */
    @GetMapping(value = "/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> openLegacySse() {
        if (!mcpProperties.isEnabled() || !mcpProperties.isSseEnabled()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        if (sseSessions.size() >= MAX_SSE_SESSIONS) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }

        long timeout = mcpProperties.getSseTimeoutMs() > 0 ? mcpProperties.getSseTimeoutMs() : 1_800_000L;
        String sessionId = UUID.randomUUID().toString();
        SseEmitter emitter = new SseEmitter(timeout);
        sseSessions.put(sessionId, emitter);

        emitter.onCompletion(() -> sseSessions.remove(sessionId, emitter));
        emitter.onTimeout(() -> {
            sseSessions.remove(sessionId, emitter);
            emitter.complete();
        });
        emitter.onError(ex -> sseSessions.remove(sessionId, emitter));

        try {
            emitter.send(SseEmitter.event()
                    .name("endpoint")
                    .data("/mcp/messages?sessionId=" + sessionId));
        } catch (IOException e) {
            sseSessions.remove(sessionId, emitter);
            emitter.completeWithError(e);
            log.debug("[MCP-SSE] Failed to send initial endpoint event for session={}: {}", sessionId, e.getMessage());
        }

        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(emitter);
    }

    /**
     * Legacy HTTP+SSE message ingress ({@code POST /mcp/messages?sessionId=<id>}).
     * Pushes JSON-RPC responses onto the session's {@link SseEmitter} as {@code event: message}
     * and returns {@code 202 Accepted}.
     */
    @PostMapping(value = "/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> handleLegacySseMessage(
            @RequestParam("sessionId") String sessionId,
            @RequestBody(required = false) String rawBody,
            HttpServletRequest httpRequest) {
        if (!mcpProperties.isEnabled() || !mcpProperties.isSseEnabled()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        String key = sessionId == null ? "" : sessionId.trim();
        SseEmitter emitter = key.isEmpty() ? null : sseSessions.get(key);
        if (emitter == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }

        String headerProto = httpRequest != null ? httpRequest.getHeader(HEADER_MCP_PROTOCOL_VERSION) : null;
        McpServerService.RpcResponse rpcResp = mcpServerService.handleRpcDetailed(
                rawBody, userContextResolver.resolve(httpRequest), headerProto);

        if (rpcResp.httpStatus() != HttpStatus.ACCEPTED.value() && rpcResp.body() != null) {
            try {
                emitter.send(SseEmitter.event()
                        .name("message")
                        .data(JSON.toJSONString(rpcResp.body())));
            } catch (IOException | IllegalStateException e) {
                sseSessions.remove(key, emitter);
                log.debug("[MCP-SSE] Session {} closed while sending response: {}", key, e.getMessage());
                return ResponseEntity.status(HttpStatus.GONE).build();
            }
        }
        return ResponseEntity.accepted()
                .header(HEADER_MCP_PROTOCOL_VERSION, rpcResp.protocolVersion())
                .build();
    }
}
