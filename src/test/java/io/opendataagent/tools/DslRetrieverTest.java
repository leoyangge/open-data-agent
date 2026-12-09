package io.opendataagent.tools;

import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.config.RerankClient;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslSynonym;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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

    @Test
    void hybridRrfRescuesMultiConceptMetricsEnumDimensionsSynonymsAndNamedFilters() {
        String longQuestion = "东厂区白班冲压车间异常工单里，各产线的良率和总停机时长是多少？";
        when(embeddingClient.embed(longQuestion)).thenReturn(new float[]{0.3f, 0.4f});

        // Simulate diluted whole-sentence vector recall that MISSED yield_rate, total_downtime, shift, plant_area, and abnormal_work_order
        when(metaDataService.searchMetricsByVector(any(), anyInt()))
                .thenReturn(List.of("work_order_count", "equipment_count", "m_noise1", "m_noise2", "m_noise3", "m_noise4"));
        when(metaDataService.searchDimensionsByVector(any(), anyInt()))
                .thenReturn(List.of("line_name", "d_noise1"));
        when(metaDataService.searchEntitiesByVector(any(), anyInt())).thenReturn(List.of("work_order"));
        when(metaDataService.searchSynonymRowsByVector(any(), anyInt())).thenReturn(List.of());
        when(metaDataService.searchGoldenCasesByVector(any(), anyInt())).thenReturn(List.of());
        when(metaDataService.searchNamedFiltersByVector(any(), anyInt())).thenReturn(List.of());

        DslMetric yieldRate = namedMetric("yield_rate", "良品率", "work_order");
        DslMetric downtime = namedMetric("total_downtime", "总停机时长", "work_order");
        DslMetric woCount = namedMetric("work_order_count", "工单数量", "work_order");
        DslMetric eqCount = namedMetric("equipment_count", "设备数量", "equipment");
        when(metaDataService.getAllMetrics()).thenReturn(List.of(yieldRate, downtime, woCount, eqCount));

        DslSynonym synYield = new DslSynonym();
        synYield.setSynonymText("良率");
        synYield.setObjectType("METRIC");
        synYield.setObjectCode("yield_rate");
        when(metaDataService.getAllSynonyms()).thenReturn(List.of(synYield));

        DslDimension lineDim = dim("line_name", "产线", "production_line");
        DslDimension shiftDim = dim("shift", "班次", "work_order");
        DslDimension plantDim = dim("plant_area", "厂区", "workshop");
        DslDimension wsDim = dim("workshop_name", "车间", "workshop");
        when(metaDataService.getAllDimensions()).thenReturn(List.of(lineDim, shiftDim, plantDim, wsDim));

        DslDimensionValue dvDay = dimVal("shift", "DAY", "白班", "DAY");
        DslDimensionValue dvEast = dimVal("plant_area", "EAST_PLANT", "东厂区", "EAST_PLANT");
        DslDimensionValue dvStamping = dimVal("workshop_name", "冲压车间", "冲压车间", "冲压车间");
        when(metaDataService.getDimensionValuesByCodes(anyList())).thenReturn(List.of(dvDay, dvEast, dvStamping));

        DslFilter abnormal = new DslFilter();
        abnormal.setFilterCode("abnormal_work_order");
        abnormal.setFilterName("异常工单");
        abnormal.setEntityCode("work_order");
        abnormal.setExpression("work_orders.status = 'DELAYED' OR work_orders.downtime_minutes >= 60");
        when(metaDataService.getAllNamedFilters()).thenReturn(List.of(abnormal));
        when(metaDataService.getAllGoldenCases()).thenReturn(List.of());

        when(metaDataService.getMetricsByCodes(anyList()))
                .thenReturn(List.of(woCount, eqCount, yieldRate, downtime));
        when(metaDataService.getDimensionsByCodes(anyList()))
                .thenReturn(List.of(lineDim, shiftDim, plantDim, wsDim));
        when(metaDataService.getAllEntities()).thenReturn(List.of(
                entity("work_order", "manufacturing"),
                entity("production_line", "manufacturing"),
                entity("workshop", "manufacturing")));
        when(metaDataService.getAllRelations()).thenReturn(List.of());
        when(metaDataService.getEntitiesByCodes(anyList())).thenReturn(List.of(entity("work_order", "manufacturing")));
        when(metaDataService.getSystemFilters(any())).thenReturn(List.of());
        when(metaDataService.getRowPermissionFilters(any())).thenReturn(List.of());
        when(metaDataService.getAttributesByEntityCode(any())).thenReturn(List.of());
        when(rerankClient.isEnabled()).thenReturn(false);

        DslRetriever retriever = new DslRetriever(metaDataService, embeddingClient, rerankClient);
        DslCandidate candidate = retriever.retrieve(longQuestion, "manufacturing");

        List<String> metricCodes = candidate.getMetrics().stream().map(DslMetric::getMetricCode).toList();
        List<String> dimCodes = candidate.getDimensions().stream().map(DslDimension::getDimensionCode).toList();

        // Explicitly mentioned "总停机时长" & synonym "良率" MUST outrank work_order_count even though question ends with "是多少"
        assertTrue(metricCodes.contains("yield_rate"), "Missing yield_rate: " + metricCodes);
        assertTrue(metricCodes.contains("total_downtime"), "Missing total_downtime: " + metricCodes);
        assertTrue(metricCodes.indexOf("total_downtime") < metricCodes.indexOf("work_order_count"),
                "total_downtime should rank ahead of work_order_count for '是多少' question: " + metricCodes);

        // Enum value hits ("白班", "东厂区", "冲压车间") MUST rescue their dimensions into topK
        assertTrue(dimCodes.contains("shift"), "Missing shift rescued by 白班: " + dimCodes);
        assertTrue(dimCodes.contains("plant_area"), "Missing plant_area rescued by 东厂区: " + dimCodes);
        assertTrue(dimCodes.contains("workshop_name"), "Missing workshop_name rescued by 冲压车间: " + dimCodes);
        assertEquals(1, candidate.getNamedFilters().size());
        assertEquals("abnormal_work_order", candidate.getNamedFilters().get(0).getFilterCode());
    }

    @Test
    void cachesLexicalAndEnumIndexByCacheVersionAndRebuildsOnVersionBump() {
        when(embeddingClient.embed(any())).thenThrow(new RuntimeException("offline"));
        when(rerankClient.isEnabled()).thenReturn(false);

        DslEntity order = entity("order", "commerce");
        DslMetric gmv = namedMetric("gmv", "成交额", "order");
        DslDimension region = dim("region", "地区", "order");
        DslDimensionValue dvEast = dimVal("region", "EAST", "华东", "EAST");

        when(metaDataService.getCacheVersion()).thenReturn(1L);
        when(metaDataService.getAllEntities()).thenReturn(List.of(order));
        when(metaDataService.getAllSynonyms()).thenReturn(List.of());
        when(metaDataService.getAllMetrics()).thenReturn(List.of(gmv));
        when(metaDataService.getAllDimensions()).thenReturn(List.of(region));
        when(metaDataService.getDimensionValuesByCodes(anyList())).thenReturn(List.of(dvEast));
        when(metaDataService.getAllNamedFilters()).thenReturn(List.of());
        when(metaDataService.getAllGoldenCases()).thenReturn(List.of());
        when(metaDataService.getMetricsByCodes(anyList())).thenReturn(List.of(gmv));
        when(metaDataService.getDimensionsByCodes(anyList())).thenReturn(List.of(region));
        when(metaDataService.getAllRelations()).thenReturn(List.of());
        when(metaDataService.getEntitiesByCodes(anyList())).thenReturn(List.of(order));
        when(metaDataService.getSystemFilters("order")).thenReturn(List.of());
        when(metaDataService.getRowPermissionFilters("order")).thenReturn(List.of());
        when(metaDataService.getAttributesByEntityCode("order")).thenReturn(List.of());

        DslRetriever retriever = new DslRetriever(metaDataService, embeddingClient, rerankClient);

        // Two distinct questions at cacheVersion=1 should build the lexical index ONLY ONCE
        DslCandidate c1 = retriever.retrieve("华东成交额是多少");
        DslCandidate c2 = retriever.retrieve("按地区看成交额");
        assertEquals("gmv", c1.getMetrics().get(0).getMetricCode());
        assertEquals("region", c2.getDimensions().get(0).getDimensionCode());
        verify(metaDataService, times(1)).getAllMetrics();
        verify(metaDataService, times(1)).getAllDimensions();
        verify(metaDataService, times(1)).getAllSynonyms();
        verify(metaDataService, times(1)).getAllEntities();

        // Bumping cacheVersion to 2 invalidates and rebuilds the lexical index
        when(metaDataService.getCacheVersion()).thenReturn(2L);
        retriever.retrieve("华东地区成交额汇总");
        verify(metaDataService, times(2)).getAllMetrics();
        verify(metaDataService, times(2)).getAllDimensions();
    }

    private static DslMetric metric(String code, String entityCode) {
        return namedMetric(code, code, entityCode);
    }

    private static DslMetric namedMetric(String code, String name, String entityCode) {
        DslMetric m = new DslMetric();
        m.setMetricCode(code);
        m.setMetricName(name);
        m.setEntityCode(entityCode);
        return m;
    }

    private static DslDimension dim(String code, String name, String entityCode) {
        DslDimension d = new DslDimension();
        d.setDimensionCode(code);
        d.setDimensionName(name);
        d.setEntityCode(entityCode);
        return d;
    }

    private static DslDimensionValue dimVal(String dimCode, String code, String name, String phys) {
        DslDimensionValue dv = new DslDimensionValue();
        dv.setDimensionCode(dimCode);
        dv.setValueCode(code);
        dv.setValueName(name);
        dv.setPhysicalValue(phys);
        return dv;
    }

    private static DslEntity entity(String code, String domain) {
        DslEntity e = new DslEntity();
        e.setEntityCode(code);
        e.setEntityName(code);
        e.setDomainCode(domain);
        return e;
    }
}
