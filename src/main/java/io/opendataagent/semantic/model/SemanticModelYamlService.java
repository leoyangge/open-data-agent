package io.opendataagent.semantic.model;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDataSource;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslMetricDimension;
import io.opendataagent.model.entity.dsl.DslRelation;
import io.opendataagent.model.entity.dsl.DslSynonym;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.model.SemanticModelYamlModels.AttributeSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.DataSourceSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.DimensionSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.DimensionValueSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.EntitySpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.FilterSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.GoldenCaseSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.MetricDimensionSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.MetricSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.RelationSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.SemanticModelDocument;
import io.opendataagent.semantic.model.SemanticModelYamlModels.SynonymSpec;
import io.opendataagent.semantic.model.SemanticModelYamlModels.YamlApplyResult;
import io.opendataagent.semantic.model.SemanticModelYamlModels.YamlValidationResult;
import io.opendataagent.semantic.seed.DslEmbeddingSeedService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.representer.Representer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Declarative YAML Semantic Model ("Semantic Model as Code") export, safe validation, and idempotent apply service.
 * <p>
 * Security &amp; Architecture invariants:
 * <ul>
 *   <li>Uses SnakeYAML {@link SafeConstructor} with hardened {@link LoaderOptions} to prevent arbitrary class instantiation
 *       and alias/nesting DoS attacks.</li>
 *   <li>Always masks plaintext datasource passwords to {@code ${...}} environment placeholders during export.</li>
 *   <li>Persists exclusively into {@code data_agent.dsl_*} metadata tables via {@code @Qualifier("jdbcTemplate")} using
 *       idempotent PostgreSQL {@code INSERT ... ON CONFLICT (...) DO UPDATE} statements with zero destructive DDL/DML.</li>
 * </ul>
 */
@Slf4j
@Service
public class SemanticModelYamlService {

