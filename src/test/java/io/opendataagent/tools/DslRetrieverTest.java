package io.opendataagent.tools;

import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.config.RerankClient;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DslRetrieverTest {

    @Mock
    private IDslMetaDataService metaDataService;
    @Mock
    private EmbeddingClient embeddingClient;
    @Mock
    private RerankClient rerankClient;

    @Test
    void preservesVectorRankOrderAcrossSqlInQueryBeforeTopKTruncation() {
        when(embeddingClient.embed("按天对比总产量和已完工产量")).thenReturn(new float[]{0.1f, 0.2f});
        // Vector search ranked completed_output #1 and total_output #2, ahead of 5 other metrics
        when(metaDataService.searchMetricsByVector(any(), anyInt())).thenReturn(List.of(
                "completed_output", "total_output", "m3", "m4", "m5", "m6", "m7"));
        when(metaDataService.searchDimensionsByVector(any(), anyInt())).thenReturn(List.of());
        when(metaDataService.searchEntitiesByVector(any(), anyInt())).thenReturn(List.of());
        when(metaDataService.searchSynonymRowsByVector(any(), anyInt())).thenReturn(List.of());
        when(metaDataService.searchGoldenCasesByVector(any(), anyInt())).thenReturn(List.of());
        when(metaDataService.searchNamedFiltersByVector(any(), anyInt())).thenReturn(List.of());
        when(metaDataService.getAllGoldenCases()).thenReturn(List.of());
        when(metaDataService.getAllNamedFilters()).thenReturn(List.of());

        // Simulate PostgreSQL IN(...) returning rows in PK order with completed_output LAST!
        when(metaDataService.getMetricsByCodes(anyList())).thenReturn(List.of(
                metric("m3", "work_order"),
                metric("m4", "work_order"),
                metric("m5", "work_order"),
                metric("m6", "work_order"),
                metric("m7", "work_order"),
                metric("total_output", "work_order"),
                metric("completed_output", "work_order")
        ));
        when(metaDataService.getDimensionsByCodes(anyList())).thenReturn(List.of());
        when(metaDataService.getAllRelations()).thenReturn(List.of());
        when(metaDataService.getEntitiesByCodes(anyList())).thenReturn(List.of(entity("work_order", "manufacturing")));
        when(metaDataService.getSystemFilters("work_order")).thenReturn(List.of());
        when(metaDataService.getRowPermissionFilters("work_order")).thenReturn(List.of());
        when(metaDataService.getAttributesByEntityCode("work_order")).thenReturn(List.of());
        when(metaDataService.getDimensionValuesByCodes(anyList())).thenReturn(List.of());
        when(rerankClient.isEnabled()).thenReturn(false);

        DslRetriever retriever = new DslRetriever(metaDataService, embeddingClient, rerankClient);
        DslCandidate candidate = retriever.retrieve("按天对比总产量和已完工产量");

        List<String> topCodes = candidate.getMetrics().stream().map(DslMetric::getMetricCode).toList();
        assertEquals(5, topCodes.size());
        assertEquals("completed_output", topCodes.get(0));
        assertEquals("total_output", topCodes.get(1));
    }

    @Test
    void scopesRecallByDomainCodeAndRecallsNamedFiltersAndGoldenCasesInFallbackMode() {
        when(embeddingClient.embed(any())).thenThrow(new RuntimeException("offline"));

        DslEntity mfgEntity = entity("work_order", "manufacturing");
        DslEntity hrEntity = entity("employee", "hr");
        when(metaDataService.getAllEntities()).thenReturn(List.of(mfgEntity, hrEntity));
        when(metaDataService.getAllSynonyms()).thenReturn(List.of());
        when(metaDataService.getAllMetrics()).thenReturn(List.of(
                metric("work_order_count", "work_order"),
                metric("employee_count", "employee")
        ));
        when(metaDataService.getAllDimensions()).thenReturn(List.of());

        DslFilter abnormal = new DslFilter();
        abnormal.setFilterCode("abnormal_work_order");
        abnormal.setFilterName("异常工单");
        abnormal.setEntityCode("work_order");
        abnormal.setExpression("work_orders.status = 'DELAYED'");
        when(metaDataService.getAllNamedFilters()).thenReturn(List.of(abnormal));

        DslGoldenCase gc = new DslGoldenCase();
        gc.setQuestion("异常工单有多少单？");
        gc.setDslJson("{\"metric\":\"work_order_count\",\"entity\":\"work_order\",\"presetFilters\":[\"abnormal_work_order\"]}");
        when(metaDataService.getAllGoldenCases()).thenReturn(List.of(gc));

        when(metaDataService.getMetricsByCodes(anyList())).thenReturn(List.of(
                metric("work_order_count", "work_order"),
                metric("employee_count", "employee")
        ));
        when(metaDataService.getDimensionsByCodes(anyList())).thenReturn(List.of());
        when(metaDataService.getAllRelations()).thenReturn(List.of());
        when(metaDataService.getEntitiesByCodes(anyList())).thenReturn(List.of(mfgEntity));
        when(metaDataService.getSystemFilters("work_order")).thenReturn(List.of());
        when(metaDataService.getRowPermissionFilters("work_order")).thenReturn(List.of());
        when(metaDataService.getAttributesByEntityCode("work_order")).thenReturn(List.of());
        when(metaDataService.getDimensionValuesByCodes(anyList())).thenReturn(List.of());
        when(rerankClient.isEnabled()).thenReturn(false);

        DslRetriever retriever = new DslRetriever(metaDataService, embeddingClient, rerankClient);
        DslCandidate candidate = retriever.retrieve("异常工单有多少单？", "manufacturing");

        assertEquals(1, candidate.getMetrics().size());
        assertEquals("work_order_count", candidate.getMetrics().get(0).getMetricCode());
        assertEquals(1, candidate.getNamedFilters().size());
        assertEquals("abnormal_work_order", candidate.getNamedFilters().get(0).getFilterCode());
        assertTrue(candidate.getGoldenCases().size() == 1);
    }

    private static DslMetric metric(String code, String entityCode) {
        DslMetric m = new DslMetric();
        m.setMetricCode(code);
        m.setMetricName(code);
        m.setEntityCode(entityCode);
        return m;
    }

    private static DslEntity entity(String code, String domain) {
        DslEntity e = new DslEntity();
        e.setEntityCode(code);
        e.setEntityName(code);
        e.setDomainCode(domain);
        return e;
    }
}
