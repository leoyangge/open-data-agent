package io.opendataagent.tools;

import io.opendataagent.semantic.enricher.SemanticDslEnricher;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 多 Agent 工具：DSL 富化（语义 code → 物理表/列 + BFS JOIN 路径求解 + 命名规则 + 行级权限）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EnrichmentTool {

    private final SemanticDslEnricher dslEnricher;

    public EnrichedQueryDSL enrich(SemanticQueryDSL semanticDSL, DslCandidate candidate) {
        return enrich(semanticDSL, candidate, Map.of());
    }

    public EnrichedQueryDSL enrich(SemanticQueryDSL semanticDSL,
                                   DslCandidate candidate,
                                   Map<String, String> userContext) {
        log.info("━━━ [Multi-Agent] EnrichmentTool 启动 ━━━");
        EnrichedQueryDSL enriched = dslEnricher.enrich(semanticDSL, candidate, userContext);
        log.info("━━━ [Multi-Agent] EnrichmentTool 完成: datasource={}, table={}, selectCols={}, joins={}, wheres={} ━━━",
                enriched.getDatasourceCode(),
                enriched.getMainPhysicalTable(),
                enriched.getSelectColumns() != null ? enriched.getSelectColumns().size() : 0,
                enriched.getJoins() != null ? enriched.getJoins().size() : 0,
                enriched.getWhereConditions() != null ? enriched.getWhereConditions().size() : 0);
        return enriched;
    }
}
