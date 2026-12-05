package io.opendataagent.semantic.metadata;

import lombok.RequiredArgsConstructor;
import io.opendataagent.mapper.dsl.*;
import io.opendataagent.model.entity.dsl.*;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;

@Service
@RequiredArgsConstructor
public class DslMetaDataServiceImpl implements IDslMetaDataService {

    private final DslDataSourceMapper dslDataSourceMapper;
    private final DslEntityMapper dslEntityMapper;
    private final DslAttributeMapper dslAttributeMapper;
    private final DslRelationMapper dslRelationMapper;
    private final DslMetricMapper dslMetricMapper;
    private final DslDimensionMapper dslDimensionMapper;
    private final DslDimensionValueMapper dslDimensionValueMapper;
    private final DslMetricDimensionMapper dslMetricDimensionMapper;
    private final DslFilterMapper dslFilterMapper;
    private final DslSynonymMapper dslSynonymMapper;
    private final DslGoldenCaseMapper dslGoldenCaseMapper;

    @Override
    public List<DslDataSource> getAllEnabledDataSources() {
        return dslDataSourceMapper.selectAllEnabled();
    }

    @Override
    public DslDataSource getDataSourceByCode(String datasourceCode) {
        if (datasourceCode == null || datasourceCode.isBlank()) {
            return null;
        }
        return dslDataSourceMapper.selectByCode(datasourceCode.trim());
    }

    @Override
    public DslEntity getEntityByCode(String entityCode) {
        return dslEntityMapper.selectByEntityCode(entityCode);
    }

    @Override
    public List<DslEntity> getEntitiesByCodes(List<String> c) {
        return c == null || c.isEmpty() ? Collections.emptyList() : dslEntityMapper.selectByEntityCodes(c);
    }

    @Override
    public List<DslEntity> getAllEntities() {
        return dslEntityMapper.selectAll();
    }

    @Override
    public List<DslAttribute> getAttributesByEntityCode(String entityCode) {
        return dslAttributeMapper.selectByEntityCode(entityCode);
    }

    @Override
    public List<DslRelation> getAllRelations() {
        return dslRelationMapper.selectAll();
    }

    @Override
    public DslMetric getMetricByCode(String metricCode) {
        return dslMetricMapper.selectByMetricCode(metricCode);
    }

    @Override
    public List<DslMetric> getMetricsByCodes(List<String> c) {
        return c == null || c.isEmpty() ? Collections.emptyList() : dslMetricMapper.selectByMetricCodes(c);
    }

    @Override
    public List<DslMetric> getAllMetrics() {
        return dslMetricMapper.selectAll();
    }

    @Override
    public DslDimension getDimensionByCode(String dimensionCode) {
        return dslDimensionMapper.selectByDimensionCode(dimensionCode);
    }

    @Override
    public List<DslDimension> getDimensionsByCodes(List<String> c) {
        return c == null || c.isEmpty() ? Collections.emptyList() : dslDimensionMapper.selectByDimensionCodes(c);
    }

    @Override
    public List<DslDimension> getAllDimensions() {
        return dslDimensionMapper.selectAll();
    }

    @Override
    public List<DslDimensionValue> getDimensionValuesByCodes(List<String> c) {
        return c == null || c.isEmpty() ? Collections.emptyList() : dslDimensionValueMapper.selectByDimensionCodes(c);
    }

    @Override
    public DslMetricDimension getMetricDimension(String m, String d) {
        return dslMetricDimensionMapper.selectByMetricAndDimension(m, d);
    }

    @Override
    public List<DslMetricDimension> getMetricDimensionsByMetricCode(String metricCode) {
        return metricCode == null || metricCode.isBlank()
                ? Collections.emptyList()
                : dslMetricDimensionMapper.selectByMetricCode(metricCode);
    }

    @Override
    public List<DslFilter> getSystemFilters(String entityCode) {
        return dslFilterMapper.selectSystemFiltersByEntityCode(entityCode);
    }

    @Override
    public List<DslFilter> getRowPermissionFilters(String entityCode) {
        return dslFilterMapper.selectRowPermissionFiltersByEntityCode(entityCode);
    }

    @Override
    public List<DslFilter> getAllNamedFilters() {
        return dslFilterMapper.selectAllNamedFilters();
    }

    @Override
    public DslFilter getFilterByCode(String filterCode) {
        if (filterCode == null || filterCode.isBlank()) {
            return null;
        }
        return dslFilterMapper.selectByFilterCode(filterCode.trim());
    }

    @Override
    public List<DslFilter> searchNamedFiltersByVector(String vectorStr, int limit) {
        return dslFilterMapper.selectNamedFiltersByVector(vectorStr, limit);
    }

    @Override
    public List<DslSynonym> getAllSynonyms() {
        return dslSynonymMapper.selectAll();
    }

    @Override
    public List<DslSynonym> getSynonymsByText(String text) {
        return dslSynonymMapper.selectBySynonymText(text);
    }

    @Override
    public List<String> searchEntitiesByVector(String v, int l) {
        return dslEntityMapper.selectVectorSearch(v, l);
    }

    @Override
    public List<String> searchMetricsByVector(String v, int l) {
        return dslMetricMapper.selectVectorSearch(v, l);
    }

    @Override
    public List<String> searchDimensionsByVector(String v, int l) {
        return dslDimensionMapper.selectVectorSearch(v, l);
    }

    @Override
    public List<String> searchSynonymsByVector(String v, int l) {
        return dslSynonymMapper.selectVectorSearch(v, l);
    }

    @Override
    public List<DslSynonym> searchSynonymRowsByVector(String v, int l) {
        return dslSynonymMapper.selectVectorSearchRows(v, l);
    }

    @Override
    public List<DslGoldenCase> getAllGoldenCases() {
        return dslGoldenCaseMapper.selectAll();
    }

    @Override
    public List<DslGoldenCase> searchGoldenCasesByVector(String v, int l) {
        return dslGoldenCaseMapper.selectVectorSearchRows(v, l);
    }
}
