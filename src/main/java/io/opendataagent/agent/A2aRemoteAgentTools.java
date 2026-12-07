package io.opendataagent.agent;

import io.agentscope.core.a2a.agent.A2aAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.A2aClientProperties;
import io.opendataagent.semantic.analysis.RootCauseAnalysisService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Host tools for dispatching sub-queries to the local HITL SQL Agent
 * and an optional pluggable external A2A Agent.
 */
@Slf4j
@Component
public class A2aRemoteAgentTools {

    private final A2aAgent sqlAgent;
    private final ObjectProvider<A2aAgent> externalAgentProvider;
    private final A2aClientProperties clientProperties;
    private final A2aSqlHitlRunner sqlHitlRunner;
    private final HostTraceRecorder traceRecorder;
    private final RootCauseAnalysisService rootCauseAnalysisService;

    public A2aRemoteAgentTools(
            @Qualifier("sqlQueryA2aAgent") A2aAgent sqlAgent,
            @Qualifier("externalA2aAgent") ObjectProvider<A2aAgent> externalAgentProvider,
            A2aClientProperties clientProperties,
            A2aSqlHitlRunner sqlHitlRunner,
            HostTraceRecorder traceRecorder) {
        this(sqlAgent, externalAgentProvider, clientProperties, sqlHitlRunner, traceRecorder, null);
    }

    @Autowired
    public A2aRemoteAgentTools(
            @Qualifier("sqlQueryA2aAgent") A2aAgent sqlAgent,
            @Qualifier("externalA2aAgent") ObjectProvider<A2aAgent> externalAgentProvider,
            A2aClientProperties clientProperties,
            A2aSqlHitlRunner sqlHitlRunner,
            HostTraceRecorder traceRecorder,
            @Autowired(required = false) RootCauseAnalysisService rootCauseAnalysisService) {
        this.sqlAgent = sqlAgent;
        this.externalAgentProvider = externalAgentProvider;
        this.clientProperties = clientProperties;
        this.sqlHitlRunner = sqlHitlRunner;
        this.traceRecorder = traceRecorder;
        this.rootCauseAnalysisService = rootCauseAnalysisService;
    }

    @Tool(name = "call_sql_agent", description = """
            将数据查询类子问题发给 SQL Agent。
            适用于指标统计、多维对比、明细查询、排名 Top-N 等需要查询数据库的问题。
            执行 SQL 前可能需要用户确认。
            """)
    public String callSqlAgent(
            @ToolParam(name = "query", description = "子问题原文") String query,
            A2aHostChatContext hostCtx) {
        if (query == null || query.isBlank()) {
            return "SQL Agent 调用失败: query 为空";
        }
        long timeoutMs = clientProperties.getSqlAgent().getTimeoutMs();
        if (hostCtx != null) {
            log.info("[HITL] Local SQL Agent, sessionId={}, query={}",
                    hostCtx.getSessionId(), query);
            try (var timer = traceRecorder.timedStep(
                    hostCtx.getSessionId(), "call_sql_agent", query.trim())) {
                return sqlHitlRunner.run(query.trim(), hostCtx, timeoutMs);
            }
        }
        return callRemote("SQL", sqlAgent, query, timeoutMs);
    }

