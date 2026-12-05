package io.opendataagent.tools;

import io.opendataagent.enums.SqlDialect;
import io.opendataagent.model.entity.ReviewResult;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * SQL 审查工具（严格解析 JSON，解析失败或缺少 result 字段时拦截，不静默放行）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewTool {

    private final OpenAIChatModel openAIChatModel;

    @Value("${dsl.translator.dialect:postgresql}")
    private String dialect = "postgresql";

    /**
     * 审查 SQL 是否正确。
     *
     * @param sql    待审查的 SQL
     * @param schema 上下文 schema 摘要
     * @return 审查结果
     */
    public ReviewResult reviewSql(String sql, String schema) {
        return reviewSql(sql, schema, null);
    }

    public ReviewResult reviewSql(String sql, String schema, SqlDialect targetDialect) {
        // DeepSeek 不支持 json_schema response_format，使用 jsonObject（提示词中已含格式说明）
        ResponseFormat responseFormat = ResponseFormat.jsonObject();
        String dialectName = targetDialect != null ? targetDialect.getDisplayName() : resolveDialectDisplayName();

        String prompt = """
                你是 %s 专家。请检查以下 SQL，并以 json 格式输出结果。

                检查项：
                1. 表是否存在
                2. 字段是否存在
                3. JOIN 是否合理
                4. GROUP BY 是否缺失
                5. 聚合函数是否正确
                6. WHERE 条件是否合理

                Schema:
                %s

                SQL:
                %s

                必须严格按以下 json 格式输出，不要加任何其他文字：
                {"result": true,"reason": "ok"}
                """.formatted(dialectName, schema, sql);

        GenerateOptions options = GenerateOptions.builder()
                .responseFormat(responseFormat)
                .temperature(0.2)
                .build();

        String response = callLlm(dialectName, prompt, options);
        return parseReviewResponse(response);
    }

    /**
     * 严格解析审查结果 JSON；解析失败或缺少 boolean result 字段时返回拦截（result=false），不静默放行。
     */
    ReviewResult parseReviewResponse(String response) {
        try {
            String json = extractJson(cleanMarkdown(response));
            JSONObject parsed = JSON.parseObject(json);
            if (parsed == null || !parsed.containsKey("result") || parsed.getBoolean("result") == null) {
                log.warn("reviewSql 返回缺少布尔 result 字段，已拦截，原始：{}", response);
                ReviewResult rejected = new ReviewResult();
                rejected.setResult(false);
                rejected.setReason("SQL审查响应缺少合法的 result 布尔字段，已拦截，请重新审查");
                return rejected;
            }
            ReviewResult result = new ReviewResult();
            result.setResult(parsed.getBoolean("result"));
            result.setReason(parsed.getString("reason"));
            return result;
        } catch (Exception e) {
            log.warn("reviewSql JSON 解析失败，已拦截：{}，原始：{}", e.getMessage(), response);
            ReviewResult rejected = new ReviewResult();
            rejected.setResult(false);
            rejected.setReason("SQL审查响应非合法JSON，已拦截，请重新审查");
            return rejected;
        }
    }

    private String resolveDialectDisplayName() {
        String d = dialect == null ? "postgresql" : dialect.trim().toLowerCase(Locale.ROOT);
        return switch (d) {
            case "mysql" -> "MySQL";
            case "postgresql", "postgres", "pg" -> "PostgreSQL";
            default -> d.toUpperCase(Locale.ROOT);
        };
    }

    /**
     * 调用 LLM 并返回文本内容。
     */
    private String callLlm(String dialectName, String userPrompt, GenerateOptions options) {
        var messages = List.of(
                Msg.builder().role(MsgRole.SYSTEM)
                        .textContent("你是" + dialectName + " SQL审查专家，只输出JSON。").build(),
                Msg.builder().role(MsgRole.USER).textContent(userPrompt).build()
        );
        // agentscope Model.stream 返回 Flux<ChatResponse>，取最后一个非空内容
        StringBuilder sb = new StringBuilder();
        openAIChatModel.stream(messages, List.of(), options)
                .doOnNext(resp -> {
                    if (resp.getContent() != null) {
                        for (var block : resp.getContent()) {
                            if (block instanceof io.agentscope.core.message.TextBlock tb) {
                                sb.append(tb.getText());
                            }
                        }
                    }
                })
                .blockLast();
        return sb.toString();
    }

    private String cleanMarkdown(String raw) {
        if (raw == null || raw.isBlank()) return "";
        return raw.trim()
                .replaceAll("^```(?:json)?\\s*\\n?", "")
                .replaceAll("\\n?```\\s*$", "")
                .trim();
    }

    private String extractJson(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }
}
