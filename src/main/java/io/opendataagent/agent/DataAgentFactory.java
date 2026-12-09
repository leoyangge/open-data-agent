package io.opendataagent.agent;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import io.opendataagent.agent.trace.JsonlTraceMiddleware;
import io.opendataagent.memory.impl.SpringRedisAgentStateStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Open Data Agent 工厂：按路由选出的模型与用户长期记忆提示词每次请求构建无状态 {@link ReActAgent}。
 * <p>
 * 短期多轮消息状态统一交由 {@link SpringRedisAgentStateStore} 按 {@code RuntimeContext(userId, sessionId)} 托管。
 */
@Component
public class DataAgentFactory {

    /** Agent 名，同时作为 Redis 状态键命名空间 */
    public static final String AGENT_NAME = "openDataAgent";

    private final Toolkit templateToolkit;
    private final SpringRedisAgentStateStore stateStore;
    private final ObjectProvider<JsonlTraceMiddleware> traceMiddleware;

    @Autowired
    public DataAgentFactory(
            DataAgentTools tools,
            SpringRedisAgentStateStore stateStore,
            ObjectProvider<JsonlTraceMiddleware> traceMiddleware) {
        this.templateToolkit = new Toolkit();
        if (tools != null) {
            this.templateToolkit.registerTool(tools);
        }
        this.stateStore = stateStore;
        this.traceMiddleware = traceMiddleware;
    }

    /**
     * 创建指定模型与默认系统提示词的 Open Data Agent。
     *
     * @param model 目标模型
     * @return 名为 openDataAgent 的 ReActAgent
     */
    public ReActAgent create(Model model) {
        return create(model, DataAgentPrompt.SYSTEM);
    }

    /**
     * 创建指定模型与自定义系统提示词（已拼入 PG 用户长期记忆）的 Open Data Agent。
     *
     * @param model           目标模型
     * @param customSysPrompt 系统提示词（为空时回退 {@link DataAgentPrompt#SYSTEM}）
     * @return 名为 openDataAgent 的 ReActAgent
     */
    public ReActAgent create(Model model, String customSysPrompt) {
        Toolkit toolkit = templateToolkit.copy();

        String effectivePrompt = (customSysPrompt == null || customSysPrompt.isBlank())
                ? DataAgentPrompt.SYSTEM
                : customSysPrompt;

        ReActAgent.Builder builder = ReActAgent.builder()
                .name(AGENT_NAME)
                .sysPrompt(effectivePrompt)
                .model(model)
                .toolkit(toolkit)
                .maxIters(10)
                // SSE 中断时会话可能残留未完成的 tool_call；开启后自动补错误结果继续对话。
                .enablePendingToolRecovery(true);

        if (stateStore != null) {
            // 按 Agent 名隔离 Redis 状态键
            builder.stateStore(stateStore.forAgent(AGENT_NAME));
        }

        JsonlTraceMiddleware middleware = traceMiddleware != null
                ? traceMiddleware.getIfAvailable()
                : null;
        if (middleware != null) {
            builder.middleware(middleware);
        }
        return builder.build();
    }
}
