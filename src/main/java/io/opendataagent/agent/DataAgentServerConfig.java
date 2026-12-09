package io.opendataagent.agent;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.tools.AgentToolRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Exposes Open Data Agent's semantic SQL query agent endpoint ({@code /.well-known/agent-card.json}).
 */
@Configuration
public class DataAgentServerConfig {

    @Bean(name = "sqlQueryReActAgent")
    public ReActAgent sqlQueryReActAgent(
            OpenAIChatModel model,
            AgentToolRegistry toolRegistry) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(toolRegistry);
        return ReActAgent.builder()
                .name("sql-query-agent")
                .sysPrompt(SqlAgentPrompt.SUPERVISOR_PROMPT)
                .model(model)
                .toolkit(toolkit)
                .maxIters(4)
                .build();
    }
}
