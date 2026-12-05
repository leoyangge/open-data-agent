package io.opendataagent.tools;

import io.opendataagent.model.dto.dsl.DslCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 多 Agent 工具：语义检索（向量召回 + 同义词扩展 + Rerank）。
 * <p>
 * 对应原 Workflow Stage 2，封装 {@link DslRetriever} 的确定性逻辑。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetrievalTool {

    private final DslRetriever dslRetriever;

    /**
     * 执行语义检索，返回候选元数据。
     *
     * @param question 用户自然语言问题
     * @return 候选元数据 JSON（包含 metrics / dimensions / entities / dimensionValues / synonyms）
     */
    public DslCandidate retrieve(String question) {
        return retrieve(question, null);
    }

    public DslCandidate retrieve(String question, String domainCode) {
        log.info("━━━ [Multi-Agent] RetrievalTool 启动 (domain={}) ━━━", domainCode);
        DslCandidate candidate = dslRetriever.retrieve(question, domainCode);
        log.info("━━━ [Multi-Agent] RetrievalTool 完成: metrics={}, dimensions={}, entities={}, namedFilters={} ━━━",
                candidate.getMetrics() != null ? candidate.getMetrics().size() : 0,
                candidate.getDimensions() != null ? candidate.getDimensions().size() : 0,
                candidate.getEntities() != null ? candidate.getEntities().size() : 0,
                candidate.getNamedFilters() != null ? candidate.getNamedFilters().size() : 0);
        return candidate;
    }
}
