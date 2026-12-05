package io.opendataagent.tools;

import io.opendataagent.model.dto.dsl.DslCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 多 Agent 工具：候选元数据上下文构建。
 * <p>
 * 将 DslCandidate 转为 LLM 可理解的文本上下文，供 DSL 生成 Agent 使用。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CandidateContextTool {

    /**
     * 将候选元数据构建为 LLM 可读的上下文文本。
     *
     * @param candidate 检索候选集
     * @return 上下文文本
     */
    public String buildCandidateContext(DslCandidate candidate) {
        StringBuilder context = new StringBuilder();
        context.append("可用指标:\n");
        if (candidate.getMetrics() != null) {
            candidate.getMetrics().forEach(m -> context.append("- ").append(m.getMetricCode())
                    .append("(").append(m.getMetricName()).append(")")
                    .append(" [entity=").append(m.getEntityCode()).append("]: ")
                    .append(m.getDescription()).append("\n"));
        }
        context.append("\n可用维度:\n");
        if (candidate.getDimensions() != null) {
            candidate.getDimensions().forEach(d -> context.append("- ").append(d.getDimensionCode())
                    .append("(").append(d.getDimensionName()).append(")")
                    .append(" [entity=").append(d.getEntityCode()).append("]: ")
                    .append(d.getDescription()).append("\n"));
        }
        context.append("\n可用实体:\n");
        if (candidate.getEntities() != null) {
            candidate.getEntities().forEach(e -> {
                context.append("- ").append(e.getEntityCode())
                        .append("(").append(e.getEntityName()).append(")");
                if (e.getDefaultTimeColumn() != null && !e.getDefaultTimeColumn().isBlank()) {
                    context.append(" [defaultTime=").append(e.getDefaultTimeColumn()).append("]");
                }
                if (e.getDatasourceCode() != null && !e.getDatasourceCode().isBlank()
                        && !"default".equalsIgnoreCase(e.getDatasourceCode())) {
                    context.append(" [datasource=").append(e.getDatasourceCode()).append("]");
                }
                context.append("\n");
            });
        }
        context.append("\n维度值:\n");
        if (candidate.getDimensionValues() != null) {
            candidate.getDimensionValues().forEach(v -> context.append("- ")
                    .append(v.getDimensionCode()).append(".")
                    .append(v.getValueCode()).append(" = ")
                    .append(v.getValueName()).append("\n"));
        }
        context.append("\n同义词提示:\n");
        if (candidate.getSynonyms() != null) {
            candidate.getSynonyms().forEach(s -> context.append("- ")
                    .append(s.getSynonymText())
                    .append(" → ").append(s.getObjectType())
                    .append(":").append(s.getObjectCode())
                    .append("(").append(s.getStandardName()).append(")\n"));
        }
        context.append("\n可用属性（供明细查询 / 属性过滤 / 排序使用）:\n");
        if (candidate.getAttributes() != null) {
            candidate.getAttributes().stream()
                    .filter(a -> a != null && !Boolean.FALSE.equals(a.getIsQueryable()))
                    .forEach(a -> context.append("- ")
                            .append(a.getEntityCode()).append(".")
                            .append(a.getAttributeCode())
                            .append("(").append(a.getAttributeName())
                            .append(", ").append(a.getDataType()).append(")\n"));
        }
        if (candidate.getNamedFilters() != null && !candidate.getNamedFilters().isEmpty()) {
            context.append("\n可用命名业务过滤规则（可在 presetFilters 中直接引用 filter_code）:\n");
            candidate.getNamedFilters().forEach(f -> {
                if (f != null && f.getFilterCode() != null) {
                    context.append("- ").append(f.getFilterCode())
                            .append("(").append(f.getFilterName()).append(")")
                            .append(" [entity=").append(f.getEntityCode()).append("]: ")
                            .append(f.getDescription()).append("\n");
                }
            });
        }
        if (candidate.getGoldenCases() != null && !candidate.getGoldenCases().isEmpty()) {
            context.append("\n参考范例（Golden Case，仅作结构与口径参考，需按当前问题调整过滤/排序条件）:\n");
            candidate.getGoldenCases().forEach(gc -> {
                if (gc != null && gc.getQuestion() != null && gc.getDslJson() != null) {
                    context.append("- 问「").append(gc.getQuestion()).append("」");
                    if (gc.getIntent() != null && !gc.getIntent().isBlank()) {
                        context.append(" [").append(gc.getIntent()).append("]");
                    }
                    context.append(" → ").append(gc.getDslJson()).append("\n");
                }
            });
        }
        return context.toString();
    }

    /**
     * 从候选集中提取所有实体编码。
     *
     * @param candidate 检索候选集
     * @return 实体编码列表
     */
    public List<String> extractEntityCodes(DslCandidate candidate) {
        if (candidate.getEntities() == null) {
            return List.of();
        }
        return candidate.getEntities().stream()
                .map(e -> e.getEntityCode())
                .toList();
    }
}
