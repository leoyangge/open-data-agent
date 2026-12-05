package io.opendataagent.tools;

import com.alibaba.fastjson2.JSON;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.opendataagent.config.BusinessDataSourceProperties;
import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.enums.SqlDialect;
import io.opendataagent.model.dto.dsl.*;
import io.opendataagent.model.entity.ReviewResult;
import io.opendataagent.semantic.clarify.QueryClarificationService;
import io.opendataagent.semantic.feedback.BadCaseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * SQL Agent tool registry: intent classification, metadata retrieval, DSL generation,
 * validation, enrichment, SQL translation, EXPLAIN+LLM review, and read-only SQL execution.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentToolRegistry {

    private final IntentTool intentTool;
    private final RetrievalTool retrievalTool;
    private final CandidateContextTool candidateContextTool;
    private final DslGenerationTool dslGenerationTool;
    private final ValidationTool validationTool;
    private final EnrichmentTool enrichmentTool;
    private final TranslationTool translationTool;
    private final SqlExecuteTool sqlExecuteTool;
    private final ReviewTool reviewTool;
    private final BadCaseService badCaseService;
    private final BusinessDataSourceRouter dataSourceRouter;
    private final BusinessDataSourceProperties businessDataSourceProperties;
    private final QueryClarificationService clarificationService;

    @Value("${dsl.result.llm-max-rows:30}")
    private int llmMaxRows = 30;

    @Tool(name = "classify_intent",
            description = """
                    作用：识别用户自然语言问题的业务意图类型（METRIC_QUERY / DIMENSION_ANALYSIS / DETAIL_QUERY / NON_BUSINESS）。
                    限制：只负责意图分类，不检索元数据，不生成DSL，不执行SQL。
                    """)
    public String classifyIntent(
            @ToolParam(name = "question", description = "用户原始自然语言问题")
            String question,
            AgentSessionContext session) {
        log.info("━━━ [SQL-Agent] classify_intent ━━━");
        IntentResult result = intentTool.classify(question);
        if (session != null) {
            if (session.getQuestion() == null || session.getQuestion().isBlank()) {
                session.setQuestion(question);
            }
            session.setIntentResult(result);
            session.setIntent(result.getIntent());
        }
        return "意图识别完成。结果: " + JSON.toJSONString(result);
    }

    @Tool(name = "retrieve_metadata",
            description = """
                    作用：根据用户自然语言问题通过 pgvector 向量召回与同义词扩展检索候选语义元数据。
                    限制：仅负责元数据检索，不生成DSL，不生成SQL，不执行数据库查询。
                    """)
    public String retrieveMetadata(
            @ToolParam(name = "question", description = "用户原始自然语言问题（用于向量检索）")
            String question,
            AgentSessionContext session) {
        log.info("━━━ [SQL-Agent] retrieve_metadata ━━━");
        String domainCode = session != null ? session.getDomainCode() : null;
        DslCandidate candidate = retrievalTool.retrieve(question, domainCode);
        String contextText = candidateContextTool.buildCandidateContext(candidate);

        if (session != null) {
            session.setCandidate(candidate);
            session.setCandidateContext(contextText);
        }

        String clarificationHint = "";
        if (clarificationService != null) {
            QueryClarificationService.ClarificationResult clarify =
                    clarificationService.analyze(question, candidate);
            if (clarify.needsClarification()) {
                clarificationHint = "\n" + clarify.formatPromptHint();
            }
        }

        return "检索完成。候选元数据如下：\n" + contextText + clarificationHint;
    }

    @Tool(name = "generate_dsl",
            description = """
                    作用：根据用户问题、意图类型和候选元数据生成结构化语义查询 DSL JSON。
                    限制：只负责生成语义DSL，禁止编造候选集中不存在的code。
                    """)
    public String generateDsl(
            @ToolParam(name = "question", description = "用户原始自然语言问题")
            String question,
            @ToolParam(name = "intent",
                    description = "意图类型: METRIC_QUERY / DIMENSION_ANALYSIS / DETAIL_QUERY")
            String intent,
            @ToolParam(name = "candidate_text", required = false,
                    description = "候选元数据文本（可空；为空时优先使用会话中的检索上下文）")
            String candidateText,
            AgentSessionContext session) {
        log.info("━━━ [SQL-Agent] generate_dsl ━━━");
        try {
            IntentResult.IntentType intentType = IntentResult.parseIntentType(intent);
            if (session.getIntent() == null) {
                session.setIntent(intentType.name());
            }

            String context = resolveCandidateText(candidateText, question, session);
            SemanticQueryDSL dsl = dslGenerationTool.generateWithContext(
                    question, intentType, context);
            String dslJson = JSON.toJSONString(dsl);

            session.setDsl(dsl);
            session.setDslJson(dslJson);

            return "DSL生成完成。DSL: " + dslJson;
        } catch (Exception e) {
            return "DSL生成失败: " + e.getMessage()
                    + "。请检查候选元数据后重试 generate_dsl。";
        }
    }

    private String resolveCandidateText(String candidateText,
                                        String question,
                                        AgentSessionContext session) {
        if (candidateText != null && !candidateText.isBlank()) {
            return candidateText;
        }
        if (session.getCandidateContext() != null
                && !session.getCandidateContext().isBlank()) {
            return session.getCandidateContext();
        }
        DslCandidate candidate = session.getCandidate();
        if (candidate == null) {
            candidate = retrievalTool.retrieve(question);
            session.setCandidate(candidate);
        }
        String context = candidateContextTool.buildCandidateContext(candidate);
        session.setCandidateContext(context);
        return context;
    }

    @Tool(name = "validate_dsl",
            description = """
                    作用：验证语义DSL是否符合元数据定义和业务查询规则。
                    限制：只负责DSL验证，不自动修改DSL，不生成SQL。
                    """)
    public String validateDsl(
            @ToolParam(name = "dsl",
                    description = "语义DSL的JSON字符串，格式: {metric,metrics,entity,dimensions,timeDimension,attributes,filters,having,orderBy,limit}")
            String dsl,
            @ToolParam(name = "intent",
                    description = "意图类型: METRIC_QUERY / DIMENSION_ANALYSIS / DETAIL_QUERY")
            String intent,
            AgentSessionContext session) {
        log.info("━━━ [SQL-Agent] validate_dsl ━━━");
        try {
            SemanticQueryDSL semanticDsl = JSON.parseObject(dsl, SemanticQueryDSL.class);
            IntentResult.IntentType intentType = IntentResult.parseIntentType(intent);
            var result = validationTool.validate(semanticDsl, intentType);

            if (result.valid()) {
                session.setDsl(semanticDsl);
                session.setDslJson(dsl);
                return "DSL校验通过。DSL: " + dsl;
            }
            recordBadCase(session, intent, dsl, null, "VALIDATE_DSL_FAILED", String.valueOf(result.errors()));
            return "DSL校验失败，错误: " + result.errors()
                    + "。请调用 generate_dsl 重新生成，或修正后再次 validate_dsl。";
        } catch (Exception e) {
            recordBadCase(session, intent, dsl, null, "VALIDATE_DSL_PARSE_FAILED", e.getMessage());
            return "DSL解析失败: " + e.getMessage() + "。请确保DSL是合法JSON。";
        }
    }

    @Tool(name = "enrich_dsl",
            description = """
                    作用：将业务语义DSL映射为物理表、列、BFS JOIN 路径与系统过滤条件。
                    限制：只负责DSL富化转换，不生成SQL，不执行查询。
                    """)
    public String enrichDsl(
            @ToolParam(name = "dsl", description = "语义DSL的JSON字符串（应与validate_dsl校验通过的DSL一致）")
            String dsl,
            @ToolParam(name = "question", description = "用户原始问题（用于补充检索候选集）")
            String question,
            AgentSessionContext session) {
        log.info("━━━ [SQL-Agent] enrich_dsl ━━━");
        try {
            DslCandidate candidate = session.getCandidate();
            if (candidate == null) {
                candidate = retrievalTool.retrieve(question, session.getDomainCode());
                session.setCandidate(candidate);
            }

            SemanticQueryDSL semanticDsl = JSON.parseObject(dsl, SemanticQueryDSL.class);
            EnrichedQueryDSL enriched = enrichmentTool.enrich(
                    semanticDsl, candidate, session.getUserContext());
            String enrichedJson = JSON.toJSONString(enriched);

            session.setDatasourceCode(enriched.getDatasourceCode());
            session.setEnrichedDsl(enriched);
            session.setEnrichedDslJson(enrichedJson);

            return "DSL富化完成。富化后DSL: " + enrichedJson;
        } catch (Exception e) {
            recordBadCase(session, null, dsl, null, "ENRICH_DSL_FAILED", e.getMessage());
            return "DSL富化失败: " + e.getMessage();
        }
    }

    @Tool(name = "translate_sql",
            description = """
                    作用：将富化后的DSL确定性翻译为参数化SQL及绑定参数列表。
                    限制：只负责SQL翻译，不执行SQL。
                    """)
    public String translateSql(
            @ToolParam(name = "enriched_dsl",
                    description = "富化后DSL的JSON字符串（来自 enrich_dsl 的结果）")
            String enrichedDsl,
            AgentSessionContext session) {
        log.info("━━━ [SQL-Agent] translate_sql ━━━");
        try {
            EnrichedQueryDSL enriched = JSON.parseObject(enrichedDsl, EnrichedQueryDSL.class);
            var translated = translationTool.translate(enriched);
            String sql = translated.sql();
            List<Object> params = translated.parameters();

            session.setSql(sql);
            session.setParams(params);

            return "SQL翻译完成。\nSQL: " + sql + "\n参数: " + JSON.toJSONString(params);
        } catch (Exception e) {
            return "SQL翻译失败: " + e.getMessage();
        }
    }

    @Tool(name = "review_sql",
            description = """
                    作用：通过 PostgreSQL EXPLAIN 预检与 LLM 审查检查 SQL 语法和语义合法性。
                    限制：只负责审查，不执行数据查询。
                    """)
    public String reviewSql(
            @ToolParam(name = "sql", description = "待审查的SQL语句（来自translate_sql的返回结果）")
            String sql,
            @ToolParam(name = "enriched_dsl",
                    description = "富化后DSL的JSON字符串（用于构建schema上下文）")
            String enrichedDsl,
            AgentSessionContext session) {
        log.info("━━━ [SQL-Agent] review_sql ━━━");
        try {
            EnrichedQueryDSL enriched = JSON.parseObject(enrichedDsl, EnrichedQueryDSL.class);
            String datasourceCode = (enriched != null && enriched.getDatasourceCode() != null)
                    ? enriched.getDatasourceCode()
                    : (session != null ? session.getDatasourceCode() : null);
            List<Object> params = session != null ? session.getParams() : null;
            SqlExecuteTool.ExplainResult explain = sqlExecuteTool.explainSql(datasourceCode, sql, params);
            if (!explain.passed()) {
                recordBadCase(session, null, null, sql, "EXPLAIN_FAILED", explain.detail());
                return "SQL EXPLAIN预检未通过: " + explain.detail()
                        + "。请修正DSL后重新调用 translate_sql 与 review_sql。";
            }
            if (session != null) {
                session.setExplainTotalCost(explain.totalCost());
                session.setExplainPlanRows(explain.planRows());
            }

            String schema = translationTool.buildReviewSchema(enriched);
            SqlDialect dialect = dataSourceRouter != null
                    ? dataSourceRouter.resolveDialect(datasourceCode)
                    : null;
            ReviewResult review = reviewTool.reviewSql(sql, schema, dialect);

            if (Boolean.TRUE.equals(review.getResult())) {
                return "SQL审查通过。";
            }
            String reason = review.getReason() != null ? review.getReason() : "未知原因";
            recordBadCase(session, null, null, sql, "REVIEW_FAILED", reason);
            return "SQL审查未通过: " + reason + "。请修正后重新调用 review_sql。";
        } catch (Exception e) {
            return "SQL审查异常: " + e.getMessage();
        }
    }

    @Tool(name = "execute_sql",
            description = """
                    作用：在隔离的只读业务数据源上安全执行参数化 SELECT SQL 并返回结果。
                    限制：仅支持 SELECT 查询操作，禁止任何数据修改。
                    """)
    public String executeSql(
            @ToolParam(name = "sql", description = "要执行的SQL语句（来自translate_sql的返回结果）")
            String sql,
            @ToolParam(name = "params", description = "SQL参数列表（可为null，为null时自动从上下文获取）")
            List<Object> params,
            AgentSessionContext session) {
        log.info("━━━ [SQL-Agent] execute_sql ━━━");
        List<Object> boundParams = new ArrayList<>();
        if (params != null) {
            boundParams.addAll(params);
        } else if (session != null && session.getParams() != null) {
            boundParams.addAll(session.getParams());
        }

        try {
            String datasourceCode = session != null ? session.getDatasourceCode() : null;
            var result = sqlExecuteTool.executeSql(datasourceCode, sql, boundParams);
            if (session != null) {
                session.setQueryResult(result);
            }
            int dbMaxRows = businessDataSourceProperties != null && businessDataSourceProperties.getMaxRows() > 0
                    ? businessDataSourceProperties.getMaxRows()
                    : 500;
            return formatToolResultForLlm(result, llmMaxRows, dbMaxRows);
        } catch (Exception e) {
            recordBadCase(session, null, null, sql, "SQL_EXEC_FAILED", e.getMessage());
            return "SQL执行失败: " + e.getMessage();
        }
    }

    private void recordBadCase(AgentSessionContext session,
                               String intent,
                               String dslJson,
                               String sql,
                               String stage,
                               String reason) {
        if (badCaseService == null || session == null) {
            return;
        }
        badCaseService.recordAsync(
                session.getSessionId(),
                session.getQuestion(),
                intent != null ? intent : session.getIntent(),
                dslJson != null ? dslJson : session.getDslJson(),
                sql != null ? sql : session.getSql(),
                stage,
                reason);
    }

    /**
     * Bounds the rows serialized back to the LLM to prevent wide-table token explosion
     * while surfacing an explicit truncation warning when hitting the safety row cap.
     */
    public static String formatToolResultForLlm(
            List<Map<String, Object>> result, int llmMaxRows, int dbMaxRows) {
        if (result == null || result.isEmpty()) {
            return "SQL执行完成，返回 0 行数据。\n查询结果: []";
        }
        int safeLlmLimit = llmMaxRows > 0 ? llmMaxRows : 30;
        int safeDbLimit = dbMaxRows > 0 ? dbMaxRows : 500;
        boolean sampleTruncated = result.size() > safeLlmLimit;
        boolean hitSafetyCap = result.size() >= safeDbLimit;

        List<Map<String, Object>> sample = sampleTruncated
                ? result.subList(0, safeLlmLimit)
                : result;

        StringBuilder sb = new StringBuilder();
        sb.append("SQL执行完成，返回 ").append(result.size()).append(" 行数据。");
        if (hitSafetyCap) {
            sb.append("\n【注意】本次查询已触达安全返回行数上限（").append(safeDbLimit)
                    .append(" 行），实际满足条件的数据可能更多。请在回答中明确告知用户结果已截断，并建议缩小时间范围、补充筛选条件或改用聚合统计。");
        }
        if (sampleTruncated) {
            sb.append("\n（为控制上下文开销，仅向模型展示前 ").append(safeLlmLimit)
                    .append(" 行样本；前端已直出完整结果表格并支持一键导出 CSV）");
        }
        sb.append("\n查询结果: ").append(JSON.toJSONString(sample));
        return sb.toString();
    }
}
