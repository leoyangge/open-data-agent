package io.opendataagent.service.impl;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.agent.A2aHostAgentFactory;
import io.opendataagent.agent.A2aHostChatContext;
import io.opendataagent.agent.A2aHostModelRouter;
import io.opendataagent.agent.A2aHostPrompt;
import io.opendataagent.agent.A2aSqlConfirmRegistry;
import io.opendataagent.agent.A2aSqlConfirmTexts;
import io.opendataagent.agent.DynamicRoutingChatModel;
import io.opendataagent.agent.trace.AgentEventToolTracer;
import io.opendataagent.agent.trace.HostTraceRecord;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.A2aClientProperties;
import io.opendataagent.memory.MemoryProfileService;
import io.opendataagent.memory.QueryPreprocessor;
import io.opendataagent.model.vo.ConfirmRequest;
import io.opendataagent.model.vo.ConfirmResponse;
import io.opendataagent.service.IDataAgentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Primary Data Agent orchestration service using A2A Host ReAct loop,
 * SQL HITL confirmation bridge, tiered Redis+PG memory, and trace recording.
 */
@Slf4j
@Service
public class DataAgentServiceImpl implements IDataAgentService {

    private final A2aHostAgentFactory hostAgentFactory;
    private final A2aHostModelRouter modelRouter;
    private final A2aSqlConfirmRegistry confirmRegistry;
    private final HostTraceRecorder traceRecorder;
    private final DynamicRoutingChatModel dynamicModel;
    private final A2aClientProperties a2aClientProperties;
    private final MemoryProfileService memoryProfileService;
    private final QueryPreprocessor queryPreprocessor;

    public DataAgentServiceImpl(
            A2aHostAgentFactory hostAgentFactory,
            A2aHostModelRouter modelRouter,
            A2aSqlConfirmRegistry confirmRegistry,
            HostTraceRecorder traceRecorder,
            DynamicRoutingChatModel dynamicModel) {
        this(hostAgentFactory, modelRouter, confirmRegistry, traceRecorder,
                dynamicModel, null, null, null);
    }

    @Autowired
    public DataAgentServiceImpl(
            A2aHostAgentFactory hostAgentFactory,
            A2aHostModelRouter modelRouter,
            A2aSqlConfirmRegistry confirmRegistry,
            HostTraceRecorder traceRecorder,
            DynamicRoutingChatModel dynamicModel,
            A2aClientProperties a2aClientProperties,
            MemoryProfileService memoryProfileService,
            QueryPreprocessor queryPreprocessor) {
        this.hostAgentFactory = hostAgentFactory;
        this.modelRouter = modelRouter;
        this.confirmRegistry = confirmRegistry;
        this.traceRecorder = traceRecorder;
        this.dynamicModel = dynamicModel;
        this.a2aClientProperties = a2aClientProperties;
        this.memoryProfileService = memoryProfileService;
        this.queryPreprocessor = queryPreprocessor;
    }

    @Override
    public Flux<String> chat(String sessionId, String question) {
        return chat(sessionId, null, question, null, Map.of());
    }

    @Override
    public Flux<String> chat(String sessionId, String userId, String question) {
        return chat(sessionId, userId, question, null, Map.of());
    }

    @Override
    public Flux<String> chat(String sessionId,
                             String userId,
                             String question,
                             String domainCode,
                             Map<String, String> userContext) {
        if (question == null || question.isBlank()) {
            return Flux.just("错误: 问题不能为空");
        }

        String trimmed = question.trim();
        String sid = (sessionId == null || sessionId.isBlank())
                ? UUID.randomUUID().toString()
                : sessionId.trim();
        String uid = (userId != null && !userId.isBlank())
                ? userId.trim()
                : "user_" + (sid.length() > 8 ? sid.substring(0, 8) : sid);

        A2aHostChatContext hostCtx = new A2aHostChatContext(sid, uid, domainCode, userContext);
        traceRecorder.start(sid, trimmed);

        A2aHostModelRouter.ModelRoute route = modelRouter.route(trimmed);
        OpenAIChatModel model = route.model();
        traceRecorder.recordModel(sid, route.tier(), model.getModelName());
        dynamicModel.bindSessionModel(sid, model);

        String sysPrompt = buildHostSystemPrompt(uid, domainCode, trimmed);
        ReActAgent hostAgent = hostAgentFactory.create(model, sysPrompt);

        RuntimeContext ctx = RuntimeContext.builder()
                .userId(uid)
                .sessionId(sid)
                .put(A2aHostChatContext.class, hostCtx)
                .build();

        AgentEventToolTracer hostTracer =
                new AgentEventToolTracer(traceRecorder, sid, "host");

        log.info("━━━━━━━ Open Data Agent 启动 ━━━━━━━ sessionId={}, userId={}, tier={}, model={}, question={}",
                sid, uid, route.tier(), model.getModelName(), trimmed);

        HostTraceRecorder.TimedStep loopTimer =
                traceRecorder.timedStep(sid, "host-loop", null);

        Flux<String> agentFlux = hostAgent
                .streamEvents(new UserMessage(trimmed), ctx)
                .mapNotNull(event -> {
                    hostTracer.onEvent(event);
                    return mapEventToSseChunk(event, hostCtx);
                })
                .doOnNext(chunk -> {
                    if (log.isDebugEnabled()) {
                        log.debug("[SSE] chunk={}", abbreviate(chunk));
                    }
                })
                .doFinally(signal -> {
                    hostTracer.endAll();
                    hostCtx.complete();
                    loopTimer.detail("signal=" + signal);
                    loopTimer.close();
                    log.info("━━━━━━━ Open Data Agent 完成 signal={} ━━━━━━━", signal);
                });

        Flux<String> bridgeFlux = hostCtx.getSseSink().asFlux();
        Flux<String> head = Flux.just(
                "sessionId: " + sid + "\n",
                "tier: " + route.tier() + "\n",
                "model: " + model.getModelName() + "\n");

        return Flux.merge(head, agentFlux, bridgeFlux)
                .doOnError(e -> {
                    log.error("Open Data Agent 异常", e);
                    traceRecorder.fail(sid,
                            HostTraceRecord.STATUS_FAILED, e.getMessage());
                })
                .doFinally(signal -> {
                    dynamicModel.unbindSessionModel(sid);
                    int invalidated = confirmRegistry.invalidateSession(
                            sid, "sse-" + signal);
                    if (invalidated > 0) {
                        traceRecorder.step(sid, "hitl-invalidate",
                                "invalidated=" + invalidated + ", signal=" + signal);
                    }
                    if ((signal == SignalType.ON_COMPLETE || signal == SignalType.CANCEL)
                            && queryPreprocessor != null) {
                        queryPreprocessor.rememberTurn(
                                sid,
                                uid,
                                domainCode,
                                trimmed,
                                hostCtx.getLastEffectiveQueryOrDefault(trimmed),
                                hostCtx.getLastDsl(),
                                hostCtx.getHostAnswer(),
                                hostCtx.resolveTurnType());
                    }
                    if (signal == SignalType.ON_COMPLETE) {
                        traceRecorder.finish(sid, HostTraceRecord.STATUS_COMPLETED);
                    } else if (signal != SignalType.ON_ERROR) {
                        traceRecorder.fail(sid,
                                HostTraceRecord.STATUS_CANCELLED,
                                "signal=" + signal);
                    }
                })
                .onErrorResume(e -> Flux.just("错误: " + e.getMessage()))
                .contextWrite(reactor.util.context.Context.of(
                        DynamicRoutingChatModel.ROUTED_MODEL_KEY, model,
                        DynamicRoutingChatModel.SESSION_ID_KEY, sid));
    }

