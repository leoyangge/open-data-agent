package io.opendataagent.agent;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.agent.trace.JsonlTraceMiddleware;
import io.opendataagent.tools.AgentToolRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Factory creating per-request SQL ReActAgent instances with HITL permission guard on {@code execute_sql}.
 */
@Component
public class SqlQueryHitlAgentFactory {

    private static final String[] ALLOW_TOOLS = {
            "classify_intent",
            "retrieve_metadata",
            "generate_dsl",
            "validate_dsl",
            "enrich_dsl",
            "translate_sql",
            "review_sql"
    };

    private final OpenAIChatModel model;
    private final AgentToolRegistry toolRegistry;
    private final ObjectProvider<JsonlTraceMiddleware> traceMiddleware;

    public SqlQueryHitlAgentFactory(
            OpenAIChatModel model,
            AgentToolRegistry toolRegistry,
            ObjectProvider<JsonlTraceMiddleware> traceMiddleware) {
        this.model = model;
        this.toolRegistry = toolRegistry;
        this.traceMiddleware = traceMiddleware;
    }

    public ReActAgent create() {
        PermissionContextState.Builder perm = PermissionContextState.builder()
                .mode(PermissionMode.DEFAULT);
        for (String name : ALLOW_TOOLS) {
            perm.addAllowRule(name, new PermissionRule(
                    name, null, PermissionBehavior.ALLOW, "hitl-policy"));
        }
        perm.addAskRule("execute_sql", new PermissionRule(
                "execute_sql", null, PermissionBehavior.ASK, "hitl-policy"));

        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(toolRegistry);

        ReActAgent.Builder builder = ReActAgent.builder()
                .name("sql-query-hitl-agent")
                .sysPrompt(SqlAgentPrompt.SUPERVISOR_PROMPT)
                .model(model)
                .toolkit(toolkit)
                .permissionContext(perm.build())
                .maxIters(15);

        JsonlTraceMiddleware middleware = traceMiddleware.getIfAvailable();
        if (middleware != null) {
            builder.middleware(middleware);
        }
        return builder.build();
    }
}
