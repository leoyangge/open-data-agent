package io.opendataagent.semantic.bootstrap;

import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslRelation;
import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Request, draft, and apply-result DTOs for PostgreSQL metadata cold-start auto-modeling (bootstrap).
 */
public final class MetadataBootstrapModels {

    public static final String DEFAULT_DATASOURCE = "default";
    public static final String DEFAULT_SCHEMA = "public";
    public static final String DEFAULT_DOMAIN = "default";
    public static final int DEFAULT_MAX_ENUM_CARDINALITY = 20;
    public static final int MAX_ALLOWED_ENUM_CARDINALITY = 100;

    private MetadataBootstrapModels() {
    }

    @Data
    public static class BootstrapRequest {
        private String datasourceCode = DEFAULT_DATASOURCE;
        private String schemaName = DEFAULT_SCHEMA;
        private String domainCode = DEFAULT_DOMAIN;
        private List<String> includeTables;
        private List<String> excludeTables;
        /** Includes PostgreSQL {@code VIEW} and {@code MATERIALIZED VIEW} alongside base/partitioned tables when true. */
        private boolean includeViews = true;
        private boolean sampleEnumValues = true;
        private int maxEnumCardinality = DEFAULT_MAX_ENUM_CARDINALITY;
        private boolean enrichWithLlm = false;

        public String resolvedDatasourceCode() {
            return (datasourceCode == null || datasourceCode.isBlank())
                    ? DEFAULT_DATASOURCE
                    : datasourceCode.trim();
        }

        public String resolvedSchemaName() {
            return (schemaName == null || schemaName.isBlank())
                    ? DEFAULT_SCHEMA
                    : schemaName.trim();
        }

        public String resolvedDomainCode() {
            return (domainCode == null || domainCode.isBlank())
                    ? DEFAULT_DOMAIN
                    : domainCode.trim();
        }

        public int resolvedMaxEnumCardinality() {
            if (maxEnumCardinality <= 0) {
                return DEFAULT_MAX_ENUM_CARDINALITY;
            }
            return Math.min(maxEnumCardinality, MAX_ALLOWED_ENUM_CARDINALITY);
        }
    }

    @Data
    public static class BootstrapDraft {
        private String datasourceCode;
        private String schemaName;
        private String domainCode;
        private List<DslEntity> entities = new ArrayList<>();
        private List<DslAttribute> attributes = new ArrayList<>();
        private List<DslRelation> relations = new ArrayList<>();
        private List<DslDimension> dimensions = new ArrayList<>();
        private List<DslDimensionValue> dimensionValues = new ArrayList<>();
        private List<DslMetric> metrics = new ArrayList<>();
        private List<String> warnings = new ArrayList<>();
    }

    @Data
    public static class BootstrapApplyRequest {
        private BootstrapDraft draft;
        private boolean reindex = true;
    }

    @Data
    public static class BootstrapApplyResult {
        private int entitiesInserted;
        private int entitiesSkipped;
        private int attributesInserted;
        private int attributesSkipped;
        private int relationsInserted;
        private int relationsSkipped;
        private int dimensionsInserted;
        private int dimensionsSkipped;
        private int dimensionValuesInserted;
        private int dimensionValuesSkipped;
        private int metricsInserted;
        private int metricsSkipped;
        private boolean reindexed;
        private Map<String, Integer> reindexCounts = new LinkedHashMap<>();
    }
}