    static final String ACTOR = "semantic-yaml";
    private static final int MAX_YAML_CODE_POINTS = 5 * 1024 * 1024;
    private static final int MAX_YAML_ALIASES = 50;
    private static final int MAX_YAML_NESTING_DEPTH = 50;

    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_-]{0,63}$");
    private static final Pattern ENV_PLACEHOLDER_PATTERN = Pattern.compile("^\\$\\{[A-Za-z0-9_.:-]+\\}$");
    private static final Set<String> VALID_RELATION_TYPES = Set.of(
            "ONE_TO_ONE", "ONE_TO_MANY", "MANY_TO_ONE", "MANY_TO_MANY"
    );
    private static final Set<String> VALID_JOIN_TYPES = Set.of(
            "LEFT JOIN", "INNER JOIN", "RIGHT JOIN", "FULL JOIN",
            "LEFT OUTER JOIN", "RIGHT OUTER JOIN", "FULL OUTER JOIN", "JOIN"
    );
    private static final Set<String> VALID_FILTER_SCOPES = Set.of(
            DslFilter.SCOPE_SYSTEM, DslFilter.SCOPE_NAMED, DslFilter.SCOPE_ROW_PERMISSION
    );
    private static final Set<String> VALID_POLARITIES = Set.of(
            "POSITIVE", "NEGATIVE", "NEUTRAL"
    );
    private static final Set<String> VALID_SYNONYM_OBJECT_TYPES = Set.of(
            "ENTITY", "ATTRIBUTE", "METRIC", "DIMENSION", "DIMENSION_VALUE", "FILTER"
    );

    private static final String UPSERT_DATASOURCE_SQL = """
            INSERT INTO data_agent.dsl_datasource (
                datasource_code, datasource_name, dialect, jdbc_url, username, password,
                driver_class_name, read_only, max_pool_size, statement_timeout_ms, max_rows,
                description, is_enabled, is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (datasource_code) DO UPDATE SET
                datasource_name = EXCLUDED.datasource_name,
                dialect = EXCLUDED.dialect,
                jdbc_url = EXCLUDED.jdbc_url,
                username = EXCLUDED.username,
                password = COALESCE(NULLIF(EXCLUDED.password, ''), data_agent.dsl_datasource.password),
                driver_class_name = EXCLUDED.driver_class_name,
                read_only = EXCLUDED.read_only,
                max_pool_size = EXCLUDED.max_pool_size,
                statement_timeout_ms = EXCLUDED.statement_timeout_ms,
                max_rows = EXCLUDED.max_rows,
                description = EXCLUDED.description,
                is_enabled = EXCLUDED.is_enabled,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_ENTITY_SQL = """
            INSERT INTO data_agent.dsl_entity (
                entity_code, entity_name, entity_type, datasource_code, domain_code,
                physical_table, primary_key, default_time_column, description,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (entity_code) DO UPDATE SET
                entity_name = EXCLUDED.entity_name,
                entity_type = EXCLUDED.entity_type,
                datasource_code = EXCLUDED.datasource_code,
                domain_code = EXCLUDED.domain_code,
                physical_table = EXCLUDED.physical_table,
                primary_key = EXCLUDED.primary_key,
                default_time_column = EXCLUDED.default_time_column,
                description = EXCLUDED.description,
                embedding = CASE
                    WHEN data_agent.dsl_entity.entity_name IS DISTINCT FROM EXCLUDED.entity_name
                      OR data_agent.dsl_entity.description IS DISTINCT FROM EXCLUDED.description
                    THEN NULL ELSE data_agent.dsl_entity.embedding END,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_ATTRIBUTE_SQL = """
            INSERT INTO data_agent.dsl_attribute (
                entity_code, attribute_code, attribute_name, physical_column, data_type,
                attribute_type, description, is_queryable, is_aggregatable,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (entity_code, attribute_code) DO UPDATE SET
                attribute_name = EXCLUDED.attribute_name,
                physical_column = EXCLUDED.physical_column,
                data_type = EXCLUDED.data_type,
                attribute_type = EXCLUDED.attribute_type,
                description = EXCLUDED.description,
                is_queryable = EXCLUDED.is_queryable,
                is_aggregatable = EXCLUDED.is_aggregatable,
                embedding = CASE
                    WHEN data_agent.dsl_attribute.attribute_name IS DISTINCT FROM EXCLUDED.attribute_name
                      OR data_agent.dsl_attribute.description IS DISTINCT FROM EXCLUDED.description
                    THEN NULL ELSE data_agent.dsl_attribute.embedding END,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_RELATION_SQL = """
            INSERT INTO data_agent.dsl_relation (
                relation_code, source_entity, target_entity, relation_type, join_type,
                join_condition, table_alias, priority, description,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (relation_code) DO UPDATE SET
                source_entity = EXCLUDED.source_entity,
                target_entity = EXCLUDED.target_entity,
                relation_type = EXCLUDED.relation_type,
                join_type = EXCLUDED.join_type,
                join_condition = EXCLUDED.join_condition,
                table_alias = EXCLUDED.table_alias,
                priority = EXCLUDED.priority,
                description = EXCLUDED.description,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_METRIC_SQL = """
            INSERT INTO data_agent.dsl_metric (
                metric_code, metric_name, metric_type, entity_code, aggregation_type,
                expression, filter_expression, dependent_entities, unit, precision_value,
                result_type, polarity, numerator_expression, denominator_expression, description,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (metric_code) DO UPDATE SET
                metric_name = EXCLUDED.metric_name,
                metric_type = EXCLUDED.metric_type,
                entity_code = EXCLUDED.entity_code,
                aggregation_type = EXCLUDED.aggregation_type,
                expression = EXCLUDED.expression,
                filter_expression = EXCLUDED.filter_expression,
                dependent_entities = EXCLUDED.dependent_entities,
                unit = EXCLUDED.unit,
                precision_value = EXCLUDED.precision_value,
                result_type = EXCLUDED.result_type,
                polarity = EXCLUDED.polarity,
                numerator_expression = EXCLUDED.numerator_expression,
                denominator_expression = EXCLUDED.denominator_expression,
                description = EXCLUDED.description,
                embedding = CASE
                    WHEN data_agent.dsl_metric.metric_name IS DISTINCT FROM EXCLUDED.metric_name
                      OR data_agent.dsl_metric.expression IS DISTINCT FROM EXCLUDED.expression
                      OR data_agent.dsl_metric.description IS DISTINCT FROM EXCLUDED.description
                    THEN NULL ELSE data_agent.dsl_metric.embedding END,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_DIMENSION_SQL = """
            INSERT INTO data_agent.dsl_dimension (
                dimension_code, dimension_name, entity_code, attribute_code,
                dimension_type, physical_column, description, is_queryable,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (dimension_code) DO UPDATE SET
                dimension_name = EXCLUDED.dimension_name,
                entity_code = EXCLUDED.entity_code,
                attribute_code = EXCLUDED.attribute_code,
                dimension_type = EXCLUDED.dimension_type,
                physical_column = EXCLUDED.physical_column,
                description = EXCLUDED.description,
                is_queryable = EXCLUDED.is_queryable,
                embedding = CASE
                    WHEN data_agent.dsl_dimension.dimension_name IS DISTINCT FROM EXCLUDED.dimension_name
                      OR data_agent.dsl_dimension.description IS DISTINCT FROM EXCLUDED.description
                    THEN NULL ELSE data_agent.dsl_dimension.embedding END,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_DIMENSION_VALUE_SQL = """
            INSERT INTO data_agent.dsl_dimension_value (
                dimension_code, value_code, value_name, physical_value, description,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (dimension_code, value_code) DO UPDATE SET
                value_name = EXCLUDED.value_name,
                physical_value = EXCLUDED.physical_value,
                description = EXCLUDED.description,
                embedding = CASE
                    WHEN data_agent.dsl_dimension_value.value_name IS DISTINCT FROM EXCLUDED.value_name
                      OR data_agent.dsl_dimension_value.description IS DISTINCT FROM EXCLUDED.description
                    THEN NULL ELSE data_agent.dsl_dimension_value.embedding END,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_METRIC_DIMENSION_SQL = """
            INSERT INTO data_agent.dsl_metric_dimension (
                metric_code, dimension_code, relation_type, description, is_required,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (metric_code, dimension_code) DO UPDATE SET
                relation_type = EXCLUDED.relation_type,
                description = EXCLUDED.description,
                is_required = EXCLUDED.is_required,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_FILTER_SQL = """
            INSERT INTO data_agent.dsl_filter (
                filter_code, filter_name, entity_code, attribute_code, operator_type,
                filter_scope, expression, description, is_system,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (filter_code) DO UPDATE SET
                filter_name = EXCLUDED.filter_name,
                entity_code = EXCLUDED.entity_code,
                attribute_code = EXCLUDED.attribute_code,
                operator_type = EXCLUDED.operator_type,
                filter_scope = EXCLUDED.filter_scope,
                expression = EXCLUDED.expression,
                description = EXCLUDED.description,
                is_system = EXCLUDED.is_system,
                embedding = CASE
                    WHEN data_agent.dsl_filter.filter_name IS DISTINCT FROM EXCLUDED.filter_name
                      OR data_agent.dsl_filter.description IS DISTINCT FROM EXCLUDED.description
                    THEN NULL ELSE data_agent.dsl_filter.embedding END,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_SYNONYM_SQL = """
            INSERT INTO data_agent.dsl_synonym (
                synonym_text, object_type, object_code, standard_name, description,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (synonym_text, object_type, object_code) DO UPDATE SET
                standard_name = EXCLUDED.standard_name,
                description = EXCLUDED.description,
                embedding = CASE
                    WHEN data_agent.dsl_synonym.standard_name IS DISTINCT FROM EXCLUDED.standard_name
                      OR data_agent.dsl_synonym.description IS DISTINCT FROM EXCLUDED.description
                    THEN NULL ELSE data_agent.dsl_synonym.embedding END,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private static final String UPSERT_GOLDEN_CASE_SQL = """
            INSERT INTO data_agent.dsl_golden_case (
                case_code, question, intent, dsl_json, description, source,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (case_code) DO UPDATE SET
                question = EXCLUDED.question,
                intent = EXCLUDED.intent,
                dsl_json = EXCLUDED.dsl_json,
                description = EXCLUDED.description,
                source = EXCLUDED.source,
                embedding = CASE
                    WHEN data_agent.dsl_golden_case.question IS DISTINCT FROM EXCLUDED.question
                      OR data_agent.dsl_golden_case.description IS DISTINCT FROM EXCLUDED.description
                    THEN NULL ELSE data_agent.dsl_golden_case.embedding END,
                is_deleted = false,
                last_editor = EXCLUDED.last_editor,
                last_edited_dt = EXCLUDED.last_edited_dt
            """;

    private final IDslMetaDataService metaDataService;
    private final JdbcTemplate metaJdbcTemplate;
    private final DslEmbeddingSeedService embeddingSeedService;
    private final PlatformTransactionManager transactionManager;

    @Autowired
    public SemanticModelYamlService(
            IDslMetaDataService metaDataService,
            @Qualifier("jdbcTemplate") JdbcTemplate metaJdbcTemplate,
            @Nullable DslEmbeddingSeedService embeddingSeedService,
            @Nullable PlatformTransactionManager transactionManager) {
        this.metaDataService = metaDataService;
        this.metaJdbcTemplate = metaJdbcTemplate;
        this.embeddingSeedService = embeddingSeedService;
        this.transactionManager = transactionManager;
    }

    /**
     * Export current semantic metadata (optionally scoped to a domain) as a human-readable declarative YAML document.
     */
    public String exportYaml(@Nullable String domainCode) {
        String targetDomain = trimToNull(domainCode);
        boolean filterByDomain = targetDomain != null;

        List<DslEntity> allEntities = safeList(metaDataService.getAllEntities());
        List<DslEntity> entities = filterByDomain
                ? allEntities.stream().filter(e -> e != null && targetDomain.equalsIgnoreCase(e.resolvedDomainCode())).toList()
                : allEntities.stream().filter(e -> e != null).toList();

        Set<String> entityCodes = new LinkedHashSet<>();
        Set<String> referencedDatasources = new LinkedHashSet<>();
        Set<String> observedDomains = new LinkedHashSet<>();
        for (DslEntity e : entities) {
            if (!isBlank(e.getEntityCode())) {
                entityCodes.add(e.getEntityCode().trim());
            }
            referencedDatasources.add(e.resolvedDatasourceCode());
            observedDomains.add(e.resolvedDomainCode());
        }

        List<DslDataSource> allDataSources = safeList(metaDataService.getAllEnabledDataSources());
        List<DslDataSource> dataSources = allDataSources.stream()
                .filter(ds -> ds != null && !isBlank(ds.getDatasourceCode()))
                .filter(ds -> !filterByDomain || referencedDatasources.contains(ds.getDatasourceCode().trim()))
                .toList();

        List<DslAttribute> attributes = new ArrayList<>();
        Set<String> seenAttrKeys = new LinkedHashSet<>();
        Set<String> attributeCodes = new LinkedHashSet<>();
        for (String entityCode : entityCodes) {
            for (DslAttribute attr : safeList(metaDataService.getAttributesByEntityCode(entityCode))) {
                if (attr == null || isBlank(attr.getAttributeCode())) {
                    continue;
                }
                String key = entityCode + "." + attr.getAttributeCode().trim();
                if (seenAttrKeys.add(key)) {
                    attributes.add(attr);
                    attributeCodes.add(attr.getAttributeCode().trim());
                }
            }
        }

        List<DslRelation> relations = safeList(metaDataService.getAllRelations()).stream()
                .filter(r -> r != null && !isBlank(r.getRelationCode()))
                .filter(r -> !filterByDomain
                        || (entityCodes.contains(trimToEmpty(r.getSourceEntity()))
                        && entityCodes.contains(trimToEmpty(r.getTargetEntity()))))
                .toList();

        List<DslMetric> metrics = safeList(metaDataService.getAllMetrics()).stream()
                .filter(m -> m != null && !isBlank(m.getMetricCode()))
                .filter(m -> !filterByDomain || entityCodes.contains(trimToEmpty(m.getEntityCode())))
                .toList();
        Set<String> metricCodes = new LinkedHashSet<>();
        for (DslMetric m : metrics) {
            metricCodes.add(m.getMetricCode().trim());
        }

        List<DslDimension> dimensions = safeList(metaDataService.getAllDimensions()).stream()
                .filter(d -> d != null && !isBlank(d.getDimensionCode()))
                .filter(d -> !filterByDomain || entityCodes.contains(trimToEmpty(d.getEntityCode())))
                .toList();
        Set<String> dimensionCodes = new LinkedHashSet<>();
        for (DslDimension d : dimensions) {
            dimensionCodes.add(d.getDimensionCode().trim());
        }

        List<DslDimensionValue> dimensionValues = dimensionCodes.isEmpty()
                ? List.of()
                : safeList(metaDataService.getDimensionValuesByCodes(new ArrayList<>(dimensionCodes))).stream()
                .filter(dv -> dv != null && !isBlank(dv.getDimensionCode()) && !isBlank(dv.getValueCode()))
                .toList();
        Set<String> dimValueCodes = new LinkedHashSet<>();
        for (DslDimensionValue dv : dimensionValues) {
            dimValueCodes.add(dv.getValueCode().trim());
        }

        List<DslMetricDimension> metricDimensions = new ArrayList<>();
        Set<String> seenMdKeys = new LinkedHashSet<>();
        for (String metricCode : metricCodes) {
            for (DslMetricDimension md : safeList(metaDataService.getMetricDimensionsByMetricCode(metricCode))) {
                if (md == null || isBlank(md.getDimensionCode())) {
                    continue;
                }
                if (filterByDomain && !dimensionCodes.contains(md.getDimensionCode().trim())) {
                    continue;
                }
                String key = metricCode + "|" + md.getDimensionCode().trim();
                if (seenMdKeys.add(key)) {
                    metricDimensions.add(md);
                }
            }
        }

        Map<String, DslFilter> filterMap = new LinkedHashMap<>();
        for (String entityCode : entityCodes) {
            for (DslFilter f : safeList(metaDataService.getSystemFilters(entityCode))) {
                if (f != null && !isBlank(f.getFilterCode())) {
                    filterMap.putIfAbsent(f.getFilterCode().trim(), f);
                }
            }
            for (DslFilter f : safeList(metaDataService.getRowPermissionFilters(entityCode))) {
                if (f != null && !isBlank(f.getFilterCode())) {
                    filterMap.putIfAbsent(f.getFilterCode().trim(), f);
                }
            }
        }
        for (DslFilter f : safeList(metaDataService.getAllNamedFilters())) {
            if (f == null || isBlank(f.getFilterCode())) {
                continue;
            }
            if (filterByDomain && !entityCodes.contains(trimToEmpty(f.getEntityCode()))) {
                continue;
            }
            filterMap.putIfAbsent(f.getFilterCode().trim(), f);
        }
        List<DslFilter> filters = new ArrayList<>(filterMap.values());
        Set<String> filterCodes = filterMap.keySet();

        List<DslSynonym> synonyms = safeList(metaDataService.getAllSynonyms()).stream()
                .filter(s -> s != null && !isBlank(s.getSynonymText()) && !isBlank(s.getObjectType()) && !isBlank(s.getObjectCode()))
                .filter(s -> !filterByDomain || synonymBelongsToScope(
                        s, entityCodes, attributeCodes, metricCodes, dimensionCodes, dimValueCodes, filterCodes))
                .toList();

        List<DslGoldenCase> goldenCases = safeList(metaDataService.getAllGoldenCases()).stream()
                .filter(gc -> gc != null && !isBlank(gc.getCaseCode()))
                .filter(gc -> !filterByDomain || goldenCaseBelongsToScope(gc, entityCodes, metricCodes))
                .toList();

        String resolvedDomain = targetDomain != null
                ? targetDomain
                : (observedDomains.size() == 1 ? observedDomains.iterator().next() : SemanticModelYamlModels.DEFAULT_DOMAIN);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", SemanticModelYamlModels.SCHEMA_VERSION);
        root.put("domain", resolvedDomain);
        if (!dataSources.isEmpty()) {
            root.put("datasources", dataSources.stream().map(this::toDataSourceMap).toList());
        }
        root.put("entities", entities.stream().map(e -> toEntityMap(e, resolvedDomain)).toList());
        root.put("attributes", attributes.stream().map(this::toAttributeMap).toList());
        root.put("relations", relations.stream().map(this::toRelationMap).toList());
        root.put("metrics", metrics.stream().map(this::toMetricMap).toList());
        root.put("dimensions", dimensions.stream().map(this::toDimensionMap).toList());
        root.put("dimensionValues", dimensionValues.stream().map(this::toDimensionValueMap).toList());
        root.put("metricDimensions", metricDimensions.stream().map(this::toMetricDimensionMap).toList());
        root.put("filters", filters.stream().map(this::toFilterMap).toList());
        root.put("synonyms", synonyms.stream().map(this::toSynonymMap).toList());
        root.put("goldenCases", goldenCases.stream().map(this::toGoldenCaseMap).toList());

        Yaml dumper = createSafeYamlDumper();
        String body = dumper.dump(root);
        return "# Open Data Agent Declarative Semantic Model (Schema v" + SemanticModelYamlModels.SCHEMA_VERSION + ")\n"
                + "# Domain: " + resolvedDomain + "\n"
                + body;
    }

    /**
     * Safely parses and validates a declarative YAML semantic model without persisting any changes.
     */
    public YamlValidationResult validateYaml(String yamlContent) {
        return parseAndValidate(yamlContent).result();
    }

    /**
     * Parses a declarative YAML string into a structured {@link SemanticModelDocument} after safety &amp; schema validation.
     *
     * @throws DataAgentException if YAML parsing or validation fails
     */
    public SemanticModelDocument parseDocument(String yamlContent) {
        ParseOutcome outcome = parseAndValidate(yamlContent);
        if (!outcome.result().isValid() || outcome.document() == null) {
            throw new DataAgentException("YAML 语义模型校验失败: " + String.join("; ", outcome.result().getErrors()));
        }
        return outcome.document();
    }

    /**
     * Validates and idempotently applies a declarative YAML semantic model into {@code data_agent.dsl_*} tables
     * within a transaction, evicts metadata cache, and optionally triggers incremental pgvector embedding reindexing.
     */
    public YamlApplyResult applyYaml(String yamlContent, boolean reindex) {
        ParseOutcome outcome = parseAndValidate(yamlContent);
        if (!outcome.result().isValid() || outcome.document() == null) {
            throw new DataAgentException("YAML 语义模型校验失败: " + String.join("; ", outcome.result().getErrors()));
        }

        SemanticModelDocument doc = outcome.document();
        Map<String, Integer> upserted = executeInTransaction(() -> upsertDocument(doc));

        metaDataService.evictCache();

        YamlApplyResult result = new YamlApplyResult();
        result.setOk(true);
        result.setVersion(doc.getVersion());
        result.setDomain(doc.getDomain());
        result.setUpserted(upserted);
        result.setTotalUpserted(upserted.values().stream().mapToInt(Integer::intValue).sum());
        result.setWarnings(new ArrayList<>(outcome.result().getWarnings()));

        if (reindex && embeddingSeedService != null) {
            Map<String, Integer> reindexCounts = embeddingSeedService.reindex(false);
            result.setReindexed(true);
            if (reindexCounts != null) {
                result.setReindexCounts(new LinkedHashMap<>(reindexCounts));
            }
        } else {
            result.setReindexed(false);
        }

        log.info("[SemanticYaml] Applied declarative semantic model: domain={}, totalUpserted={}, reindexed={}, counts={}",
                doc.getDomain(), result.getTotalUpserted(), result.isReindexed(), upserted);
        return result;
    }

    // =========================================================================
    // Safe YAML Construction & Parsing
    // =========================================================================

    private Yaml createSafeYamlLoader() {
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);
        loaderOptions.setMaxAliasesForCollections(MAX_YAML_ALIASES);
        loaderOptions.setNestingDepthLimit(MAX_YAML_NESTING_DEPTH);
        loaderOptions.setCodePointLimit(MAX_YAML_CODE_POINTS);
        return new Yaml(new SafeConstructor(loaderOptions));
    }

    private Yaml createSafeYamlDumper() {
        LoaderOptions loaderOptions = new LoaderOptions();
        DumperOptions dumperOptions = new DumperOptions();
        dumperOptions.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumperOptions.setIndent(2);
        dumperOptions.setIndicatorIndent(0);
        dumperOptions.setPrettyFlow(true);
        dumperOptions.setSplitLines(false);
        dumperOptions.setDefaultScalarStyle(DumperOptions.ScalarStyle.PLAIN);
        Representer representer = new Representer(dumperOptions);
        return new Yaml(new SafeConstructor(loaderOptions), representer, dumperOptions);
    }

    private ParseOutcome parseAndValidate(String yamlContent) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, Integer> counts = initZeroCounts();

        if (yamlContent == null || yamlContent.isBlank()) {
            errors.add("YAML content must not be empty");
            return new ParseOutcome(null, new YamlValidationResult(false, errors, warnings, counts));
        }

        Object loaded;
        try {
            loaded = createSafeYamlLoader().load(yamlContent);
        } catch (YAMLException e) {
            errors.add("Safe YAML parsing failed (syntax error or disallowed YAML tag): " + e.getMessage());
            return new ParseOutcome(null, new YamlValidationResult(false, errors, warnings, counts));
        } catch (Exception e) {
            errors.add("Failed to parse YAML content: " + e.getMessage());
            return new ParseOutcome(null, new YamlValidationResult(false, errors, warnings, counts));
        }

        if (!(loaded instanceof Map<?, ?> rawRoot)) {
            errors.add("YAML root must be a mapping object");
            return new ParseOutcome(null, new YamlValidationResult(false, errors, warnings, counts));
        }

        Map<String, Object> root = toStringKeyMap(rawRoot);
        SemanticModelDocument doc = new SemanticModelDocument();

        // Top-level version & domain
        String version = getString(root, "version");
        if (isBlank(version)) {
            warnings.add("Top-level 'version' is missing; defaulting to " + SemanticModelYamlModels.SCHEMA_VERSION);
            doc.setVersion(SemanticModelYamlModels.SCHEMA_VERSION);
        } else if (!SemanticModelYamlModels.SCHEMA_VERSION.equals(version.trim())) {
            errors.add("Unsupported schema version '" + version.trim()
                    + "' (supported: " + SemanticModelYamlModels.SCHEMA_VERSION + ")");
            doc.setVersion(version.trim());
        } else {
            doc.setVersion(SemanticModelYamlModels.SCHEMA_VERSION);
        }

        String domain = getString(root, "domain", "domainCode", "domain_code");
        if (isBlank(domain)) {
            doc.setDomain(SemanticModelYamlModels.DEFAULT_DOMAIN);
        } else {
            String trimmedDomain = domain.trim();
            if (!CODE_PATTERN.matcher(trimmedDomain).matches()) {
                errors.add("Invalid top-level domain code '" + trimmedDomain + "'");
            }
            doc.setDomain(trimmedDomain);
        }

        // Parse every section
        parseDataSources(root, doc, errors, warnings);
        parseEntities(root, doc, errors);
        parseAttributes(root, doc, errors);
        parseRelations(root, doc, errors);
        parseMetrics(root, doc, errors, warnings);
        parseDimensions(root, doc, errors);
        parseDimensionValues(root, doc, errors);
        parseMetricDimensions(root, doc, errors);
        parseFilters(root, doc, errors, warnings);
        parseSynonyms(root, doc, errors);
        parseGoldenCases(root, doc, errors);

        // Cross-object referential integrity
        validateCrossReferences(doc, errors, warnings);

        counts.put("datasources", doc.getDatasources().size());
        counts.put("entities", doc.getEntities().size());
        counts.put("attributes", doc.getAttributes().size());
        counts.put("relations", doc.getRelations().size());
        counts.put("metrics", doc.getMetrics().size());
        counts.put("dimensions", doc.getDimensions().size());
        counts.put("dimensionValues", doc.getDimensionValues().size());
        counts.put("metricDimensions", doc.getMetricDimensions().size());
        counts.put("filters", doc.getFilters().size());
        counts.put("synonyms", doc.getSynonyms().size());
        counts.put("goldenCases", doc.getGoldenCases().size());

        YamlValidationResult result = new YamlValidationResult(errors.isEmpty(), errors, warnings, counts);
        return new ParseOutcome(doc, result);
    }

    private void parseDataSources(Map<String, Object> root,
                                  SemanticModelDocument doc,
                                  List<String> errors,
                                  List<String> warnings) {
        List<Map<String, Object>> items = getMapList(root, "datasources", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "datasources[" + i + "]";
            DataSourceSpec spec = new DataSourceSpec();
            spec.setCode(getString(m, "code", "datasourceCode", "datasource_code"));
            spec.setName(getString(m, "name", "datasourceName", "datasource_name"));
            spec.setDialect(defaultIfBlank(getString(m, "dialect"), "postgresql"));
            spec.setJdbcUrl(getString(m, "jdbcUrl", "jdbc_url"));
            spec.setUsername(getString(m, "username"));
            spec.setPassword(getString(m, "password"));
            spec.setDriverClassName(getString(m, "driverClassName", "driver_class_name"));
            spec.setReadOnly(getBoolean(m, true, "readOnly", "read_only"));
            spec.setMaxPoolSize(getInteger(m, 10, "maxPoolSize", "max_pool_size"));
            spec.setStatementTimeoutMs(getInteger(m, 10000, "statementTimeoutMs", "statement_timeout_ms"));
            spec.setMaxRows(getInteger(m, 500, "maxRows", "max_rows"));
            spec.setDescription(getString(m, "description"));
            spec.setEnabled(getBoolean(m, true, "enabled", "isEnabled", "is_enabled"));

            validateRequiredCode(spec.getCode(), prefix + ".code", seen, errors);
            if (isBlank(spec.getName())) {
                errors.add(prefix + ".name is required");
            }
            if (isBlank(spec.getJdbcUrl())) {
                errors.add(prefix + ".jdbcUrl is required");
            }
            String normalizedDialect = spec.getDialect().trim().toLowerCase(Locale.ROOT);
            if (!"postgresql".equals(normalizedDialect)
                    && !"postgres".equals(normalizedDialect)
                    && !"pg".equals(normalizedDialect)) {
                errors.add(prefix + ".dialect '" + spec.getDialect()
                        + "' is unsupported (only 'postgresql' is supported)");
            } else {
                spec.setDialect("postgresql");
            }
            if (!isBlank(spec.getJdbcUrl())) {
                String lowerUrl = spec.getJdbcUrl().trim().toLowerCase(Locale.ROOT);
                if (lowerUrl.startsWith("jdbc:") && !lowerUrl.startsWith("jdbc:postgresql:")) {
                    errors.add(prefix + ".jdbcUrl '" + spec.getJdbcUrl()
                            + "' is unsupported (only PostgreSQL 'jdbc:postgresql:' URLs are supported)");
                }
            }
            if (!isBlank(spec.getPassword()) && !spec.getPassword().contains("${")) {
                warnings.add(prefix + ".password appears to be a plaintext secret; prefer an environment placeholder like ${...}");
            }
            if (Boolean.FALSE.equals(spec.getReadOnly())) {
                warnings.add(prefix + ".readOnly is false; read-only business datasources are strongly recommended");
            }
            doc.getDatasources().add(spec);
        }
    }

    private void parseEntities(Map<String, Object> root,
                               SemanticModelDocument doc,
                               List<String> errors) {
        List<Map<String, Object>> items = getMapList(root, "entities", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "entities[" + i + "]";
            EntitySpec spec = new EntitySpec();
            spec.setCode(getString(m, "code", "entityCode", "entity_code"));
            spec.setName(getString(m, "name", "entityName", "entity_name"));
            spec.setType(defaultIfBlank(getString(m, "type", "entityType", "entity_type"), "ENTITY"));
            spec.setDatasource(defaultIfBlank(
                    getString(m, "datasource", "datasourceCode", "datasource_code"),
                    SemanticModelYamlModels.DEFAULT_DATASOURCE));
            spec.setDomain(defaultIfBlank(
                    getString(m, "domain", "domainCode", "domain_code"),
                    doc.getDomain()));
            spec.setPhysicalTable(getString(m, "physicalTable", "physical_table", "table"));
            spec.setPrimaryKey(getString(m, "primaryKey", "primary_key"));
            spec.setDefaultTimeColumn(getString(m, "defaultTimeColumn", "default_time_column"));
            spec.setDescription(getString(m, "description"));

            validateRequiredCode(spec.getCode(), prefix + ".code", seen, errors);
            if (isBlank(spec.getName())) {
                errors.add(prefix + ".name is required");
            }
            if (isBlank(spec.getPhysicalTable())) {
                errors.add(prefix + ".physicalTable is required");
            }
            if (!isBlank(spec.getDomain()) && !CODE_PATTERN.matcher(spec.getDomain().trim()).matches()) {
                errors.add(prefix + ".domain '" + spec.getDomain() + "' has invalid code format");
            }
            doc.getEntities().add(spec);
        }
    }

    private void parseAttributes(Map<String, Object> root,
                                 SemanticModelDocument doc,
                                 List<String> errors) {
        List<Map<String, Object>> items = getMapList(root, "attributes", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "attributes[" + i + "]";
            AttributeSpec spec = new AttributeSpec();
            spec.setEntityCode(getString(m, "entityCode", "entity_code", "entity"));
            spec.setCode(getString(m, "code", "attributeCode", "attribute_code"));
            spec.setName(getString(m, "name", "attributeName", "attribute_name"));
            spec.setPhysicalColumn(getString(m, "physicalColumn", "physical_column", "column"));
            spec.setDataType(getString(m, "dataType", "data_type"));
            spec.setType(defaultIfBlank(getString(m, "type", "attributeType", "attribute_type"), "ATTRIBUTE"));
            spec.setQueryable(getBoolean(m, true, "queryable", "isQueryable", "is_queryable"));
            spec.setAggregatable(getBoolean(m, false, "aggregatable", "isAggregatable", "is_aggregatable"));
            spec.setDescription(getString(m, "description"));

            if (isBlank(spec.getEntityCode())) {
                errors.add(prefix + ".entityCode is required");
            } else if (!CODE_PATTERN.matcher(spec.getEntityCode().trim()).matches()) {
                errors.add(prefix + ".entityCode '" + spec.getEntityCode() + "' has invalid code format");
            }
            if (isBlank(spec.getCode())) {
                errors.add(prefix + ".code is required");
            } else if (!CODE_PATTERN.matcher(spec.getCode().trim()).matches()) {
                errors.add(prefix + ".code '" + spec.getCode() + "' has invalid code format");
            }
            if (!isBlank(spec.getEntityCode()) && !isBlank(spec.getCode())) {
                String composite = spec.getEntityCode().trim() + "." + spec.getCode().trim();
                if (!seen.add(composite)) {
                    errors.add(prefix + " duplicates attribute '" + composite + "'");
                }
            }
            if (isBlank(spec.getName())) {
                errors.add(prefix + ".name is required");
            }
            if (isBlank(spec.getPhysicalColumn())) {
                errors.add(prefix + ".physicalColumn is required");
            }
            doc.getAttributes().add(spec);
        }
    }

    private void parseRelations(Map<String, Object> root,
                                SemanticModelDocument doc,
                                List<String> errors) {
        List<Map<String, Object>> items = getMapList(root, "relations", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "relations[" + i + "]";
            RelationSpec spec = new RelationSpec();
            spec.setCode(getString(m, "code", "relationCode", "relation_code"));
            spec.setSourceEntity(getString(m, "sourceEntity", "source_entity"));
            spec.setTargetEntity(getString(m, "targetEntity", "target_entity"));
            spec.setRelationType(getString(m, "relationType", "relation_type"));
            spec.setJoinType(defaultIfBlank(getString(m, "joinType", "join_type"), "LEFT JOIN"));
            spec.setJoinCondition(getString(m, "joinCondition", "join_condition"));
            spec.setTableAlias(getString(m, "tableAlias", "table_alias"));
            spec.setPriority(getInteger(m, 0, "priority"));
            spec.setDescription(getString(m, "description"));

            validateRequiredCode(spec.getCode(), prefix + ".code", seen, errors);
            if (isBlank(spec.getSourceEntity())) {
                errors.add(prefix + ".sourceEntity is required");
            }
            if (isBlank(spec.getTargetEntity())) {
                errors.add(prefix + ".targetEntity is required");
            }
            if (isBlank(spec.getRelationType())) {
                errors.add(prefix + ".relationType is required");
            } else {
                String normalizedRelType = spec.getRelationType().trim().toUpperCase(Locale.ROOT);
                if (!VALID_RELATION_TYPES.contains(normalizedRelType)) {
                    errors.add(prefix + ".relationType '" + spec.getRelationType()
                            + "' is invalid (allowed: " + VALID_RELATION_TYPES + ")");
                } else {
                    spec.setRelationType(normalizedRelType);
                }
            }
            String normalizedJoinType = spec.getJoinType().trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
            if (!VALID_JOIN_TYPES.contains(normalizedJoinType)) {
                errors.add(prefix + ".joinType '" + spec.getJoinType() + "' is invalid");
            } else {
                spec.setJoinType(normalizedJoinType);
            }
            if (isBlank(spec.getJoinCondition())) {
                errors.add(prefix + ".joinCondition is required");
            }
            doc.getRelations().add(spec);
        }
    }

    private void parseMetrics(Map<String, Object> root,
                              SemanticModelDocument doc,
                              List<String> errors,
                              List<String> warnings) {
        List<Map<String, Object>> items = getMapList(root, "metrics", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "metrics[" + i + "]";
            MetricSpec spec = new MetricSpec();
            spec.setCode(getString(m, "code", "metricCode", "metric_code"));
            spec.setName(getString(m, "name", "metricName", "metric_name"));
            spec.setType(defaultIfBlank(getString(m, "type", "metricType", "metric_type"), "STATISTICS"));
            spec.setEntityCode(getString(m, "entityCode", "entity_code", "entity"));
            spec.setAggregationType(getString(m, "aggregationType", "aggregation_type"));
            spec.setExpression(getString(m, "expression"));
            spec.setFilterExpression(getString(m, "filterExpression", "filter_expression"));
            spec.setDependentEntities(parseStringList(m, "dependentEntities", "dependent_entities"));
            spec.setUnit(getString(m, "unit"));
            spec.setPrecisionValue(getInteger(m, null, "precisionValue", "precision_value", "precision"));
            spec.setResultType(defaultIfBlank(getString(m, "resultType", "result_type"), "NUMBER"));
            spec.setPolarity(defaultIfBlank(getString(m, "polarity"), "POSITIVE"));
            spec.setNumeratorExpression(getString(m, "numeratorExpression", "numerator_expression"));
            spec.setDenominatorExpression(getString(m, "denominatorExpression", "denominator_expression"));
            spec.setDescription(getString(m, "description"));

            validateRequiredCode(spec.getCode(), prefix + ".code", seen, errors);
            if (isBlank(spec.getName())) {
                errors.add(prefix + ".name is required");
            }
            if (isBlank(spec.getEntityCode())) {
                errors.add(prefix + ".entityCode is required");
            }
            if (isBlank(spec.getExpression())) {
                errors.add(prefix + ".expression is required");
            }
            String normalizedPolarity = spec.getPolarity().trim().toUpperCase(Locale.ROOT);
            if (!VALID_POLARITIES.contains(normalizedPolarity)) {
                errors.add(prefix + ".polarity '" + spec.getPolarity()
                        + "' is invalid (allowed: " + VALID_POLARITIES + ")");
            } else {
                spec.setPolarity(normalizedPolarity);
            }
            boolean hasNum = !isBlank(spec.getNumeratorExpression());
            boolean hasDen = !isBlank(spec.getDenominatorExpression());
            if (hasNum != hasDen) {
                warnings.add(prefix + " defines only one of numeratorExpression/denominatorExpression; both are required for exact RATIO decomposition");
            }
            doc.getMetrics().add(spec);
        }
    }

    private void parseDimensions(Map<String, Object> root,
                                 SemanticModelDocument doc,
                                 List<String> errors) {
        List<Map<String, Object>> items = getMapList(root, "dimensions", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "dimensions[" + i + "]";
            DimensionSpec spec = new DimensionSpec();
            spec.setCode(getString(m, "code", "dimensionCode", "dimension_code"));
            spec.setName(getString(m, "name", "dimensionName", "dimension_name"));
            spec.setEntityCode(getString(m, "entityCode", "entity_code", "entity"));
            spec.setAttributeCode(getString(m, "attributeCode", "attribute_code"));
            spec.setType(defaultIfBlank(getString(m, "type", "dimensionType", "dimension_type"), "ATTRIBUTE"));
            spec.setPhysicalColumn(getString(m, "physicalColumn", "physical_column"));
            spec.setQueryable(getBoolean(m, true, "queryable", "isQueryable", "is_queryable"));
            spec.setDescription(getString(m, "description"));

            validateRequiredCode(spec.getCode(), prefix + ".code", seen, errors);
            if (isBlank(spec.getName())) {
                errors.add(prefix + ".name is required");
            }
            if (isBlank(spec.getEntityCode())) {
                errors.add(prefix + ".entityCode is required");
            }
            if (isBlank(spec.getPhysicalColumn())) {
                errors.add(prefix + ".physicalColumn is required");
            }
            doc.getDimensions().add(spec);
        }
    }

    private void parseDimensionValues(Map<String, Object> root,
                                      SemanticModelDocument doc,
                                      List<String> errors) {
        List<Map<String, Object>> items = getMapList(root, "dimensionValues", "dimension_values", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "dimensionValues[" + i + "]";
            DimensionValueSpec spec = new DimensionValueSpec();
            spec.setDimensionCode(getString(m, "dimensionCode", "dimension_code"));
            spec.setValueCode(getString(m, "valueCode", "value_code", "code"));
            spec.setValueName(getString(m, "valueName", "value_name", "name"));
            spec.setPhysicalValue(getString(m, "physicalValue", "physical_value"));
            spec.setDescription(getString(m, "description"));

            if (isBlank(spec.getDimensionCode())) {
                errors.add(prefix + ".dimensionCode is required");
            }
            if (isBlank(spec.getValueCode())) {
                errors.add(prefix + ".valueCode is required");
            } else if (spec.getValueCode().trim().length() > 64) {
                errors.add(prefix + ".valueCode exceeds max length 64");
            }
            if (!isBlank(spec.getDimensionCode()) && !isBlank(spec.getValueCode())) {
                String composite = spec.getDimensionCode().trim() + "|" + spec.getValueCode().trim();
                if (!seen.add(composite)) {
                    errors.add(prefix + " duplicates dimensionValue '" + composite + "'");
                }
            }
            if (isBlank(spec.getValueName())) {
                errors.add(prefix + ".valueName is required");
            }
            if (isBlank(spec.getPhysicalValue())) {
                errors.add(prefix + ".physicalValue is required");
            }
            doc.getDimensionValues().add(spec);
        }
    }

    private void parseMetricDimensions(Map<String, Object> root,
                                       SemanticModelDocument doc,
                                       List<String> errors) {
        List<Map<String, Object>> items = getMapList(root, "metricDimensions", "metric_dimensions", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "metricDimensions[" + i + "]";
            MetricDimensionSpec spec = new MetricDimensionSpec();
            spec.setMetricCode(getString(m, "metricCode", "metric_code"));
            spec.setDimensionCode(getString(m, "dimensionCode", "dimension_code"));
            spec.setRelationType(defaultIfBlank(getString(m, "relationType", "relation_type"), "GROUP"));
            spec.setRequired(getBoolean(m, false, "required", "isRequired", "is_required"));
            spec.setDescription(getString(m, "description"));

            if (isBlank(spec.getMetricCode())) {
                errors.add(prefix + ".metricCode is required");
            }
            if (isBlank(spec.getDimensionCode())) {
                errors.add(prefix + ".dimensionCode is required");
            }
            if (!isBlank(spec.getMetricCode()) && !isBlank(spec.getDimensionCode())) {
                String composite = spec.getMetricCode().trim() + "|" + spec.getDimensionCode().trim();
                if (!seen.add(composite)) {
                    errors.add(prefix + " duplicates metricDimension '" + composite + "'");
                }
            }
            doc.getMetricDimensions().add(spec);
        }
    }

    private void parseFilters(Map<String, Object> root,
                              SemanticModelDocument doc,
                              List<String> errors,
                              List<String> warnings) {
        List<Map<String, Object>> items = getMapList(root, "filters", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "filters[" + i + "]";
            FilterSpec spec = new FilterSpec();
            spec.setCode(getString(m, "code", "filterCode", "filter_code"));
            spec.setName(getString(m, "name", "filterName", "filter_name"));
            spec.setEntityCode(getString(m, "entityCode", "entity_code", "entity"));
            spec.setAttributeCode(getString(m, "attributeCode", "attribute_code"));
            spec.setOperatorType(getString(m, "operatorType", "operator_type"));
            String rawScope = getString(m, "scope", "filterScope", "filter_scope");
            Boolean explicitSystem = getNullableBoolean(m, "system", "isSystem", "is_system");
            String resolvedScope = !isBlank(rawScope)
                    ? rawScope.trim().toUpperCase(Locale.ROOT)
                    : (Boolean.TRUE.equals(explicitSystem) ? DslFilter.SCOPE_SYSTEM : DslFilter.SCOPE_NAMED);
            spec.setScope(resolvedScope);
            spec.setExpression(getString(m, "expression"));
            spec.setDescription(getString(m, "description"));

            validateRequiredCode(spec.getCode(), prefix + ".code", seen, errors);
            if (isBlank(spec.getEntityCode())) {
                errors.add(prefix + ".entityCode is required");
            }
            if (isBlank(spec.getExpression())) {
                errors.add(prefix + ".expression is required");
            }
            if (!VALID_FILTER_SCOPES.contains(resolvedScope)) {
                errors.add(prefix + ".scope '" + resolvedScope
                        + "' is invalid (allowed: " + VALID_FILTER_SCOPES + ")");
            } else {
                boolean isSystem = DslFilter.SCOPE_SYSTEM.equals(resolvedScope);
                if (explicitSystem != null && explicitSystem != isSystem) {
                    warnings.add(prefix + ".system=" + explicitSystem
                            + " conflicts with scope=" + resolvedScope + "; normalizing system=" + isSystem);
                }
                spec.setSystem(isSystem);
                if (DslFilter.SCOPE_ROW_PERMISSION.equals(resolvedScope)
                        && !isBlank(spec.getExpression())
                        && !spec.getExpression().contains(":user.")) {
                    warnings.add(prefix + " has scope=ROW_PERMISSION without a ':user.<key>' context parameter");
                }
            }
            doc.getFilters().add(spec);
        }
    }

    private void parseSynonyms(Map<String, Object> root,
                               SemanticModelDocument doc,
                               List<String> errors) {
        List<Map<String, Object>> items = getMapList(root, "synonyms", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "synonyms[" + i + "]";
            SynonymSpec spec = new SynonymSpec();
            spec.setSynonymText(getString(m, "synonymText", "synonym_text", "text"));
            spec.setObjectType(getString(m, "objectType", "object_type"));
            spec.setObjectCode(getString(m, "objectCode", "object_code"));
            spec.setStandardName(getString(m, "standardName", "standard_name"));
            spec.setDescription(getString(m, "description"));

            if (isBlank(spec.getSynonymText())) {
                errors.add(prefix + ".synonymText is required");
            } else if (spec.getSynonymText().trim().length() > 128) {
                errors.add(prefix + ".synonymText exceeds max length 128");
            }
            if (isBlank(spec.getObjectType())) {
                errors.add(prefix + ".objectType is required");
            } else {
                String normalized = spec.getObjectType().trim().toUpperCase(Locale.ROOT);
                if (!VALID_SYNONYM_OBJECT_TYPES.contains(normalized)) {
                    errors.add(prefix + ".objectType '" + spec.getObjectType()
                            + "' is invalid (allowed: " + VALID_SYNONYM_OBJECT_TYPES + ")");
                } else {
                    spec.setObjectType(normalized);
                }
            }
            if (isBlank(spec.getObjectCode())) {
                errors.add(prefix + ".objectCode is required");
            }
            if (!isBlank(spec.getSynonymText()) && !isBlank(spec.getObjectType()) && !isBlank(spec.getObjectCode())) {
                String composite = spec.getSynonymText().trim() + "|" + spec.getObjectType() + "|" + spec.getObjectCode().trim();
                if (!seen.add(composite)) {
                    errors.add(prefix + " duplicates synonym '" + composite + "'");
                }
            }
            doc.getSynonyms().add(spec);
        }
    }

    private void parseGoldenCases(Map<String, Object> root,
                                  SemanticModelDocument doc,
                                  List<String> errors) {
        List<Map<String, Object>> items = getMapList(root, "goldenCases", "golden_cases", errors);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> m = items.get(i);
            String prefix = "goldenCases[" + i + "]";
            GoldenCaseSpec spec = new GoldenCaseSpec();
            spec.setCode(getString(m, "code", "caseCode", "case_code"));
            spec.setQuestion(getString(m, "question"));
            spec.setIntent(getString(m, "intent"));
            Object rawDsl = firstNonNull(m, "dslJson", "dsl_json", "dsl");
            if (rawDsl instanceof String s) {
                spec.setDslJson(s.trim());
            } else if (rawDsl instanceof Map<?, ?> mapVal) {
                spec.setDslJson(JSON.toJSONString(mapVal));
            } else if (rawDsl != null) {
                errors.add(prefix + ".dslJson must be a JSON string or YAML object");
            }
            spec.setDescription(getString(m, "description"));
            spec.setSource(defaultIfBlank(getString(m, "source"), "YAML"));

            validateRequiredCode(spec.getCode(), prefix + ".code", seen, errors);
            if (isBlank(spec.getQuestion())) {
                errors.add(prefix + ".question is required");
            }
            if (isBlank(spec.getDslJson())) {
                errors.add(prefix + ".dslJson is required");
            } else {
                validateGoldenCaseDslJson(prefix, spec.getDslJson(), errors);
            }
            doc.getGoldenCases().add(spec);
        }
    }

    private void validateGoldenCaseDslJson(String prefix, String dslJson, List<String> errors) {
        try {
            Object parsed = JSON.parse(dslJson);
            if (!(parsed instanceof JSONObject obj) || obj.isEmpty()) {
                errors.add(prefix + ".dslJson must be a non-empty JSON object");
                return;
            }
            SemanticQueryDSL dsl = JSON.parseObject(dslJson, SemanticQueryDSL.class);
            if (dsl == null || (isBlank(dsl.getEntity()) && dsl.resolveMetrics().isEmpty())) {
                errors.add(prefix + ".dslJson must define at least 'entity' or 'metric'/'metrics'");
            }
        } catch (Exception e) {
            errors.add(prefix + ".dslJson is not valid SemanticQueryDSL JSON: " + e.getMessage());
        }
    }

    private void validateCrossReferences(SemanticModelDocument doc,
                                         List<String> errors,
                                         List<String> warnings) {
        Set<String> datasourceCodes = new LinkedHashSet<>();
        datasourceCodes.add(SemanticModelYamlModels.DEFAULT_DATASOURCE);
        for (DataSourceSpec ds : doc.getDatasources()) {
            if (!isBlank(ds.getCode())) {
                datasourceCodes.add(ds.getCode().trim());
            }
        }

        Set<String> entityCodes = new LinkedHashSet<>();
        for (EntitySpec e : doc.getEntities()) {
            if (!isBlank(e.getCode())) {
                entityCodes.add(e.getCode().trim());
            }
            if (!isBlank(e.getDatasource()) && !datasourceCodes.contains(e.getDatasource().trim())) {
                warnings.add("entity '" + e.getCode() + "' references datasource '" + e.getDatasource()
                        + "' not declared in this YAML document (assumed to exist in dsl_datasource)");
            }
        }

        Set<String> attributeKeys = new LinkedHashSet<>();
        Set<String> attributeCodes = new LinkedHashSet<>();
        for (int i = 0; i < doc.getAttributes().size(); i++) {
            AttributeSpec attr = doc.getAttributes().get(i);
            if (!isBlank(attr.getEntityCode()) && !entityCodes.contains(attr.getEntityCode().trim())) {
                errors.add("attributes[" + i + "] ('" + attr.getCode() + "') references unknown entityCode '"
                        + attr.getEntityCode() + "'");
            }
            if (!isBlank(attr.getEntityCode()) && !isBlank(attr.getCode())) {
                attributeKeys.add(attr.getEntityCode().trim() + "." + attr.getCode().trim());
                attributeCodes.add(attr.getCode().trim());
            }
        }

        for (int i = 0; i < doc.getRelations().size(); i++) {
            RelationSpec rel = doc.getRelations().get(i);
            if (!isBlank(rel.getSourceEntity()) && !entityCodes.contains(rel.getSourceEntity().trim())) {
                errors.add("relations[" + i + "] ('" + rel.getCode() + "') references unknown sourceEntity '"
                        + rel.getSourceEntity() + "'");
            }
            if (!isBlank(rel.getTargetEntity()) && !entityCodes.contains(rel.getTargetEntity().trim())) {
                errors.add("relations[" + i + "] ('" + rel.getCode() + "') references unknown targetEntity '"
                        + rel.getTargetEntity() + "'");
            }
        }

        Set<String> metricCodes = new LinkedHashSet<>();
        for (int i = 0; i < doc.getMetrics().size(); i++) {
            MetricSpec metric = doc.getMetrics().get(i);
            if (!isBlank(metric.getCode())) {
                metricCodes.add(metric.getCode().trim());
            }
            if (!isBlank(metric.getEntityCode()) && !entityCodes.contains(metric.getEntityCode().trim())) {
                errors.add("metrics[" + i + "] ('" + metric.getCode() + "') references unknown entityCode '"
                        + metric.getEntityCode() + "'");
            }
            if (metric.getDependentEntities() != null) {
                for (String dep : metric.getDependentEntities()) {
                    if (!isBlank(dep) && !entityCodes.contains(dep.trim())) {
                        errors.add("metrics[" + i + "] ('" + metric.getCode()
                                + "') references unknown dependentEntity '" + dep + "'");
                    }
                }
            }
        }

        Set<String> dimensionCodes = new LinkedHashSet<>();
        for (int i = 0; i < doc.getDimensions().size(); i++) {
            DimensionSpec dim = doc.getDimensions().get(i);
            if (!isBlank(dim.getCode())) {
                dimensionCodes.add(dim.getCode().trim());
            }
            if (!isBlank(dim.getEntityCode()) && !entityCodes.contains(dim.getEntityCode().trim())) {
                errors.add("dimensions[" + i + "] ('" + dim.getCode() + "') references unknown entityCode '"
                        + dim.getEntityCode() + "'");
            }
            if (!isBlank(dim.getAttributeCode()) && !attributeKeys.isEmpty()
                    && !isBlank(dim.getEntityCode())
                    && !attributeKeys.contains(dim.getEntityCode().trim() + "." + dim.getAttributeCode().trim())) {
                warnings.add("dimensions[" + i + "] ('" + dim.getCode() + "') references attributeCode '"
                        + dim.getAttributeCode() + "' not declared under entity '" + dim.getEntityCode() + "'");
            }
        }

        Set<String> dimValueCodes = new LinkedHashSet<>();
        for (int i = 0; i < doc.getDimensionValues().size(); i++) {
            DimensionValueSpec dv = doc.getDimensionValues().get(i);
            if (!isBlank(dv.getDimensionCode()) && !dimensionCodes.contains(dv.getDimensionCode().trim())) {
                errors.add("dimensionValues[" + i + "] ('" + dv.getValueCode()
                        + "') references unknown dimensionCode '" + dv.getDimensionCode() + "'");
            }
            if (!isBlank(dv.getValueCode())) {
                dimValueCodes.add(dv.getValueCode().trim());
            }
        }

        for (int i = 0; i < doc.getMetricDimensions().size(); i++) {
            MetricDimensionSpec md = doc.getMetricDimensions().get(i);
            if (!isBlank(md.getMetricCode()) && !metricCodes.contains(md.getMetricCode().trim())) {
                errors.add("metricDimensions[" + i + "] references unknown metricCode '" + md.getMetricCode() + "'");
            }
            if (!isBlank(md.getDimensionCode()) && !dimensionCodes.contains(md.getDimensionCode().trim())) {
                errors.add("metricDimensions[" + i + "] references unknown dimensionCode '" + md.getDimensionCode() + "'");
            }
        }

        Set<String> filterCodes = new LinkedHashSet<>();
        for (int i = 0; i < doc.getFilters().size(); i++) {
            FilterSpec filter = doc.getFilters().get(i);
            if (!isBlank(filter.getCode())) {
                filterCodes.add(filter.getCode().trim());
            }
            if (!isBlank(filter.getEntityCode()) && !entityCodes.contains(filter.getEntityCode().trim())) {
                errors.add("filters[" + i + "] ('" + filter.getCode() + "') references unknown entityCode '"
                        + filter.getEntityCode() + "'");
            }
            if (!isBlank(filter.getAttributeCode()) && !attributeKeys.isEmpty()
                    && !isBlank(filter.getEntityCode())
                    && !attributeKeys.contains(filter.getEntityCode().trim() + "." + filter.getAttributeCode().trim())) {
                warnings.add("filters[" + i + "] ('" + filter.getCode() + "') references attributeCode '"
                        + filter.getAttributeCode() + "' not declared under entity '" + filter.getEntityCode() + "'");
            }
        }

        for (int i = 0; i < doc.getSynonyms().size(); i++) {
            SynonymSpec syn = doc.getSynonyms().get(i);
            if (isBlank(syn.getObjectType()) || isBlank(syn.getObjectCode())) {
                continue;
            }
            String code = syn.getObjectCode().trim();
            boolean missing = switch (syn.getObjectType()) {
                case "ENTITY" -> !entityCodes.isEmpty() && !entityCodes.contains(code);
                case "METRIC" -> !metricCodes.isEmpty() && !metricCodes.contains(code);
                case "DIMENSION" -> !dimensionCodes.isEmpty() && !dimensionCodes.contains(code);
                case "FILTER" -> !filterCodes.isEmpty() && !filterCodes.contains(code);
                case "ATTRIBUTE" -> !attributeCodes.isEmpty() && !attributeCodes.contains(code);
                case "DIMENSION_VALUE" -> !dimValueCodes.isEmpty() && !dimValueCodes.contains(code);
                default -> false;
            };
            if (missing) {
                errors.add("synonyms[" + i + "] ('" + syn.getSynonymText() + "') references unknown "
                        + syn.getObjectType() + " '" + code + "'");
            }
        }

        for (int i = 0; i < doc.getGoldenCases().size(); i++) {
            GoldenCaseSpec gc = doc.getGoldenCases().get(i);
            if (isBlank(gc.getDslJson())) {
                continue;
            }
            try {
                SemanticQueryDSL dsl = JSON.parseObject(gc.getDslJson(), SemanticQueryDSL.class);
                if (dsl == null) {
                    continue;
                }
                if (!isBlank(dsl.getEntity()) && !entityCodes.isEmpty() && !entityCodes.contains(dsl.getEntity().trim())) {
                    warnings.add("goldenCases[" + i + "] ('" + gc.getCode() + "') references entity '"
                            + dsl.getEntity() + "' not declared in this YAML document");
                }
                if (!metricCodes.isEmpty()) {
                    for (String mCode : dsl.resolveMetrics()) {
                        if (!metricCodes.contains(mCode)) {
                            warnings.add("goldenCases[" + i + "] ('" + gc.getCode() + "') references metric '"
                                    + mCode + "' not declared in this YAML document");
                        }
                    }
                }
            } catch (Exception ignored) {
                // Already recorded in parseGoldenCases
            }
        }
    }

    // =========================================================================
    // Transactional Idempotent UPSERT to data_agent.dsl_*
    // =========================================================================

    private Map<String, Integer> executeInTransaction(java.util.function.Supplier<Map<String, Integer>> work) {
        if (transactionManager == null) {
            return work.get();
        }
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Map<String, Integer> result = tx.execute(status -> work.get());
        return result != null ? result : initZeroCounts();
    }

    private Map<String, Integer> upsertDocument(SemanticModelDocument doc) {
        long now = System.currentTimeMillis();
        Map<String, Integer> counts = initZeroCounts();

        int dsCount = 0;
        for (DataSourceSpec ds : doc.getDatasources()) {
            dsCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_DATASOURCE_SQL,
                    ds.getCode().trim(),
                    ds.getName().trim(),
                    defaultIfBlank(ds.getDialect(), "postgresql"),
                    ds.getJdbcUrl().trim(),
                    trimToNull(ds.getUsername()),
                    trimToNull(ds.getPassword()),
                    trimToNull(ds.getDriverClassName()),
                    !Boolean.FALSE.equals(ds.getReadOnly()),
                    ds.getMaxPoolSize() != null ? ds.getMaxPoolSize() : 10,
                    ds.getStatementTimeoutMs() != null ? ds.getStatementTimeoutMs() : 10000,
                    ds.getMaxRows() != null ? ds.getMaxRows() : 500,
                    trimToNull(ds.getDescription()),
                    !Boolean.FALSE.equals(ds.getEnabled()),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("datasources", dsCount);

        int entityCount = 0;
        for (EntitySpec e : doc.getEntities()) {
            entityCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_ENTITY_SQL,
                    e.getCode().trim(),
                    e.getName().trim(),
                    defaultIfBlank(e.getType(), "ENTITY"),
                    defaultIfBlank(e.getDatasource(), SemanticModelYamlModels.DEFAULT_DATASOURCE),
                    defaultIfBlank(e.getDomain(), doc.getDomain()),
                    e.getPhysicalTable().trim(),
                    trimToNull(e.getPrimaryKey()),
                    trimToNull(e.getDefaultTimeColumn()),
                    trimToNull(e.getDescription()),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("entities", entityCount);

        int attrCount = 0;
        for (AttributeSpec a : doc.getAttributes()) {
            attrCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_ATTRIBUTE_SQL,
                    a.getEntityCode().trim(),
                    a.getCode().trim(),
                    a.getName().trim(),
                    a.getPhysicalColumn().trim(),
                    trimToNull(a.getDataType()),
                    defaultIfBlank(a.getType(), "ATTRIBUTE"),
                    trimToNull(a.getDescription()),
                    !Boolean.FALSE.equals(a.getQueryable()),
                    Boolean.TRUE.equals(a.getAggregatable()),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("attributes", attrCount);

        int relCount = 0;
        for (RelationSpec r : doc.getRelations()) {
            relCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_RELATION_SQL,
                    r.getCode().trim(),
                    r.getSourceEntity().trim(),
                    r.getTargetEntity().trim(),
                    r.getRelationType().trim().toUpperCase(Locale.ROOT),
                    defaultIfBlank(r.getJoinType(), "LEFT JOIN"),
                    r.getJoinCondition().trim(),
                    trimToNull(r.getTableAlias()),
                    r.getPriority() != null ? r.getPriority() : 0,
                    trimToNull(r.getDescription()),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("relations", relCount);

        int metricCount = 0;
        for (MetricSpec m : doc.getMetrics()) {
            String depEntities = joinDependentEntities(m.getDependentEntities());
            metricCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_METRIC_SQL,
                    m.getCode().trim(),
                    m.getName().trim(),
                    defaultIfBlank(m.getType(), "STATISTICS"),
                    m.getEntityCode().trim(),
                    trimToNull(m.getAggregationType()),
                    m.getExpression().trim(),
                    trimToNull(m.getFilterExpression()),
                    depEntities,
                    trimToNull(m.getUnit()),
                    m.getPrecisionValue(),
                    defaultIfBlank(m.getResultType(), "NUMBER"),
                    defaultIfBlank(m.getPolarity(), "POSITIVE").toUpperCase(Locale.ROOT),
                    trimToNull(m.getNumeratorExpression()),
                    trimToNull(m.getDenominatorExpression()),
                    trimToNull(m.getDescription()),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("metrics", metricCount);

        int dimCount = 0;
        for (DimensionSpec d : doc.getDimensions()) {
            dimCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_DIMENSION_SQL,
                    d.getCode().trim(),
                    d.getName().trim(),
                    d.getEntityCode().trim(),
                    trimToNull(d.getAttributeCode()),
                    defaultIfBlank(d.getType(), "ATTRIBUTE"),
                    d.getPhysicalColumn().trim(),
                    trimToNull(d.getDescription()),
                    !Boolean.FALSE.equals(d.getQueryable()),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("dimensions", dimCount);

        int dvCount = 0;
        for (DimensionValueSpec dv : doc.getDimensionValues()) {
            dvCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_DIMENSION_VALUE_SQL,
                    dv.getDimensionCode().trim(),
                    dv.getValueCode().trim(),
                    dv.getValueName().trim(),
                    dv.getPhysicalValue().trim(),
                    trimToNull(dv.getDescription()),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("dimensionValues", dvCount);

        int mdCount = 0;
        for (MetricDimensionSpec md : doc.getMetricDimensions()) {
            mdCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_METRIC_DIMENSION_SQL,
                    md.getMetricCode().trim(),
                    md.getDimensionCode().trim(),
                    defaultIfBlank(md.getRelationType(), "GROUP"),
                    trimToNull(md.getDescription()),
                    Boolean.TRUE.equals(md.getRequired()),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("metricDimensions", mdCount);

        int filterCount = 0;
        for (FilterSpec f : doc.getFilters()) {
            String scope = defaultIfBlank(f.getScope(), DslFilter.SCOPE_NAMED).toUpperCase(Locale.ROOT);
            boolean isSystem = DslFilter.SCOPE_SYSTEM.equals(scope);
            filterCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_FILTER_SQL,
                    f.getCode().trim(),
                    trimToNull(f.getName()),
                    f.getEntityCode().trim(),
                    trimToNull(f.getAttributeCode()),
                    trimToNull(f.getOperatorType()),
                    scope,
                    f.getExpression().trim(),
                    trimToNull(f.getDescription()),
                    isSystem,
                    ACTOR, now, ACTOR, now));
        }
        counts.put("filters", filterCount);

        int synCount = 0;
        for (SynonymSpec s : doc.getSynonyms()) {
            synCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_SYNONYM_SQL,
                    s.getSynonymText().trim(),
                    s.getObjectType().trim().toUpperCase(Locale.ROOT),
                    s.getObjectCode().trim(),
                    trimToNull(s.getStandardName()),
                    trimToNull(s.getDescription()),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("synonyms", synCount);

        int gcCount = 0;
        for (GoldenCaseSpec gc : doc.getGoldenCases()) {
            gcCount += normalizeAffected(metaJdbcTemplate.update(
                    UPSERT_GOLDEN_CASE_SQL,
                    gc.getCode().trim(),
                    gc.getQuestion().trim(),
                    trimToNull(gc.getIntent()),
                    gc.getDslJson().trim(),
                    trimToNull(gc.getDescription()),
                    defaultIfBlank(gc.getSource(), "YAML"),
                    ACTOR, now, ACTOR, now));
        }
        counts.put("goldenCases", gcCount);

        return counts;
    }

    // =========================================================================
    // Export Mapping Helpers
    // =========================================================================

    private Map<String, Object> toDataSourceMap(DslDataSource ds) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "code", ds.getDatasourceCode());
        putIfNotNull(map, "name", ds.getDatasourceName());
        putIfNotNull(map, "dialect", defaultIfBlank(ds.getDialect(), "postgresql"));
        putIfNotNull(map, "jdbcUrl", ds.getJdbcUrl());
        putIfNotBlank(map, "username", ds.getUsername());
        String maskedPwd = maskDatasourcePassword(ds.getDatasourceCode(), ds.getPassword());
        putIfNotBlank(map, "password", maskedPwd);
        putIfNotBlank(map, "driverClassName", ds.getDriverClassName());
        map.put("readOnly", !Boolean.FALSE.equals(ds.getReadOnly()));
        if (ds.getMaxPoolSize() != null) {
            map.put("maxPoolSize", ds.getMaxPoolSize());
        }
        if (ds.getStatementTimeoutMs() != null) {
            map.put("statementTimeoutMs", ds.getStatementTimeoutMs());
        }
        if (ds.getMaxRows() != null) {
            map.put("maxRows", ds.getMaxRows());
        }
        putIfNotBlank(map, "description", ds.getDescription());
        map.put("enabled", !Boolean.FALSE.equals(ds.getIsEnabled()));
        return map;
    }

    static String maskDatasourcePassword(String datasourceCode, String rawPassword) {
        if (rawPassword == null || rawPassword.isBlank()) {
            return null;
        }
        String trimmed = rawPassword.trim();
        if (ENV_PLACEHOLDER_PATTERN.matcher(trimmed).matches()) {
            return trimmed;
        }
        String normalizedCode = isBlank(datasourceCode)
                ? "DEFAULT"
                : datasourceCode.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_");
        return "${DATASOURCE_" + normalizedCode + "_PASSWORD}";
    }

    private Map<String, Object> toEntityMap(DslEntity e, String docDomain) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "code", e.getEntityCode());
        putIfNotNull(map, "name", e.getEntityName());
        putIfNotBlank(map, "type", defaultIfBlank(e.getEntityType(), "ENTITY"));
        putIfNotBlank(map, "datasource", e.resolvedDatasourceCode());
        if (!e.resolvedDomainCode().equalsIgnoreCase(docDomain)) {
            map.put("domain", e.resolvedDomainCode());
        }
        putIfNotNull(map, "physicalTable", e.getPhysicalTable());
        putIfNotBlank(map, "primaryKey", e.getPrimaryKey());
        putIfNotBlank(map, "defaultTimeColumn", e.getDefaultTimeColumn());
        putIfNotBlank(map, "description", e.getDescription());
        return map;
    }

    private Map<String, Object> toAttributeMap(DslAttribute a) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "entityCode", a.getEntityCode());
        putIfNotNull(map, "code", a.getAttributeCode());
        putIfNotNull(map, "name", a.getAttributeName());
        putIfNotNull(map, "physicalColumn", a.getPhysicalColumn());
        putIfNotBlank(map, "dataType", a.getDataType());
        putIfNotBlank(map, "type", defaultIfBlank(a.getAttributeType(), "ATTRIBUTE"));
        map.put("queryable", !Boolean.FALSE.equals(a.getIsQueryable()));
        map.put("aggregatable", Boolean.TRUE.equals(a.getIsAggregatable()));
        putIfNotBlank(map, "description", a.getDescription());
        return map;
    }

    private Map<String, Object> toRelationMap(DslRelation r) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "code", r.getRelationCode());
        putIfNotNull(map, "sourceEntity", r.getSourceEntity());
        putIfNotNull(map, "targetEntity", r.getTargetEntity());
        putIfNotNull(map, "relationType", r.getRelationType());
        putIfNotBlank(map, "joinType", defaultIfBlank(r.getJoinType(), "LEFT JOIN"));
        putIfNotNull(map, "joinCondition", r.getJoinCondition());
        putIfNotBlank(map, "tableAlias", r.getTableAlias());
        if (r.getPriority() != null) {
            map.put("priority", r.getPriority());
        }
        putIfNotBlank(map, "description", r.getDescription());
        return map;
    }

    private Map<String, Object> toMetricMap(DslMetric m) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "code", m.getMetricCode());
        putIfNotNull(map, "name", m.getMetricName());
        putIfNotBlank(map, "type", defaultIfBlank(m.getMetricType(), "STATISTICS"));
        putIfNotNull(map, "entityCode", m.getEntityCode());
        putIfNotBlank(map, "aggregationType", m.getAggregationType());
        putIfNotNull(map, "expression", m.getExpression());
        putIfNotBlank(map, "filterExpression", m.getFilterExpression());
        List<String> deps = splitCommaList(m.getDependentEntities());
        if (!deps.isEmpty()) {
            map.put("dependentEntities", deps);
        }
        putIfNotBlank(map, "unit", m.getUnit());
        if (m.getPrecisionValue() != null) {
            map.put("precisionValue", m.getPrecisionValue());
        }
        putIfNotBlank(map, "resultType", defaultIfBlank(m.getResultType(), "NUMBER"));
        map.put("polarity", m.resolvedPolarity());
        putIfNotBlank(map, "numeratorExpression", m.getNumeratorExpression());
        putIfNotBlank(map, "denominatorExpression", m.getDenominatorExpression());
        putIfNotBlank(map, "description", m.getDescription());
        return map;
    }

    private Map<String, Object> toDimensionMap(DslDimension d) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "code", d.getDimensionCode());
        putIfNotNull(map, "name", d.getDimensionName());
        putIfNotNull(map, "entityCode", d.getEntityCode());
        putIfNotBlank(map, "attributeCode", d.getAttributeCode());
        putIfNotBlank(map, "type", defaultIfBlank(d.getDimensionType(), "ATTRIBUTE"));
        putIfNotNull(map, "physicalColumn", d.getPhysicalColumn());
        map.put("queryable", !Boolean.FALSE.equals(d.getIsQueryable()));
        putIfNotBlank(map, "description", d.getDescription());
        return map;
    }

    private Map<String, Object> toDimensionValueMap(DslDimensionValue dv) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "dimensionCode", dv.getDimensionCode());
        putIfNotNull(map, "valueCode", dv.getValueCode());
        putIfNotNull(map, "valueName", dv.getValueName());
        putIfNotNull(map, "physicalValue", dv.getPhysicalValue());
        putIfNotBlank(map, "description", dv.getDescription());
        return map;
    }

    private Map<String, Object> toMetricDimensionMap(DslMetricDimension md) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "metricCode", md.getMetricCode());
        putIfNotNull(map, "dimensionCode", md.getDimensionCode());
        putIfNotBlank(map, "relationType", defaultIfBlank(md.getRelationType(), "GROUP"));
        map.put("required", Boolean.TRUE.equals(md.getIsRequired()));
        putIfNotBlank(map, "description", md.getDescription());
        return map;
    }

    private Map<String, Object> toFilterMap(DslFilter f) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "code", f.getFilterCode());
        putIfNotBlank(map, "name", f.getFilterName());
        putIfNotNull(map, "entityCode", f.getEntityCode());
        putIfNotBlank(map, "attributeCode", f.getAttributeCode());
        putIfNotBlank(map, "operatorType", f.getOperatorType());
        map.put("scope", f.resolvedScope());
        putIfNotNull(map, "expression", f.getExpression());
        putIfNotBlank(map, "description", f.getDescription());
        return map;
    }

    private Map<String, Object> toSynonymMap(DslSynonym s) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "synonymText", s.getSynonymText());
        putIfNotNull(map, "objectType", s.getObjectType());
        putIfNotNull(map, "objectCode", s.getObjectCode());
        putIfNotBlank(map, "standardName", s.getStandardName());
        putIfNotBlank(map, "description", s.getDescription());
        return map;
    }

    private Map<String, Object> toGoldenCaseMap(DslGoldenCase gc) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, "code", gc.getCaseCode());
        putIfNotNull(map, "question", gc.getQuestion());
        putIfNotBlank(map, "intent", gc.getIntent());
        putIfNotNull(map, "dslJson", gc.getDslJson());
        putIfNotBlank(map, "description", gc.getDescription());
        putIfNotBlank(map, "source", defaultIfBlank(gc.getSource(), "MANUAL"));
        return map;
    }

    private boolean synonymBelongsToScope(DslSynonym s,
                                          Set<String> entityCodes,
                                          Set<String> attributeCodes,
                                          Set<String> metricCodes,
                                          Set<String> dimensionCodes,
                                          Set<String> dimValueCodes,
                                          Set<String> filterCodes) {
        String type = s.getObjectType().trim().toUpperCase(Locale.ROOT);
        String code = s.getObjectCode().trim();
        return switch (type) {
            case "ENTITY" -> entityCodes.contains(code);
            case "ATTRIBUTE" -> attributeCodes.contains(code);
            case "METRIC" -> metricCodes.contains(code);
            case "DIMENSION" -> dimensionCodes.contains(code);
            case "DIMENSION_VALUE" -> dimValueCodes.contains(code);
            case "FILTER" -> filterCodes.contains(code);
            default -> false;
        };
    }

    private boolean goldenCaseBelongsToScope(DslGoldenCase gc,
                                             Set<String> entityCodes,
                                             Set<String> metricCodes) {
        if (isBlank(gc.getDslJson())) {
            return false;
        }
        try {
            SemanticQueryDSL dsl = JSON.parseObject(gc.getDslJson(), SemanticQueryDSL.class);
            if (dsl == null) {
                return false;
            }
            if (!isBlank(dsl.getEntity()) && entityCodes.contains(dsl.getEntity().trim())) {
                return true;
            }
            for (String m : dsl.resolveMetrics()) {
                if (metricCodes.contains(m)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    // =========================================================================
    // General Parsing & Validation Utilities
    // =========================================================================

    private static void validateRequiredCode(String code,
                                             String fieldPath,
                                             Set<String> seen,
                                             List<String> errors) {
        if (isBlank(code)) {
            errors.add(fieldPath + " is required");
            return;
        }
        String trimmed = code.trim();
        if (!CODE_PATTERN.matcher(trimmed).matches()) {
            errors.add(fieldPath + " '" + trimmed + "' has invalid code format (must match ^[a-zA-Z_][a-zA-Z0-9_-]{0,63}$)");
            return;
        }
        if (!seen.add(trimmed)) {
            errors.add(fieldPath + " duplicates code '" + trimmed + "'");
        }
    }

    private static List<Map<String, Object>> getMapList(Map<String, Object> root,
                                                        String key,
                                                        List<String> errors) {
        return getMapList(root, key, null, errors);
    }

    private static List<Map<String, Object>> getMapList(Map<String, Object> root,
                                                        String primaryKey,
                                                        @Nullable String fallbackKey,
                                                        List<String> errors) {
        Object raw = root.containsKey(primaryKey)
                ? root.get(primaryKey)
                : (fallbackKey != null ? root.get(fallbackKey) : null);
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            errors.add("Section '" + primaryKey + "' must be a YAML list");
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Object elem = list.get(i);
            if (!(elem instanceof Map<?, ?> map)) {
                errors.add(primaryKey + "[" + i + "] must be a YAML mapping object");
                continue;
            }
            result.add(toStringKeyMap(map));
        }
        return result;
    }

    private static Map<String, Object> toStringKeyMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() != null) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return out;
    }

    private static Object firstNonNull(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            if (map.containsKey(key) && map.get(key) != null) {
                return map.get(key);
            }
        }
        return null;
    }

    private static String getString(Map<String, Object> map, String... keys) {
        Object val = firstNonNull(map, keys);
        if (val == null) {
            return null;
        }
        String s = String.valueOf(val);
        return s.isBlank() ? null : s.trim();
    }

    private static Boolean getNullableBoolean(Map<String, Object> map, String... keys) {
        Object val = firstNonNull(map, keys);
        if (val == null) {
            return null;
        }
        if (val instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(val).trim());
    }

    private static boolean getBoolean(Map<String, Object> map, boolean defaultVal, String... keys) {
        Boolean parsed = getNullableBoolean(map, keys);
        return parsed != null ? parsed : defaultVal;
    }

    private static Integer getInteger(Map<String, Object> map, Integer defaultVal, String... keys) {
        Object val = firstNonNull(map, keys);
        if (val == null) {
            return defaultVal;
        }
        if (val instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(val).trim());
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }

    private static List<String> parseStringList(Map<String, Object> map, String... keys) {
        Object val = firstNonNull(map, keys);
        if (val == null) {
            return new ArrayList<>();
        }
        if (val instanceof Collection<?> col) {
            List<String> out = new ArrayList<>();
            for (Object item : col) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item).trim());
                }
            }
            return out;
        }
        return splitCommaList(String.valueOf(val));
    }

    private static List<String> splitCommaList(String csv) {
        if (isBlank(csv)) {
            return new ArrayList<>();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static String joinDependentEntities(List<String> deps) {
        if (deps == null || deps.isEmpty()) {
            return null;
        }
        List<String> cleaned = deps.stream()
                .filter(s -> !isBlank(s))
                .map(String::trim)
                .distinct()
                .toList();
        return cleaned.isEmpty() ? null : String.join(",", cleaned);
    }

    private static Map<String, Integer> initZeroCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("datasources", 0);
        counts.put("entities", 0);
        counts.put("attributes", 0);
        counts.put("relations", 0);
        counts.put("metrics", 0);
        counts.put("dimensions", 0);
        counts.put("dimensionValues", 0);
        counts.put("metricDimensions", 0);
        counts.put("filters", 0);
        counts.put("synonyms", 0);
        counts.put("goldenCases", 0);
        return counts;
    }

    private static int normalizeAffected(int rows) {
        return Math.max(0, rows);
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object val) {
        if (val != null) {
            map.put(key, val);
        }
    }

    private static void putIfNotBlank(Map<String, Object> map, String key, String val) {
        if (!isBlank(val)) {
            map.put(key, val.trim());
        }
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String trimToNull(String s) {
        return isBlank(s) ? null : s.trim();
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static String defaultIfBlank(String s, String def) {
        return isBlank(s) ? def : s.trim();
    }

    private record ParseOutcome(SemanticModelDocument document, YamlValidationResult result) {
    }
}
