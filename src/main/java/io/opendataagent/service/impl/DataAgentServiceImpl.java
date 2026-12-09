package io.opendataagent.service.impl;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.agent.A2aHostAgentFactory;
import io.opendataagent.agent.A2aHostChatContext;
import io.opendataagent.agent.A2aHostModelRouter;
import io.opendataagent.agent.A2aHostPrompt;
import io.opendataagent.agent.A2aSqlConfirmRegistry;
import io.opendataagent.agent.A2aSqlConfirmTexts;
import io.opendataagent.agent.A2aSqlHitlRunner;
import io.opendataagent.agent.trace.AgentEventToolTracer;
import io.opendataagent.agent.trace.HostTraceRecord;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.A2aClientProperties;
import io.opendataagent.memory.MemoryProfileService;
import io.opendataagent.memory.QueryContextRewriter;
import io.opendataagent.memory.QueryPreprocessor;
import io.opendataagent.memory.impl.SpringRedisAgentStateStore;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.vo.ConfirmRequest;
import io.opendataagent.model.vo.ConfirmResponse;
import io.opendataagent.semantic.intent.RuleIntentClassifier;
import io.opendataagent.service.IDataAgentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Primary Data Agent orchestration service with a zero-overhead Direct SQL Fast-Path for clear
 * single-intent business queries (skipping redundant Host ReAct LLM round-trips while preserving
 * HITL, RLS, structured SSE cards, traces, and Redis+PG multi-turn memory) and full A2A Host
 * ReAct orchestration for compound, root-cause, chitchat, follow-up, and external-agent queries.
 */
@Slf4j
@Service
public class DataAgentServiceImpl implements IDataAgentService {

    private static final Pattern ROOT_CAUSE_PATTERN = Pattern.compile(
            "(为什么|为何|原因|根因|归因|怎么回事|排查|诊断|啥原因|why\\b|root\\s*cause)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPOUND_CLAUSE_PATTERN = Pattern.compile(
            "(顺便|顺带|并且|同时再|分别查|再查|还要查)");
    private static final Pattern META_CONVERSATION_PATTERN = Pattern.compile(
            "(刚才|上面|上一轮|之前|解释一下|是什么意思|怎么算|口径是什么|公式是什么|计算公式)");

    private static final ExecutorService ASYNC_STATE_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final A2aHostAgentFactory hostAgentFactory;
    private final A2aHostModelRouter modelRouter;
    private final A2aSqlConfirmRegistry confirmRegistry;
    private final HostTraceRecorder traceRecorder;
    private final A2aClientProperties a2aClientProperties;
    private final MemoryProfileService memoryProfileService;
    private final QueryPreprocessor queryPreprocessor;
    private final A2aSqlHitlRunner sqlHitlRunner;
    private final RuleIntentClassifier ruleIntentClassifier;
    private final QueryContextRewriter queryContextRewriter;
    private final SpringRedisAgentStateStore stateStore;

    @Value("${a2a.host.fast-path.enabled:true}")
    private boolean fastPathEnabled = true;

    @Value("${a2a.host.fast-path.llm-summary:false}")
    private boolean fastPathLlmSummary = false;

    public DataAgentServiceImpl(
            A2aHostAgentFactory hostAgentFactory,
            A2aHostModelRouter modelRouter,
            A2aSqlConfirmRegistry confirmRegistry,
            HostTraceRecorder traceRecorder) {
        this(hostAgentFactory, modelRouter, confirmRegistry, traceRecorder,
                null, null, null, null, null, null, null);
    }

    @Autowired
    public DataAgentServiceImpl(
            A2aHostAgentFactory hostAgentFactory,
            A2aHostModelRouter modelRouter,
            A2aSqlConfirmRegistry confirmRegistry,
            HostTraceRecorder traceRecorder,
            A2aClientProperties a2aClientProperties,
            MemoryProfileService memoryProfileService,
            QueryPreprocessor queryPreprocessor,
            @Autowired(required = false) A2aSqlHitlRunner sqlHitlRunner,
            @Autowired(required = false) RuleIntentClassifier ruleIntentClassifier,
            @Autowired(required = false) QueryContextRewriter queryContextRewriter,
            @Autowired(required = false) SpringRedisAgentStateStore stateStore) {
        this.hostAgentFactory = hostAgentFactory;
        this.modelRouter = modelRouter;
        this.confirmRegistry = confirmRegistry;
        this.traceRecorder = traceRecorder;
        this.a2aClientProperties = a2aClientProperties;
        this.memoryProfileService = memoryProfileService;
        this.queryPreprocessor = queryPreprocessor;
        this.sqlHitlRunner = sqlHitlRunner;
        this.ruleIntentClassifier = ruleIntentClassifier;
        this.queryContextRewriter = queryContextRewriter;
        this.stateStore = stateStore;
    }

