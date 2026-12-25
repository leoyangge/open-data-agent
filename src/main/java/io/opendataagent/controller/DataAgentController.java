package io.opendataagent.controller;

import io.opendataagent.agent.trace.HostTraceRecord;
import io.opendataagent.config.DefaultUserContextResolver;
import io.opendataagent.config.UserContextResolver;
import io.opendataagent.model.vo.ChatRequest;
import io.opendataagent.model.vo.ConfirmRequest;
import io.opendataagent.model.vo.ConfirmResponse;
import io.opendataagent.service.IDataAgentService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * Primary Open Data Agent REST &amp; SSE API.
 */
@RestController
@RequestMapping("/api/v1")
public class DataAgentController {

    private final IDataAgentService dataAgentService;
    private final UserContextResolver userContextResolver;

    public DataAgentController(IDataAgentService dataAgentService) {
        this(dataAgentService, new DefaultUserContextResolver());
    }

    @Autowired
    public DataAgentController(IDataAgentService dataAgentService,
                               UserContextResolver userContextResolver) {
        this.dataAgentService = dataAgentService;
        this.userContextResolver = userContextResolver != null
                ? userContextResolver
                : new DefaultUserContextResolver();
    }

    /**
     * Streaming conversation endpoint (GET query-param compatibility).
     */
    @GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(ChatRequest request, HttpServletRequest httpRequest) {
        ChatRequest req = request != null ? request : new ChatRequest();
        return dataAgentService.chat(
                req.getSessionId(),
                req.getUserId(),
                req.getQuestion(),
                req.getDomain(),
                userContextResolver.resolve(httpRequest));
    }

    /**
     * Streaming conversation endpoint (POST JSON body, recommended for production &amp; long prompts).
     */
    @PostMapping(
            value = "/chat",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatPost(@RequestBody ChatRequest request, HttpServletRequest httpRequest) {
        ChatRequest req = request != null ? request : new ChatRequest();
        return dataAgentService.chat(
                req.getSessionId(),
                req.getUserId(),
                req.getQuestion(),
                req.getDomain(),
                userContextResolver.resolve(httpRequest));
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
     * List recent execution traces (descending by start time), supporting optional channel/status/domain filters.
     */
    @GetMapping(value = "/traces", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<HostTraceRecord> traces(
            @RequestParam(name = "channel", required = false) String channel,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "domain", required = false) String domain,
            @RequestParam(name = "limit", required = false) Integer limit) {
        if (channel == null && status == null && domain == null && limit == null) {
            return dataAgentService.listTraces();
        }
        int effectiveLimit = (limit != null && limit > 0) ? Math.min(limit, 500) : 100;
        return dataAgentService.listTraces(channel, status, domain, effectiveLimit);
    }

    /**
     * Get detailed trace by traceId or sessionId (latest turn for sessionId).
     */
    @GetMapping(value = "/traces/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public HostTraceRecord trace(@PathVariable String sessionId) {
        return dataAgentService.getTrace(sessionId);
    }
}