    @Override
    public ConfirmResponse confirm(ConfirmRequest request) {
        if (request == null) {
            return ConfirmResponse.fail("请求不能为空");
        }
        String confirmId = request.getConfirmId();
        String sid = request.getSessionId();
        boolean hasConfirmId = confirmId != null && !confirmId.isBlank();
        if (!hasConfirmId && (sid == null || sid.isBlank())) {
            return ConfirmResponse.fail("sessionId 与 confirmId 至少传一个");
        }
        boolean approved = A2aSqlConfirmTexts.isApproved(request.getRawInput());
        log.info("[HITL] confirm sessionId={}, confirmId={}, rawInput={}, approved={}",
                sid, confirmId, request.getRawInput(), approved);
        boolean ok = hasConfirmId
                ? confirmRegistry.completeByConfirmId(confirmId.trim(), approved)
                : confirmRegistry.completeBySession(sid.trim(), approved);
        if (!ok) {
            return ConfirmResponse.fail("无待确认 SQL 或已过期");
        }
        return ConfirmResponse.ok(approved ? "已批准执行" : "已取消执行");
    }

    @Override
    public List<HostTraceRecord> listTraces() {
        return traceRecorder.listRecent();
    }

    @Override
    public HostTraceRecord getTrace(String sessionId) {
        return traceRecorder.get(sessionId);
    }

    private String buildHostSystemPrompt(String userId, String domainCode, String currentQuestion) {
        String basePrompt = A2aHostPrompt.SYSTEM;
        if (a2aClientProperties != null
                && a2aClientProperties.getExternalAgent() != null
                && a2aClientProperties.getExternalAgent().isEnabled()) {
            A2aClientProperties.ExternalAgentEndpoint ext = a2aClientProperties.getExternalAgent();
            basePrompt = A2aHostPrompt.buildSystemPrompt(
                    true, ext.getName(), ext.getDescription());
        }
        if (memoryProfileService == null) {
            return basePrompt;
        }
        String longTermContext = memoryProfileService.buildHostLongTermMemoryContext(
                userId, domainCode, currentQuestion);
        if (longTermContext == null || longTermContext.isBlank()) {
            return basePrompt;
        }
        return basePrompt + "\n\n" + longTermContext;
    }

    private String mapEventToSseChunk(AgentEvent event, A2aHostChatContext hostCtx) {
        if (event instanceof TextBlockDeltaEvent delta) {
            String text = delta.getDelta();
            if (text == null || text.isEmpty()) {
                return null;
            }
            hostCtx.appendHostAnswer(text);
            return text;
        }
        if (event instanceof ToolCallStartEvent toolCall) {
            String name = toolCall.getToolCallName();
            log.info("[A2A] Tool start: {}", name);
            return "\n\n========== [A2A工具开始] " + name + " ==========\n";
        }
        if (event instanceof ToolResultTextDeltaEvent toolResult) {
            String text = toolResult.getDelta();
            return (text == null || text.isEmpty()) ? null : text;
        }
        if (event instanceof ToolResultEndEvent toolEnd) {
            String name = toolEnd.getToolCallName();
            Object state = toolEnd.getState();
            log.info("[A2A] Tool end: {} state={}", name, state);
            return "\n========== [A2A工具结束] " + name
                    + " (" + state + ") ==========\n\n";
        }
        return null;
    }

    private String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > 80 ? text.substring(0, 80) + "..." : text;
    }
}
