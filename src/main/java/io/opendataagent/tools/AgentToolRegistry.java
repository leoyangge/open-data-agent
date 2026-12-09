package io.opendataagent.tools;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Single safe tool surface exposed to Open Data Agent's non-interactive SQL query agent endpoint ({@code /.well-known/agent-card.json}).
 * <p>
 * Raw SQL, EnrichedQueryDSL, and JDBC parameters are never accepted from or relayed through the LLM.
 * All compilation, validation, RLS/SYSTEM filter injection, AST checking, EXPLAIN dry-run, and read-only
 * execution occur deterministically inside {@link SemanticQueryPipeline}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentToolRegistry {

    private final SemanticQueryPipeline pipeline;
    private final DataAgentConfirmProperties confirmProperties;

    @Tool(name = "query_business_data",
            description = """
                    作用：根据自然语言业务问题，在服务端完成意图识别、语义元数据召回、DSL生成与校验、参数化SQL翻译、AST安全检查、EXPLAIN预检与只读执行，并返回结构化查询结果。
                    限制：仅接受自然语言业务问题，严禁自行编造SQL或绕过语义层。
                    """)
    public String queryBusinessData(
            @ToolParam(name = "question", description = "用户原始或完整的自然语言数据查询问题")
            String question,
            AgentSessionContext session) {
        log.info("━━━ [OpenDataAgent] query_business_data ━━━");
        if (question == null || question.isBlank()) {
            return "查询失败: question 不能为空";
        }
        return pipeline.runNonInteractive(question.trim(), session, confirmProperties);
    }

    /**
     * Delegates to {@link SemanticQueryPipeline#formatToolResultForLlm(List, int, int)} for backwards compatibility.
     */
    public static String formatToolResultForLlm(
            List<Map<String, Object>> result, int llmMaxRows, int dbMaxRows) {
        return SemanticQueryPipeline.formatToolResultForLlm(result, llmMaxRows, dbMaxRows);
    }
}
