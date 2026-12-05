package io.opendataagent.tools;

import io.opendataagent.config.BusinessDataSourceRouter;
import lombok.extern.slf4j.Slf4j;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.semantic.translator.DslTranslator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 多 Agent 工具：SQL 翻译（EnrichedQueryDSL → 参数化 SQL，支持按 datasourceCode 动态切换 PG / MySQL 方言）。
 */
@Slf4j
@Component
public class TranslationTool {

    private final DslTranslator defaultTranslator;
    private final BusinessDataSourceRouter dataSourceRouter;

    public TranslationTool(DslTranslator defaultTranslator) {
        this(defaultTranslator, null);
    }

    @Autowired
    public TranslationTool(DslTranslator defaultTranslator,
                           BusinessDataSourceRouter dataSourceRouter) {
        this.defaultTranslator = defaultTranslator;
        this.dataSourceRouter = dataSourceRouter;
    }

    /**
     * 将富化后的 DSL 翻译为参数化 SQL（根据 datasourceCode 自动匹配对应方言翻译器）。
     */
    public DslTranslator.TranslatedSql translate(EnrichedQueryDSL enrichedDSL) {
        log.info("━━━ [Multi-Agent] TranslationTool 启动 ━━━");
        DslTranslator translator = (dataSourceRouter != null && enrichedDSL != null)
                ? dataSourceRouter.resolveTranslator(enrichedDSL.getDatasourceCode())
                : defaultTranslator;
        DslTranslator.TranslatedSql translated = translator.translate(enrichedDSL);
        log.info("━━━ [Multi-Agent] TranslationTool 完成: dialect={}, sql={}, params={} ━━━",
                translator.getDialect().getValue(), translated.sql(), translated.parameters());
        return translated;
    }

    /**
     * 构建 SQL 审查所需的 schema 摘要。
     *
     * @param dsl 富化后 DSL
     * @return schema 摘要文本
     */
    public String buildReviewSchema(EnrichedQueryDSL dsl) {
        return formatReviewSchema(dsl);
    }

    /**
     * 统一格式化 SQL 审查所需的 Schema 与子句摘要（供各管线共用）。
     *
     * @param dsl 富化后 DSL
     * @return 摘要文本
     */
    public static String formatReviewSchema(EnrichedQueryDSL dsl) {
        if (dsl == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("主表: ").append(dsl.getMainPhysicalTable()).append("\n");
        if (dsl.getTimeBucket() != null) {
            sb.append("时间分组: ")
                    .append(dsl.getTimeBucket().getPhysicalColumn())
                    .append(" (granularity=").append(dsl.getTimeBucket().getGranularity())
                    .append(", AS ").append(dsl.getTimeBucket().getAlias()).append(")\n");
        }
        if (dsl.getSelectColumns() != null) {
            sb.append("SELECT列:\n");
            dsl.getSelectColumns().forEach(c ->
                    sb.append("- ").append(c.getExpression())
                            .append(" AS ").append(c.getAlias()).append("\n"));
        }
        if (dsl.getJoins() != null && !dsl.getJoins().isEmpty()) {
            sb.append("JOIN:\n");
            dsl.getJoins().forEach(j ->
                    sb.append("- ").append(j.getJoinType()).append(" ")
                            .append(j.getPhysicalTable()).append(" ON ")
                            .append(j.getOnCondition()).append("\n"));
        }
        if (dsl.getWhereConditions() != null && !dsl.getWhereConditions().isEmpty()) {
            sb.append("WHERE:\n");
            dsl.getWhereConditions().forEach(w ->
                    sb.append("- ").append(w.getExpression()).append("\n"));
        }
        if (dsl.getGroupBy() != null && !dsl.getGroupBy().isEmpty()) {
            sb.append("GROUP BY: ").append(String.join(", ", dsl.getGroupBy())).append("\n");
        }
        if (dsl.getHavingConditions() != null && !dsl.getHavingConditions().isEmpty()) {
            sb.append("HAVING:\n");
            dsl.getHavingConditions().forEach(h ->
                    sb.append("- ").append(h.getExpression()).append("\n"));
        }
        if (dsl.getOrderBy() != null && !dsl.getOrderBy().isEmpty()) {
            sb.append("ORDER BY:\n");
            dsl.getOrderBy().forEach(o ->
                    sb.append("- ").append(o.getExpression())
                            .append(" ").append(o.getDirection()).append("\n"));
        }
        if (dsl.getLimit() != null) {
            sb.append("LIMIT: ").append(dsl.getLimit()).append("\n");
        }
        return sb.toString();
    }

    /**
     * 获取翻译后的 SQL 文本（用于传递给审查 Agent 和执行工具）。
     *
     * @param translated 翻译结果
     * @return SQL 字符串
     */
    public String extractSql(DslTranslator.TranslatedSql translated) {
        return translated.sql();
    }

    /**
     * 获取翻译后的参数列表（用于传递给执行工具）。
     *
     * @param translated 翻译结果
     * @return 参数列表
     */
    public List<Object> extractParams(DslTranslator.TranslatedSql translated) {
        return translated.parameters();
    }
}
