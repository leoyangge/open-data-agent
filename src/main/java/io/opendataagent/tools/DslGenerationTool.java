package io.opendataagent.tools;

import com.alibaba.fastjson2.JSON;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.agent.DataAgentModelRouter;
import io.opendataagent.agent.QuestionComplexityClassifier;
import lombok.extern.slf4j.Slf4j;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
import io.opendataagent.semantic.prompt.SemanticPromptTemplates;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

/**
 * 语义 DSL 生成工具：基于问题、意图与候选元数据调用 LLM 生成 DSL。
 * <p>
 * 复用 {@link SemanticPromptTemplates#DSL_GENERATION_SYSTEM_PROMPT}。
 */
@Slf4j
@Component
public class DslGenerationTool {

    private final OpenAIChatModel openAIChatModel;
    private final CandidateContextTool candidateContextTool;
    private final DataAgentModelRouter modelRouter;

    public DslGenerationTool(OpenAIChatModel openAIChatModel, CandidateContextTool candidateContextTool) {
        this(openAIChatModel, candidateContextTool, null);
    }

    @Autowired
    public DslGenerationTool(OpenAIChatModel openAIChatModel,
                             CandidateContextTool candidateContextTool,
                             @Autowired(required = false) DataAgentModelRouter modelRouter) {
        this.openAIChatModel = openAIChatModel;
        this.candidateContextTool = candidateContextTool;
        this.modelRouter = modelRouter;
    }

    /**
     * 生成语义查询 DSL。
     *
     * @param question  用户自然语言问题
     * @param intent    意图类型
     * @param candidate 检索候选集（用于构建候选上下文）
     * @return 语义 DSL
     */
    public SemanticQueryDSL generate(String question,
                                     IntentResult.IntentType intent,
                                     DslCandidate candidate) {
        String context = candidateContextTool.buildCandidateContext(candidate);
        return generateWithContext(question, intent, context);
    }

    /**
     * Record of a previous failed compile attempt fed back into the LLM for targeted self-correction.
     */
    public record AttemptFeedback(String dslJson, String stage, String error) {
    }

    /**
     * 使用已有候选上下文文本生成语义 DSL。
     *
     * @param question       用户自然语言问题
     * @param intent         意图类型
     * @param candidateText  候选元数据文本
     * @return 语义 DSL
     */
    public SemanticQueryDSL generateWithContext(String question,
                                                IntentResult.IntentType intent,
                                                String candidateText) {
        return generateWithFeedback(question, intent, candidateText, List.of());
    }

    /**
     * 使用候选上下文与历史失败反馈生成/修正语义 DSL（服务端闭环自修复）。
     *
     * @param question         用户自然语言问题
     * @param intent           意图类型
     * @param candidateText    候选元数据文本
     * @param previousAttempts 历史编译失败反馈列表（为空时为首次生成）
     * @return 语义 DSL
     */
    public SemanticQueryDSL generateWithFeedback(String question,
                                                 IntentResult.IntentType intent,
                                                 String candidateText,
                                                 List<AttemptFeedback> previousAttempts) {
        if (modelRouter != null && !modelRouter.isLlmConfigured()) {
            throw new IllegalArgumentException(
                    "LLM_API_KEY 未配置，当前处于零 LLM 模式；请配置 LLM_API_KEY 或通过 MCP 使用 search_semantic_context + execute_semantic_dsl 工具");
        }
        int attemptNum = (previousAttempts == null ? 0 : previousAttempts.size()) + 1;
        log.info("━━━ [Pipeline] DslGenerationTool 启动 (attempt={}) ━━━", attemptNum);
        String userPrompt = buildUserPrompt(question, intent, candidateText, previousAttempts);
        OpenAIChatModel model = resolveGenerationModel(question, attemptNum);
        String response = callLlm(
                model,
                SemanticPromptTemplates.DSL_GENERATION_SYSTEM_PROMPT,
                userPrompt,
                GenerateOptions.builder()
                        .responseFormat(ResponseFormat.jsonObject())
                        .temperature(0.2)
                        .build());
        log.info("[Pipeline] DSL生成原始响应 (attempt={}): {}", attemptNum, response);

        try {
            String json = extractJson(response);
            SemanticQueryDSL dsl = JSON.parseObject(json, SemanticQueryDSL.class);
            if (dsl == null) {
                throw new IllegalArgumentException("模型返回的DSL为空");
            }
            log.info("━━━ [Pipeline] DslGenerationTool 完成 (attempt={}) ━━━", attemptNum);
            return dsl;
        } catch (Exception e) {
            log.error("DSL解析失败: {}, raw={}", e.getMessage(), response);
            throw new IllegalArgumentException(
                    "DSL解析失败: " + e.getMessage(), e);
        }
    }

