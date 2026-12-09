package io.opendataagent.semantic.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Declarative YAML Semantic Model ("Semantic Model as Code") schema and API DTOs.
 */
public final class SemanticModelYamlModels {

    public static final String SCHEMA_VERSION = "1.0";
    public static final String DEFAULT_DOMAIN = "default";
    public static final String DEFAULT_DATASOURCE = "default";

    private SemanticModelYamlModels() {
    }

    @Data
    public static class SemanticModelDocument {
        private String version = SCHEMA_VERSION;
        private String domain = DEFAULT_DOMAIN;
        private List<DataSourceSpec> datasources = new ArrayList<>();
        private List<EntitySpec> entities = new ArrayList<>();
        private List<AttributeSpec> attributes = new ArrayList<>();
        private List<RelationSpec> relations = new ArrayList<>();
        private List<MetricSpec> metrics = new ArrayList<>();
        private List<DimensionSpec> dimensions = new ArrayList<>();
        private List<DimensionValueSpec> dimensionValues = new ArrayList<>();
        private List<MetricDimensionSpec> metricDimensions = new ArrayList<>();
        private List<FilterSpec> filters = new ArrayList<>();
        private List<SynonymSpec> synonyms = new ArrayList<>();
        private List<GoldenCaseSpec> goldenCases = new ArrayList<>();
    }

    @Data
    public static class DataSourceSpec {
        private String code;
        private String name;
        private String dialect = "postgresql";
        private String jdbcUrl;
        private String username;
        /** Always exported as an env placeholder (e.g. ${DATASOURCE_MES_PASSWORD}), never plaintext. */
        private String password;
        private String driverClassName;
        private Boolean readOnly = Boolean.TRUE;
        private Integer maxPoolSize = 10;
        private Integer statementTimeoutMs = 10000;
        private Integer maxRows = 500;
        private String description;
        private Boolean enabled = Boolean.TRUE;
    }

    @Data
    public static class EntitySpec {
        private String code;
        private String name;
        private String type = "ENTITY";
        private String datasource = DEFAULT_DATASOURCE;
        private String domain;
        private String physicalTable;
        private String primaryKey;
        private String defaultTimeColumn;
        private String description;
    }

    @Data
    public static class AttributeSpec {
        private String entityCode;
        private String code;
        private String name;
        private String physicalColumn;
        private String dataType;
        private String type = "ATTRIBUTE";
        private Boolean queryable = Boolean.TRUE;
        private Boolean aggregatable = Boolean.FALSE;
        private String description;
    }

    @Data
    public static class RelationSpec {
        private String code;
        private String sourceEntity;
        private String targetEntity;
        private String relationType;
        private String joinType = "LEFT JOIN";
        private String joinCondition;
        private String tableAlias;
        private Integer priority = 0;
        private String description;
    }

    @Data
    public static class MetricSpec {
        private String code;
        private String name;
        private String type = "STATISTICS";
        private String entityCode;
        private String aggregationType;
        private String expression;
        private String filterExpression;
        private List<String> dependentEntities = new ArrayList<>();
        private String unit;
        private Integer precisionValue;
        private String resultType = "NUMBER";
        private String polarity = "POSITIVE";
        private String numeratorExpression;
        private String denominatorExpression;
        private String description;
    }

    @Data
    public static class DimensionSpec {
        private String code;
        private String name;
        private String entityCode;
        private String attributeCode;
        private String type = "ATTRIBUTE";
        private String physicalColumn;
        private Boolean queryable = Boolean.TRUE;
        private String description;
    }

    @Data
    public static class DimensionValueSpec {
        private String dimensionCode;
        private String valueCode;
        private String valueName;
        private String physicalValue;
        private String description;
    }

    @Data
    public static class MetricDimensionSpec {
        private String metricCode;
        private String dimensionCode;
        private String relationType = "GROUP";
        private Boolean required = Boolean.FALSE;
        private String description;
    }

    @Data
    public static class FilterSpec {
        private String code;
        private String name;
        private String entityCode;
        private String attributeCode;
        private String operatorType;
        private String scope = "NAMED";
        private String expression;
        private Boolean system;
        private String description;
    }

    @Data
    public static class SynonymSpec {
        private String synonymText;
        private String objectType;
        private String objectCode;
        private String standardName;
        private String description;
    }

    @Data
    public static class GoldenCaseSpec {
        private String code;
        private String question;
        private String intent;
        private String dslJson;
        private String description;
        private String source = "YAML";
    }

    @Data
    public static class YamlValidateRequest {
        private String yaml;
    }

    @Data
    public static class YamlApplyRequest {
        private String yaml;
        private boolean reindex = false;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class YamlValidationResult {
        private boolean valid;
        private List<String> errors = new ArrayList<>();
        private List<String> warnings = new ArrayList<>();
        private Map<String, Integer> counts = new LinkedHashMap<>();
    }

    @Data
    public static class YamlApplyResult {
        private boolean ok;
        private String version;
        private String domain;
        private Map<String, Integer> upserted = new LinkedHashMap<>();
        private int totalUpserted;
        private List<String> warnings = new ArrayList<>();
        private boolean reindexed;
        private Map<String, Integer> reindexCounts = new LinkedHashMap<>();
    }
}
