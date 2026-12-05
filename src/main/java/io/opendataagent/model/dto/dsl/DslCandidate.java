package io.opendataagent.model.dto.dsl;

import lombok.Data;
import io.opendataagent.model.entity.dsl.*;

import java.util.List;

@Data
public class DslCandidate {
    private List<DslMetric> metrics;
    private List<DslEntity> entities;
    private List<DslDimension> dimensions;
    private List<DslDimensionValue> dimensionValues;
    private List<DslSynonym> synonyms;
    private List<DslRelation> relations;
    private List<DslFilter> systemFilters;
    private List<DslFilter> namedFilters;
    private List<DslFilter> rowPermissionFilters;
    private List<DslAttribute> attributes;
    private List<DslGoldenCase> goldenCases;
}
