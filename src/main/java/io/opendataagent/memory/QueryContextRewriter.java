package io.opendataagent.memory;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.agent.DataAgentModelRouter;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.model.dto.dsl.SemanticFilter;
import io.opendataagent.model.dto.dsl.SemanticHaving;
import io.opendataagent.model.dto.dsl.SemanticOrderBy;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import io.opendataagent.model.dto.dsl.SemanticTimeDimension;
import io.opendataagent.model.dto.dsl.SemanticWindowRank;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 多轮问数上下文消歧与改写器：
 * 规则预检 + Fast LLM 改写，结合最近 N 轮语义快照栈将指代词/短句追问补全为自包含完整查询。
 */
@Slf4j
@Component
public class QueryContextRewriter {

    /**
     * 追问/省略特征词：代词开头、替换下钻动词、对比省略尾。
     * <p>
     * 只收真正无法独立成句的表达，避免为自包含问句（如"按车间统计总产量"）白花一次 Fast LLM 调用。
     */
    private static final Pattern ELLIPSIS_PATTERN = Pattern.compile(
            "^(那|这个|这些|那些|其中|换成|改成|如果换成|改为|只要|只看|除了|排除|相比|同上|同理|再看|再查|再对比|对比一下|改按|换按)"
                    + "|(呢[？?]?$)"
                    + "|(的话[？?]?$)"
                    + "|^(what\\s+about|how\\s+about|and\\s+what\\s+about|and\\s+for|now\\s+(show|break|group|filter|switch|change)"
                    + "|switch\\s+to|change\\s+to|instead|only\\s+for|just\\s+for|except|excluding|exclude|filter\\s+by"
                    + "|compare\\s+with|compare\\s+to|same\\s+for|ditto|also|break\\s+it\\s+down|drill\\s+down|those|these|that\\s+one|them)\\b"
                    + "|\\b(instead|as\\s+well|too)[?!.]?$",
            Pattern.CASE_INSENSITIVE);

    private static final int MAX_FILTER_NESTING_DEPTH = 8;

    private final DataAgentModelRouter modelRouter;
    private final MemoryProperties memoryProperties;

    public QueryContextRewriter(
            DataAgentModelRouter modelRouter,
            MemoryProperties memoryProperties) {
        this.modelRouter = modelRouter;
        this.memoryProperties = memoryProperties != null ? memoryProperties : new MemoryProperties();
    }

    public String rewriteIfNeeded(String currentQuery, SemanticSessionSnapshot previousSnapshot) {
        return rewriteIfNeeded(currentQuery, previousSnapshot, null);
    }

    public String rewriteIfNeeded(String currentQuery,
                                  SemanticSessionSnapshot previousSnapshot,
                                  String profileJson) {
        if (previousSnapshot == null) {
            return currentQuery;
        }
        return rewriteIfNeeded(currentQuery, List.of(previousSnapshot), profileJson);
    }

    /**
     * 结合最近 N 轮语义快照栈（从早到晚）与用户画像，按需对追问执行上下文补全改写。
     */
    public String rewriteIfNeeded(String currentQuery,
                                  List<SemanticSessionSnapshot> history,
                                  String profileJson) {
        if (currentQuery == null || currentQuery.isBlank()) {
            return currentQuery;
        }
        List<SemanticSessionSnapshot> validHistory = history == null ? List.of() : history.stream()
                .filter(s -> s != null && s.getDsl() != null)
                .toList();
        if (validHistory.isEmpty()) {
            return currentQuery;
        }

        String trimmed = currentQuery.trim();
        if (!shouldRewrite(trimmed)) {
            log.debug("[Rewriter] 判定为独立完整查询，无需改写: {}", trimmed);
            return trimmed;
        }

        log.info("[Rewriter] 检测到多轮追问/省略特征，触发 Fast LLM 上下文改写 (historyTurns={}): '{}'",
                validHistory.size(), trimmed);
        try {
            String rewritten = callFastLlmRewrite(trimmed, validHistory, profileJson);
            if (rewritten != null && !rewritten.isBlank()) {
                log.info("[Rewriter] 改写成功: '{}' -> '{}'", trimmed, rewritten);
                return rewritten;
            }
        } catch (Exception e) {
            log.warn("[Rewriter] 上下文改写异常，降级回退原句: {}", e.getMessage());
        }
        return trimmed;
    }

    public boolean shouldRewrite(String query) {
        return query != null && ELLIPSIS_PATTERN.matcher(query.trim()).find();
    }

    private String truncateProfile(String profileJson) {
        int maxChars = memoryProperties.getLongterm().getProfile().getMaxChars();
        return maxChars > 0 && profileJson.length() > maxChars
                ? profileJson.substring(0, maxChars)
                : profileJson;
    }

