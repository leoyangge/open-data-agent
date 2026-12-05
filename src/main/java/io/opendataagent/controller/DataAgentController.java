package io.opendataagent.controller;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.agent.trace.HostTraceRecord;
import io.opendataagent.model.vo.ChatRequest;
import io.opendataagent.model.vo.ConfirmRequest;
import io.opendataagent.model.vo.ConfirmResponse;
import io.opendataagent.service.IDataAgentService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Primary Open Data Agent REST &amp; SSE API.
 */
@RestController
@RequestMapping("/api/v1")
public class DataAgentController {

    private final IDataAgentService dataAgentService;

    public DataAgentController(IDataAgentService dataAgentService) {
        this.dataAgentService = dataAgentService;
    }

    /**
     * Streaming conversation endpoint with HITL SQL confirmation, domain scoping, and RLS user context support.
     */
    @GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(ChatRequest request, HttpServletRequest httpRequest) {
        return dataAgentService.chat(
                request.getSessionId(),
                request.getUserId(),
                request.getQuestion(),
                request.getDomain(),
                extractUserContext(httpRequest));
    }

    private Map<String, String> extractUserContext(HttpServletRequest req) {
        Map<String, String> ctx = new LinkedHashMap<>();
        if (req == null) {
            return ctx;
        }
        String jsonHeader = req.getHeader("X-User-Context");
        if (jsonHeader != null && !jsonHeader.isBlank()) {
            try {
                JSONObject obj = JSON.parseObject(jsonHeader.trim());
                if (obj != null) {
                    obj.forEach((k, v) -> {
                        if (k != null && v != null && !String.valueOf(v).isBlank()) {
                            ctx.put(k.trim(), String.valueOf(v).trim());
                        }
                    });
                }
            } catch (Exception ignored) {
                // Ignore malformed optional header; RLS fail-closed check will handle missing keys
            }
        }
        putHeaderIfPresent(req, "X-User-Tenant", "tenantId", ctx);
        putHeaderIfPresent(req, "X-User-Plant-Area", "plantArea", ctx);
        putHeaderIfPresent(req, "X-User-Department", "department", ctx);
        return ctx;
    }

    private void putHeaderIfPresent(HttpServletRequest req,
                                    String headerName,
                                    String key,
                                    Map<String, String> target) {
        String val = req.getHeader(headerName);
        if (val != null && !val.isBlank()) {
            target.putIfAbsent(key, val.trim());
        }
    }

    /**
     * Approve or reject a pending HITL SQL execution request.
     */
    @PostMapping(
            value = "/chat/confirm",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ConfirmResponse confirm(@RequestBody ConfirmRequest request) {
        return dataAgentService.confirm(request);
    }

    /**
     * List recent execution traces (descending by start time).
     */
    @GetMapping(value = "/traces", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<HostTraceRecord> traces() {
        return dataAgentService.listTraces();
    }

    /**
     * Get detailed trace for a specific session.
     */
    @GetMapping(value = "/traces/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public HostTraceRecord trace(@PathVariable String sessionId) {
        return dataAgentService.getTrace(sessionId);
    }
}