    @Tool(name = "analyze_root_cause", description = """
            对指定业务指标执行确定性多维自动下钻归因分析（例如「为什么良品率偏低」「停机时长异常的原因是什么」「本月产量下降由哪个车间/产线引起」）。
            传入 timeRangePreset 时自动执行双期变化贡献归因（对可加指标算变化贡献度，对比率指标做自身变化+结构变化一阶分解）；
            不传时间窗时执行单期加权横向诊断，全程复用只读数据源与行级权限。
            """)
    public String analyzeRootCause(
            @ToolParam(name = "metric", description = "目标指标名称或编码，如 yield_rate / 良品率 / total_output / 总产量 / total_downtime / 停机时长")
            String metric,
            @ToolParam(name = "direction", required = false,
                    description = "异常方向：DROP(偏低/下降) 或 SPIKE(偏高/飙升)，可留空按指标元数据极性自动推断")
            String direction,
            @ToolParam(name = "timeRangePreset", required = false,
                    description = "可选相对时间范围（用于双期变化归因）：YESTERDAY/LAST_7_DAYS/LAST_30_DAYS/THIS_WEEK/LAST_WEEK/THIS_MONTH/LAST_MONTH")
            String timeRangePreset,
            @ToolParam(name = "compareMode", required = false,
                    description = "可选对比方式：MOM(环比，默认) 或 YOY(同比)")
            String compareMode,
            @ToolParam(name = "filterDimension", required = false,
                    description = "可选限定维度编码（如 workshop_name），用于限定在特定车间/产线内下钻")
            String filterDimension,
            @ToolParam(name = "filterValue", required = false,
                    description = "可选限定维度值（如 冲压车间），需与 filterDimension 同时提供")
            String filterValue,
            A2aHostChatContext hostCtx) {
        if (rootCauseAnalysisService == null) {
            return "归因分析服务未启用";
        }
        String domainCode = hostCtx != null ? hostCtx.getDomainCode() : null;
        var userCtx = hostCtx != null ? hostCtx.getUserContext() : java.util.Map.<String, String>of();
        try {
            if (hostCtx != null) {
                traceRecorder.step(hostCtx.getSessionId(), "analyze_root_cause",
                        "metric=" + metric + ", direction=" + direction
                                + ", range=" + timeRangePreset + ", compare=" + compareMode);
            }
            RootCauseAnalysisService.RootCauseReport report = rootCauseAnalysisService.analyze(
                    metric, direction, timeRangePreset, compareMode,
                    filterDimension, filterValue, null, domainCode, userCtx);
            return report.toMarkdownSummary();
        } catch (Exception e) {
            log.warn("[RootCause] 归因下钻失败: metric={}, error={}", metric, e.getMessage());
            return "归因下钻失败: " + e.getMessage() + "，可改用 call_sql_agent 手动分维度查询。";
        }
    }

    @Tool(name = "call_external_agent", description = """
            将非查库类的领域文档、流程规范或外部知识问答派发给已配置的可插拔外部 A2A Agent。
            仅在启用外部 Agent 时可用。
            """)
    public String callExternalAgent(
            @ToolParam(name = "query", description = "子问题原文") String query,
            A2aHostChatContext hostCtx) {
        A2aClientProperties.ExternalAgentEndpoint extCfg = clientProperties.getExternalAgent();
        A2aAgent externalAgent = externalAgentProvider.getIfAvailable();
        if (!extCfg.isEnabled() || externalAgent == null) {
            return "外部 A2A Agent 未启用（可通过 a2a.external-agent.enabled=true 接入自定义 A2A 服务）。";
        }
        if (hostCtx != null) {
            hostCtx.recordExternalCall();
            traceRecorder.step(hostCtx.getSessionId(),
                    "call_external_agent", query);
        }
        return callRemote(extCfg.getName(), externalAgent, query, extCfg.getTimeoutMs());
    }

    private String callRemote(
            String label, A2aAgent agent, String query, long timeoutMs) {
        if (query == null || query.isBlank()) {
            return label + " Agent 调用失败: query 为空";
        }
        try {
            log.info("[A2A] Calling {} Agent, query={}", label, query);
            Duration timeout = Duration.ofMillis(timeoutMs);
            Msg msg = agent.call(new UserMessage(query.trim())).block(timeout);
            String text = A2aMsgTexts.extract(msg);
            if (text.isBlank()) {
                return label + " Agent 返回空内容";
            }
            return text;
        } catch (Exception e) {
            log.warn("[A2A] {} Agent call failed: {}", label, e.getMessage());
            return label + " Agent 调用失败: " + e.getMessage();
        }
    }
}