    /**
     * 构建结构化多轮前序上下文（完整保留指标、实体、维度、时间粒度、缺失桶补零、命名过滤规则、嵌套AND/OR过滤、HAVING、窗口排名、排序与分页）。
     */
    String buildContextDescription(List<SemanticSessionSnapshot> history, String profileJson) {
        StringBuilder contextDesc = new StringBuilder();
        if (profileJson != null && !profileJson.isBlank()) {
            contextDesc.append("用户画像: ")
                    .append(truncateProfile(profileJson))
                    .append("\n");
        }
        int total = history.size();
        for (int i = 0; i < total; i++) {
            SemanticSessionSnapshot snap = history.get(i);
            SemanticQueryDSL dsl = snap.getDsl();
            String label = (i == total - 1) ? "最近一轮" : "前序第" + (i + 1) + "轮";
            contextDesc.append("【").append(label).append("】\n");
            String q = (snap.getEffectiveQuestion() != null && !snap.getEffectiveQuestion().isBlank())
                    ? snap.getEffectiveQuestion() : snap.getQuestion();
            contextDesc.append("- 问句: ").append(q).append("\n");

            List<String> prevMetrics = dsl.resolveMetrics();
            if (!prevMetrics.isEmpty()) {
                contextDesc.append("- 指标: ").append(String.join(", ", prevMetrics)).append("\n");
            }
            if (dsl.getEntity() != null && !dsl.getEntity().isBlank()) {
                contextDesc.append("- 实体: ").append(dsl.getEntity()).append("\n");
            }
            if (dsl.getDimensions() != null && !dsl.getDimensions().isEmpty()) {
                contextDesc.append("- 维度: ").append(String.join(", ", dsl.getDimensions())).append("\n");
            }
            if (dsl.getAttributes() != null && !dsl.getAttributes().isEmpty()) {
                contextDesc.append("- 明细属性: ").append(String.join(", ", dsl.getAttributes())).append("\n");
            }
            SemanticTimeDimension td = dsl.getTimeDimension();
            if (td != null && td.getGranularity() != null && !td.getGranularity().isBlank()) {
                contextDesc.append("- 时间粒度: ").append(td.getGranularity());
                if (td.getField() != null && !td.getField().isBlank()) {
                    contextDesc.append(" (field=").append(td.getField()).append(")");
                }
                contextDesc.append("\n");
            }
            if (dsl.getTimeRange() != null && dsl.getTimeRange().normalizedPreset() != null) {
                contextDesc.append("- 时间范围: ").append(dsl.getTimeRange().normalizedPreset());
                if ("CUSTOM".equals(dsl.getTimeRange().normalizedPreset())) {
                    contextDesc.append(" (").append(dsl.getTimeRange().getStartDate())
                            .append(" ~ ").append(dsl.getTimeRange().getEndDate()).append(")");
                }
                contextDesc.append("\n");
            }
            if (Boolean.TRUE.equals(dsl.getFillMissingBuckets())) {
                contextDesc.append("- 缺失时间桶补零: 开启 (fillMissingBuckets=true)\n");
            }
            if (dsl.getComparison() != null && dsl.getComparison().normalizedType() != null) {
                contextDesc.append("- 对比分析: ").append(dsl.getComparison().normalizedType()).append("\n");
            }
            if (dsl.getPresetFilters() != null && !dsl.getPresetFilters().isEmpty()) {
                contextDesc.append("- 命名业务规则: ").append(String.join(", ", dsl.getPresetFilters())).append("\n");
            }
            if (dsl.getFilters() != null && !dsl.getFilters().isEmpty()) {
                String filterText = dsl.getFilters().stream()
                        .map(QueryContextRewriter::formatFilter)
                        .filter(s -> s != null && !s.isBlank())
                        .collect(Collectors.joining("; "));
                if (!filterText.isEmpty()) {
                    contextDesc.append("- 过滤条件: ").append(filterText).append("\n");
                }
            }
            if (dsl.getHaving() != null && !dsl.getHaving().isEmpty()) {
                String havingText = dsl.getHaving().stream()
                        .filter(h -> h != null && h.getMetric() != null)
                        .map(QueryContextRewriter::formatHaving)
                        .collect(Collectors.joining("; "));
                if (!havingText.isEmpty()) {
                    contextDesc.append("- HAVING条件: ").append(havingText).append("\n");
                }
            }
            String windowRankText = formatWindowRank(dsl.getWindowRank());
            if (!windowRankText.isEmpty()) {
                contextDesc.append("- 窗口排名: ").append(windowRankText).append("\n");
            }
            if (dsl.getOrderBy() != null && !dsl.getOrderBy().isEmpty()) {
                String orderText = dsl.getOrderBy().stream()
                        .filter(o -> o != null && o.getField() != null)
                        .map(QueryContextRewriter::formatOrderBy)
                        .collect(Collectors.joining(", "));
                if (!orderText.isEmpty()) {
                    contextDesc.append("- 排序: ").append(orderText).append("\n");
                }
            }
            if (dsl.getLimit() != null && dsl.getLimit() > 0 && dsl.getLimit() < 1000) {
                contextDesc.append("- 条数上限: ").append(dsl.getLimit()).append("\n");
            }
            if (dsl.getOffset() != null && dsl.getOffset() > 0) {
                contextDesc.append("- 分页偏移: ").append(dsl.getOffset()).append("\n");
            }
        }
        return contextDesc.toString();
    }

