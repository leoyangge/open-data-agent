package io.opendataagent.agent;

import io.agentscope.core.a2a.agent.A2aAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.A2aClientProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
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

    public A2aRemoteAgentTools(
            @Qualifier("sqlQueryA2aAgent") A2aAgent sqlAgent,
            @Qualifier("externalA2aAgent") ObjectProvider<A2aAgent> externalAgentProvider,
            A2aClientProperties clientProperties,
            A2aSqlHitlRunner sqlHitlRunner,
            HostTraceRecorder traceRecorder) {
        this.sqlAgent = sqlAgent;
        this.externalAgentProvider = externalAgentProvider;
        this.clientProperties = clientProperties;
        this.sqlHitlRunner = sqlHitlRunner;
        this.traceRecorder = traceRecorder;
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