    /**
     * 组装 DSL 生成用户提示词（重试时追加精确错误反馈）。
     */
    private String buildUserPrompt(String question,
                                   IntentResult.IntentType intent,
                                   String candidateText,
                                   List<AttemptFeedback> previousAttempts) {
        StringBuilder sb = new StringBuilder();
        sb.append("当前日期: ").append(LocalDate.now(SemanticTimeRange.getDefaultZoneId())).append("\n");
        sb.append("用户问题: ").append(question).append("\n");
        sb.append("意图类型: ").append(intent.name()).append("\n");
        sb.append("\n候选元数据:\n");
        sb.append(candidateText != null ? candidateText : "");
        if (previousAttempts != null && !previousAttempts.isEmpty()) {
            sb.append("\n\n## 上次生成失败反馈（请严格根据错误原因修正 DSL，勿重复同样错误）\n");
            for (int i = 0; i < previousAttempts.size(); i++) {
                AttemptFeedback fb = previousAttempts.get(i);
                sb.append("第 ").append(i + 1).append(" 次尝试失败 [").append(fb.stage()).append("]: ")
                        .append(fb.error()).append("\n");
                if (fb.dslJson() != null && !fb.dslJson().isBlank()) {
                    sb.append("错误DSL: ").append(fb.dslJson()).append("\n");
                }
            }
        }
        return sb.toString();
    }

    /**
     * 同步调用 LLM 并汇总文本内容。
     *
     * @param systemPrompt 系统提示
     * @param userPrompt   用户提示
     * @param options      生成选项
     * @return 完整响应文本
     */
    private OpenAIChatModel resolveGenerationModel(String question, int attemptNum) {
        if (modelRouter == null) {
            return openAIChatModel;
        }
        OpenAIChatModel routed = attemptNum > 1
                ? modelRouter.resolveTier(QuestionComplexityClassifier.TIER_STRONG)
                : modelRouter.resolve(question);
        return routed != null ? routed : openAIChatModel;
    }

    private String callLlm(OpenAIChatModel model,
                           String systemPrompt,
                           String userPrompt,
                           GenerateOptions options) {
        var messages = List.of(
                Msg.builder().role(MsgRole.SYSTEM).textContent(systemPrompt).build(),
                Msg.builder().role(MsgRole.USER).textContent(userPrompt).build()
        );
        StringBuilder sb = new StringBuilder();
        model.stream(messages, List.of(), options)
                .doOnNext(resp -> appendContent(resp, sb))
                .blockLast();
        return sb.toString();
    }

    /**
     * 将 ChatResponse 中的文本块追加到缓冲。
     *
     * @param resp 模型响应
     * @param sb   文本缓冲
     */
    private void appendContent(ChatResponse resp, StringBuilder sb) {
        if (resp.getContent() == null) {
            return;
        }
        for (var block : resp.getContent()) {
            if (block instanceof TextBlock tb) {
                sb.append(tb.getText());
            }
        }
    }

    /**
     * 从模型输出中截取 JSON 对象子串。
     *
     * @param text 原始文本
     * @return JSON 子串
     */
    private String extractJson(String text) {
        if (text == null) {
            return "{}";
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }
}