    public void setFastPathEnabled(boolean fastPathEnabled) {
        this.fastPathEnabled = fastPathEnabled;
    }

    public void setFastPathLlmSummary(boolean fastPathLlmSummary) {
        this.fastPathLlmSummary = fastPathLlmSummary;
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
        String modelName = model != null ? model.getModelName() : "default";
        traceRecorder.recordModel(sid, route.tier(), modelName);

        Flux<String> head = Flux.just(
                "sessionId: " + sid + "\n",
                "tier: " + route.tier() + "\n",
                "model: " + modelName + "\n");

        boolean directFastPath = isEligibleForDirectSqlFastPath(trimmed);
        AtomicBoolean fellBackToHost = new AtomicBoolean(false);
        Flux<String> workFlux = directFastPath
                ? buildDirectSqlFastPathFlux(sid, uid, trimmed, domainCode, route, model, hostCtx, fellBackToHost)
                : buildHostAgentFlux(sid, uid, trimmed, domainCode, route, model, hostCtx);

        Flux<String> bridgeFlux = hostCtx.getSseSink().asFlux();

        AtomicBoolean finalized = new AtomicBoolean(false);
        java.util.function.Consumer<SignalType> finalizeOnce = signal -> {
            if (!finalized.compareAndSet(false, true)) {
                return;
            }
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
                        hostCtx.resolveTurnType(),
                        hostCtx.isSnapshotPersisted());
            }
            if (directFastPath
                    && !fellBackToHost.get()
                    && signal == SignalType.ON_COMPLETE
                    && stateStore != null
                    && !hostCtx.getHostAnswer().isBlank()) {
                syncFastPathTurnToAgentStateAsync(sid, uid, trimmed, hostCtx.getHostAnswer());
            }
            if (signal == SignalType.ON_COMPLETE) {
                traceRecorder.finish(sid, HostTraceRecord.STATUS_COMPLETED);
            } else if (signal != SignalType.ON_ERROR) {
                traceRecorder.fail(sid,
                        HostTraceRecord.STATUS_CANCELLED,
                        "signal=" + signal);
            }
        };

        return Flux.concat(head, Flux.merge(workFlux, bridgeFlux))
                .doOnComplete(() -> finalizeOnce.accept(SignalType.ON_COMPLETE))
                .doOnError(e -> {
                    log.error("Open Data Agent 异常", e);
                    traceRecorder.fail(sid,
                            HostTraceRecord.STATUS_FAILED, e.getMessage());
                    finalizeOnce.accept(SignalType.ON_ERROR);
                })
                .doFinally(finalizeOnce)
                .onErrorResume(e -> Flux.just("错误: " + e.getMessage()));
    }

    /**
     * Conservative predicate deciding whether a question can safely bypass Host LLM dispatch
     * and execute directly through {@link A2aSqlHitlRunner}.
     */
    public boolean isEligibleForDirectSqlFastPath(String question) {
        if (!fastPathEnabled || sqlHitlRunner == null || ruleIntentClassifier == null) {
            return false;
        }
        if (question == null || question.isBlank()) {
            return false;
        }
        if (isExternalAgentEnabled()) {
            return false;
        }
        String text = question.trim();
        if (countQuestionMarks(text) >= 2) {
            return false;
        }
        if (ROOT_CAUSE_PATTERN.matcher(text).find()) {
            return false;
        }
        if (COMPOUND_CLAUSE_PATTERN.matcher(text).find()) {
            return false;
        }
        if (META_CONVERSATION_PATTERN.matcher(text).find()) {
            return false;
        }
        if (queryContextRewriter != null && queryContextRewriter.shouldRewrite(text)) {
            return false;
        }
        Optional<IntentResult> ruled = ruleIntentClassifier.tryMatch(text);
        if (ruled.isEmpty()) {
            return false;
        }
        IntentResult.IntentType intentType = IntentResult.parseIntentType(ruled.get().getIntent());
        return intentType != IntentResult.IntentType.NON_BUSINESS;
    }

    private Flux<String> buildDirectSqlFastPathFlux(
            String sid,
            String uid,
            String trimmed,
            String domainCode,
            A2aHostModelRouter.ModelRoute route,
            OpenAIChatModel model,
            A2aHostChatContext hostCtx,
            AtomicBoolean fellBackToHost) {
        log.info("━━━━━━━ Open Data Agent Fast-Path 启动 ━━━━━━━ sessionId={}, userId={}, tier={}, question={}",
                sid, uid, route.tier(), trimmed);
        traceRecorder.step(sid, "fast-path", "direct-sql");
        long timeoutMs = (a2aClientProperties != null && a2aClientProperties.getSqlAgent() != null)
                ? a2aClientProperties.getSqlAgent().getTimeoutMs()
                : 60_000L;

        HostTraceRecorder.TimedStep loopTimer = traceRecorder.timedStep(sid, "host-loop", "fast-path");

        return Mono.fromCallable(() -> {
                    try (var stepTimer = traceRecorder.timedStep(sid, "call_sql_agent", trimmed)) {
                        return sqlHitlRunner.runDetailed(trimmed, hostCtx, timeoutMs);
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(res -> {
                    if (res.status() == A2aSqlHitlRunner.RunStatus.NON_BUSINESS) {
                        fellBackToHost.set(true);
                        return buildHostAgentFlux(sid, uid, trimmed, domainCode, route, model, hostCtx);
                    }
                    if (res.status() == A2aSqlHitlRunner.RunStatus.SUCCESS
                            && fastPathLlmSummary
                            && model != null
                            && res.payload() != null
                            && res.payload().getRowCount() > 1) {
                        return streamFastSummary(model, trimmed, res.llmText(), hostCtx);
                    }
                    String answer = res.userSummary();
                    if (answer == null || answer.isBlank()) {
                        return Flux.empty();
                    }
                    hostCtx.appendHostAnswer(answer);
                    return Flux.just(answer);
                })
                .doFinally(signal -> {
                    hostCtx.complete();
                    loopTimer.detail("fast-path, signal=" + signal);
                    loopTimer.close();
                    log.info("━━━━━━━ Open Data Agent Fast-Path 完成 signal={} ━━━━━━━", signal);
                });
    }

    private Flux<String> streamFastSummary(
            OpenAIChatModel model, String question, String llmResultText, A2aHostChatContext hostCtx) {
        var messages = List.of(
                Msg.builder().role(MsgRole.SYSTEM).textContent(
                        "你是数据分析助手。前端已渲染图表与完整表格，请基于查询结果用 2-3 句精炼中文总结核心结论与关键数值，禁止编造。").build(),
                Msg.builder().role(MsgRole.USER).textContent(
                        "问题: " + question + "\n" + llmResultText).build()
        );
        return model.stream(messages, List.of(), GenerateOptions.builder().temperature(0.2).build())
                .mapNotNull(resp -> {
                    if (resp.getContent() == null) {
                        return null;
                    }
                    StringBuilder sb = new StringBuilder();
                    for (var block : resp.getContent()) {
                        if (block instanceof TextBlock tb && tb.getText() != null) {
                            sb.append(tb.getText());
                        }
                    }
                    if (sb.isEmpty()) {
                        return null;
                    }
                    String chunk = sb.toString();
                    hostCtx.appendHostAnswer(chunk);
                    return chunk;
                });
    }

    private Flux<String> buildHostAgentFlux(
            String sid,
            String uid,
            String trimmed,
            String domainCode,
            A2aHostModelRouter.ModelRoute route,
            OpenAIChatModel model,
            A2aHostChatContext hostCtx) {
        return Flux.defer(() -> {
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
                    sid, uid, route.tier(), model != null ? model.getModelName() : "default", trimmed);

            HostTraceRecorder.TimedStep loopTimer =
                    traceRecorder.timedStep(sid, "host-loop", null);

            return hostAgent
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
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private void syncFastPathTurnToAgentStateAsync(String sid, String uid, String question, String answer) {
        ASYNC_STATE_EXECUTOR.execute(() -> {
            try {
                AgentStateStore hostStore = stateStore.forAgent(A2aHostAgentFactory.AGENT_NAME);
                AgentState state = hostStore
                        .get(uid, sid, SpringRedisAgentStateStore.DEFAULT_AGENT_STATE_KEY, AgentState.class)
                        .orElseGet(() -> AgentState.builder().sessionId(sid).userId(uid).build());
                state.contextMutable().add(new UserMessage(question));
                state.contextMutable().add(new AssistantMessage(answer));
                hostStore.save(uid, sid, SpringRedisAgentStateStore.DEFAULT_AGENT_STATE_KEY, state);
            } catch (Exception e) {
                log.debug("[FastPath] 异步同步 Host Redis 会话状态失败: sessionId={}, error={}", sid, e.getMessage());
            }
        });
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

    private boolean isExternalAgentEnabled() {
        return a2aClientProperties != null
                && a2aClientProperties.getExternalAgent() != null
                && a2aClientProperties.getExternalAgent().isEnabled();
    }

    private static int countQuestionMarks(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '?' || c == '？') {
                count++;
            }
        }
        return count;
    }

    private String buildHostSystemPrompt(String userId, String domainCode, String currentQuestion) {
        String basePrompt = A2aHostPrompt.SYSTEM;
        if (isExternalAgentEnabled()) {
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