    static String formatFilter(SemanticFilter f) {
        return formatFilter(f, 0);
    }

    private static String formatFilter(SemanticFilter f, int depth) {
        if (f == null || depth > MAX_FILTER_NESTING_DEPTH) {
            return "";
        }
        if (f.isGroup()) {
            String logic = f.resolvedLogic();
            String inner = f.getChildren().stream()
                    .map(child -> formatFilter(child, depth + 1))
                    .filter(s -> s != null && !s.isBlank())
                    .collect(Collectors.joining(" " + logic + " "));
            return inner.isEmpty() ? "" : "(" + inner + ")";
        }
        String target = f.resolveTargetCode();
        if (target == null || target.isBlank()) {
            return "";
        }
        String op = f.resolvedOperator();
        if ("IS_NULL".equals(op) || "IS_NOT_NULL".equals(op)) {
            return target + " " + op;
        }
        if (f.getValues() != null && !f.getValues().isEmpty()) {
            String vals = f.getValues().stream()
                    .filter(Objects::nonNull)
                    .collect(Collectors.joining(", "));
            return target + " " + op + " [" + vals + "]";
        }
        return target + " " + op + " " + f.getValue();
    }

    static String formatWindowRank(SemanticWindowRank wr) {
        if (wr == null) {
            return "";
        }
        boolean hasTopN = wr.getTopN() != null && wr.getTopN() > 0;
        boolean hasOrderBy = wr.getOrderBy() != null && !wr.getOrderBy().isEmpty();
        if (!hasTopN && !hasOrderBy) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(wr.resolvedRankFunction());
        if (hasTopN) {
            sb.append(" Top ").append(wr.getTopN());
        }
        if (wr.getPartitionBy() != null && !wr.getPartitionBy().isEmpty()) {
            String partitions = wr.getPartitionBy().stream()
                    .filter(p -> p != null && !p.isBlank())
                    .map(String::trim)
                    .collect(Collectors.joining(", "));
            if (!partitions.isEmpty()) {
                sb.append(", 分组(partitionBy)=[").append(partitions).append("]");
            }
        }
        if (hasOrderBy) {
            String orders = wr.getOrderBy().stream()
                    .filter(o -> o != null && o.getField() != null && !o.getField().isBlank())
                    .map(QueryContextRewriter::formatOrderBy)
                    .collect(Collectors.joining(", "));
            if (!orders.isEmpty()) {
                sb.append(", 排序(orderBy)=[").append(orders).append("]");
            }
        }
        sb.append(", 别名=").append(wr.resolvedRankAlias());
        return sb.toString();
    }

    private static String formatHaving(SemanticHaving h) {
        return h.getMetric() + " " + (h.getOperator() == null ? "GT" : h.getOperator()) + " " + h.getValue();
    }

    private static String formatOrderBy(SemanticOrderBy o) {
        return o.getField() + " " + (o.getDirection() == null ? "DESC" : o.getDirection());
    }

    /**
     * 调用 Fast 档位模型进行轻量改写（测试子类可覆写）。
     */
    protected String callFastLlmRewrite(
            String query, List<SemanticSessionSnapshot> history, String profileJson) {
        OpenAIChatModel fastModel = modelRouter.resolveTier("fast");
        String contextDesc = buildContextDescription(history, profileJson);

        String prompt = """
                你是一个自然语言数据查询上下文补全助手。
                【前序上下文（按时间从早到晚，以最近一轮为主要继承对象；若用户提及更早轮次的对象可回溯）】
                %s
                【当前用户问题】
                %s

                【任务要求】
                请结合前序上下文信息，将当前问题的省略、代词或指代消解补全为一句自包含、完整、通顺的查询语句。
                - 如果当前问题是针对前序查询的追问（如切换车间/班次/时间粒度、替换指标、下钻维度、增删过滤条件），请继承核心指标、实体、命名业务规则及未冲突条件；
                - 如果当前问题已经自包含且与前序无关，请直接输出当前原句；
                - 必须直接输出改写后的一句话，严禁包含任何前缀、解释、标点引号或问候语。
                """.formatted(contextDesc, query);

        StringBuilder sb = new StringBuilder();
        fastModel.stream(List.of(new UserMessage(prompt)), List.of(), null)
                .doOnNext(resp -> {
                    if (resp.getContent() != null) {
                        for (var block : resp.getContent()) {
                            if (block instanceof TextBlock tb) {
                                sb.append(tb.getText());
                            }
                        }
                    }
                })
                .blockLast(Duration.ofSeconds(10));

        String result = sb.toString().trim();
        if (result.startsWith("\"") && result.endsWith("\"") && result.length() > 2) {
            result = result.substring(1, result.length() - 1).trim();
        }
        return result;
    }
}
