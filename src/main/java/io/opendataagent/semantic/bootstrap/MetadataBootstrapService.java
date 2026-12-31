package io.opendataagent.semantic.bootstrap;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.agent.DataAgentModelRouter;
import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.mapper.dsl.DslAttributeMapper;
import io.opendataagent.mapper.dsl.DslDimensionMapper;
import io.opendataagent.mapper.dsl.DslDimensionValueMapper;
import io.opendataagent.mapper.dsl.DslEntityMapper;
import io.opendataagent.mapper.dsl.DslMetricMapper;
import io.opendataagent.mapper.dsl.DslRelationMapper;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslRelation;
import io.opendataagent.semantic.bootstrap.MetadataBootstrapModels.BootstrapApplyResult;
import io.opendataagent.semantic.bootstrap.MetadataBootstrapModels.BootstrapDraft;
import io.opendataagent.semantic.bootstrap.MetadataBootstrapModels.BootstrapRequest;
import io.opendataagent.semantic.seed.DslEmbeddingSeedService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Cold-start semantic metadata auto-modeling (bootstrap) service for PostgreSQL business schemas.
 * <p>
 * Scans {@code pg_catalog} / {@code information_schema} via the read-only business datasource (supporting
 * base tables, partitioned tables, views, and materialized views) to generate a deterministic {@link BootstrapDraft}
 * (entities, attributes, FK relations, enum dimensions &amp; values, and basic count/sum metrics), with optional
 * best-effort fast-LLM naming/description enrichment and idempotent persistence into {@code dsl_*} metadata tables.
 */
@Slf4j
@Service
public class MetadataBootstrapService {

    static final String CREATOR = "metadata-bootstrap";
    static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    private static final int MAX_ENUM_COLUMN_LENGTH = 64;
    private static final int MAX_ENUM_VALUE_LENGTH = 100;
    private static final Duration LLM_ENRICH_TIMEOUT = Duration.ofSeconds(20);

    private static final Set<String> SKIPPED_DATA_TYPES = Set.of(
            "bytea", "json", "jsonb", "xml", "tsvector", "tsquery", "pg_lsn", "array"
    );
    private static final Set<String> SKIPPED_UDT_NAMES = Set.of(
            "bytea", "json", "jsonb", "xml", "tsvector", "tsquery", "vector", "geometry", "geography"
    );
    private static final Set<String> INTEGER_DATA_TYPES = Set.of(
            "smallint", "integer", "bigint", "int2", "int4", "int8", "smallserial", "serial", "bigserial"
    );
    private static final Set<String> DECIMAL_DATA_TYPES = Set.of(
            "numeric", "decimal", "real", "double precision", "float4", "float8", "money"
    );
    private static final Set<String> STRING_DATA_TYPES = Set.of(
            "character varying", "varchar", "character", "char", "bpchar", "text"
    );
    private static final Set<String> DATE_TIME_DATA_TYPES = Set.of(
            "date", "timestamp", "timestamp without time zone", "timestamp with time zone",
            "timestamptz", "datetime"
    );
    private static final Set<String> SUM_METRIC_TOKENS = Set.of(
            "qty", "quantity", "amount", "amt", "cost", "price", "revenue", "sales",
            "fee", "expense", "profit", "duration", "minutes", "minute",
            "seconds", "second", "hours", "hour", "downtime"
    );
    private static final Set<String> ENUM_EXCLUDED_TOKENS = Set.of(
            "id", "pk", "code", "no", "num", "number", "email", "mail", "phone", "mobile",
            "tel", "name", "url", "uri", "link", "path", "remark", "remarks", "desc",
            "description", "comment", "note", "notes", "memo", "password", "passwd", "pwd",
            "secret", "token", "hash", "address", "addr", "uuid", "guid"
    );
    private static final Set<String> GENERIC_DIMENSION_COLUMNS = Set.of(
            "status", "state", "type", "category", "level", "grade", "stage", "mode", "flag", "kind"
    );

    static final String SQL_TABLES = """
            SELECT c.relname AS table_name,
                   CASE c.relkind
                       WHEN 'r' THEN 'BASE TABLE'
                       WHEN 'p' THEN 'BASE TABLE'
                       WHEN 'v' THEN 'VIEW'
                       WHEN 'm' THEN 'MATERIALIZED VIEW'
                   END AS table_type,
                   d.description AS table_comment
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            LEFT JOIN pg_catalog.pg_description d
              ON d.objoid = c.oid
             AND d.classoid = 'pg_catalog.pg_class'::regclass
             AND d.objsubid = 0
            WHERE n.nspname = ?
              AND c.relkind IN ('r', 'p', 'v', 'm')
            ORDER BY CASE WHEN c.relkind IN ('r', 'p') THEN 0 ELSE 1 END, c.relname
            """;

    static final String SQL_COLUMNS = """
            SELECT cls.relname AS table_name,
                   a.attname AS column_name,
                   CASE
                       WHEN COALESCE(bt.typcategory, t.typcategory) = 'A' THEN 'ARRAY'
                       ELSE pg_catalog.format_type(COALESCE(bt.oid, a.atttypid), NULL)
                   END AS data_type,
                   COALESCE(bt.typname, t.typname) AS udt_name,
                   CASE
                       WHEN COALESCE(bt.typname, t.typname) IN ('varchar', 'bpchar')
                            AND (CASE WHEN t.typtype = 'd' THEN t.typtypmod ELSE a.atttypmod END) > 4
                       THEN (CASE WHEN t.typtype = 'd' THEN t.typtypmod ELSE a.atttypmod END) - 4
                       ELSE NULL
                   END AS character_maximum_length,
                   CASE WHEN a.attnotnull THEN 'NO' ELSE 'YES' END AS is_nullable,
                   a.attnum AS ordinal_position,
                   d.description AS column_comment
            FROM pg_catalog.pg_class cls
            JOIN pg_catalog.pg_namespace n ON n.oid = cls.relnamespace
            JOIN pg_catalog.pg_attribute a ON a.attrelid = cls.oid
            JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            LEFT JOIN pg_catalog.pg_type bt ON t.typtype = 'd' AND bt.oid = t.typbasetype
            LEFT JOIN pg_catalog.pg_description d
              ON d.objoid = cls.oid
             AND d.classoid = 'pg_catalog.pg_class'::regclass
             AND d.objsubid = a.attnum
            WHERE n.nspname = ?
              AND cls.relkind IN ('r', 'p', 'v', 'm')
              AND a.attnum > 0
              AND NOT a.attisdropped
            ORDER BY cls.relname, a.attnum
            """;

    static final String SQL_PRIMARY_KEYS = """
            SELECT kcu.table_name,
                   kcu.column_name,
                   kcu.ordinal_position
            FROM information_schema.table_constraints tc
            JOIN information_schema.key_column_usage kcu
              ON tc.constraint_name = kcu.constraint_name
             AND tc.table_schema = kcu.table_schema
             AND tc.table_name = kcu.table_name
            WHERE tc.table_schema = ?
              AND tc.constraint_type = 'PRIMARY KEY'
            ORDER BY kcu.table_name, kcu.ordinal_position
            """;

    static final String SQL_FOREIGN_KEYS = """
            SELECT con.conname AS constraint_name,
                   src_tbl.relname AS source_table,
                   src_col.attname AS source_column,
                   tgt_ns.nspname AS target_schema,
                   tgt_tbl.relname AS target_table,
                   tgt_col.attname AS target_column
            FROM pg_catalog.pg_constraint con
            JOIN pg_catalog.pg_class src_tbl ON src_tbl.oid = con.conrelid
            JOIN pg_catalog.pg_namespace src_ns ON src_ns.oid = src_tbl.relnamespace
            JOIN pg_catalog.pg_class tgt_tbl ON tgt_tbl.oid = con.confrelid
            JOIN pg_catalog.pg_namespace tgt_ns ON tgt_ns.oid = tgt_tbl.relnamespace
            JOIN unnest(con.conkey, con.confkey) WITH ORDINALITY AS cols(src_attnum, tgt_attnum, ord) ON true
            JOIN pg_catalog.pg_attribute src_col ON src_col.attrelid = src_tbl.oid AND src_col.attnum = cols.src_attnum
            JOIN pg_catalog.pg_attribute tgt_col ON tgt_col.attrelid = tgt_tbl.oid AND tgt_col.attnum = cols.tgt_attnum
            WHERE con.contype = 'f'
              AND src_ns.nspname = ?
            ORDER BY src_tbl.relname, con.conname, cols.ord
            """;

    private static final String INSERT_ENTITY_SQL = """
            INSERT INTO dsl_entity (
                entity_code, entity_name, entity_type, datasource_code, domain_code,
                physical_table, primary_key, default_time_column, description,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (entity_code) DO NOTHING
            """;

    private static final String INSERT_ATTRIBUTE_SQL = """
            INSERT INTO dsl_attribute (
                entity_code, attribute_code, attribute_name, physical_column, data_type,
                attribute_type, description, is_queryable, is_aggregatable,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (entity_code, attribute_code) DO NOTHING
            """;

    private static final String INSERT_RELATION_SQL = """
            INSERT INTO dsl_relation (
                relation_code, source_entity, target_entity, relation_type, join_type,
                join_condition, table_alias, priority, description,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (relation_code) DO NOTHING
            """;

    private static final String INSERT_DIMENSION_SQL = """
            INSERT INTO dsl_dimension (
                dimension_code, dimension_name, entity_code, attribute_code,
                dimension_type, physical_column, description, is_queryable,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (dimension_code) DO NOTHING
            """;

    private static final String INSERT_DIMENSION_VALUE_SQL = """
            INSERT INTO dsl_dimension_value (
                dimension_code, value_code, value_name, physical_value, description,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (dimension_code, value_code) DO NOTHING
            """;

    private static final String INSERT_METRIC_SQL = """
            INSERT INTO dsl_metric (
                metric_code, metric_name, metric_type, entity_code, aggregation_type,
                expression, filter_expression, dependent_entities, unit, precision_value,
                result_type, description,
                is_deleted, creator, created_dt, last_editor, last_edited_dt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, ?, ?, ?)
            ON CONFLICT (metric_code) DO NOTHING
            """;

    private final BusinessDataSourceRouter dataSourceRouter;
    private final JdbcTemplate metaJdbcTemplate;
    private final DslEntityMapper dslEntityMapper;
    private final DslAttributeMapper dslAttributeMapper;
    private final DslRelationMapper dslRelationMapper;
    private final DslDimensionMapper dslDimensionMapper;
    private final DslDimensionValueMapper dslDimensionValueMapper;
    private final DslMetricMapper dslMetricMapper;
    private final DslEmbeddingSeedService embeddingSeedService;
    private final DataAgentModelRouter modelRouter;

    @Autowired
    public MetadataBootstrapService(
            BusinessDataSourceRouter dataSourceRouter,
            @Qualifier("jdbcTemplate") JdbcTemplate metaJdbcTemplate,
            DslEntityMapper dslEntityMapper,
            DslAttributeMapper dslAttributeMapper,
            DslRelationMapper dslRelationMapper,
            DslDimensionMapper dslDimensionMapper,
            DslDimensionValueMapper dslDimensionValueMapper,
            DslMetricMapper dslMetricMapper,
            @Nullable DslEmbeddingSeedService embeddingSeedService,
            @Nullable DataAgentModelRouter modelRouter) {
        this.dataSourceRouter = dataSourceRouter;
        this.metaJdbcTemplate = metaJdbcTemplate;
        this.dslEntityMapper = dslEntityMapper;
        this.dslAttributeMapper = dslAttributeMapper;
        this.dslRelationMapper = dslRelationMapper;
        this.dslDimensionMapper = dslDimensionMapper;
        this.dslDimensionValueMapper = dslDimensionValueMapper;
        this.dslMetricMapper = dslMetricMapper;
        this.embeddingSeedService = embeddingSeedService;
        this.modelRouter = modelRouter;
    }

    /**
     * Scans a PostgreSQL schema on the specified business datasource and produces an editable metadata draft.
     */
    public BootstrapDraft generateDraft(BootstrapRequest request) {
        BootstrapRequest req = request != null ? request : new BootstrapRequest();
        String datasourceCode = req.resolvedDatasourceCode();
        String schemaName = req.resolvedSchemaName();
        String domainCode = req.resolvedDomainCode();
        int maxEnumCardinality = req.resolvedMaxEnumCardinality();

        validateSafeIdentifier(schemaName, "schemaName");

        BootstrapDraft draft = new BootstrapDraft();
        draft.setDatasourceCode(datasourceCode);
        draft.setSchemaName(schemaName);
        draft.setDomainCode(domainCode);

        JdbcTemplate bizJdbc = dataSourceRouter.resolveJdbcTemplate(datasourceCode);
        if (bizJdbc == null) {
            throw new DataAgentException("无法解析业务数据源 JdbcTemplate: " + datasourceCode);
        }

        // 1. Scan tables/views + comments
        Map<String, TableMeta> tablesByName = scanTables(bizJdbc, schemaName, req, draft.getWarnings());
        if (tablesByName.isEmpty()) {
            draft.getWarnings().add(req.isIncludeViews()
                    ? "No eligible tables or views found in schema '" + schemaName + "'."
                    : "No eligible base tables found in schema '" + schemaName + "'.");
            return draft;
        }

        // 2. Scan columns + comments, primary keys, and foreign keys
        Map<String, List<ColumnMeta>> columnsByTable = scanColumns(bizJdbc, schemaName, tablesByName.keySet(), draft.getWarnings());
        Map<String, List<String>> pksByTable = scanPrimaryKeys(bizJdbc, schemaName, tablesByName.keySet(), draft.getWarnings());
        List<ForeignKeyMeta> foreignKeys = scanForeignKeys(bizJdbc, schemaName, tablesByName.keySet(), draft.getWarnings());

        Map<String, Set<String>> fkColumnsByTable = new HashMap<>();
        for (ForeignKeyMeta fk : foreignKeys) {
            fkColumnsByTable
                    .computeIfAbsent(fk.sourceTable(), k -> new HashSet<>())
                    .addAll(fk.sourceColumns());
        }

        // 3. Build DslEntity list with unique singularized entity codes
        Map<String, DslEntity> entitiesByTable = new LinkedHashMap<>();
        Set<String> usedEntityCodes = new HashSet<>();
        for (TableMeta table : tablesByName.values()) {
            List<ColumnMeta> cols = columnsByTable.getOrDefault(table.tableName(), List.of());
            List<String> pkCols = pksByTable.getOrDefault(table.tableName(), List.of());
            String primaryKey = resolvePrimaryKey(pkCols, cols);
            String defaultTimeCol = detectDefaultTimeColumn(cols);

            Set<String> pkSet = new HashSet<>(pkCols);
            if (primaryKey != null) {
                pkSet.add(primaryKey);
            }
            Set<String> fkSet = fkColumnsByTable.getOrDefault(table.tableName(), Set.of());

            String logicalName = stripViewPrefix(table.tableName(), table.tableType());
            String candidateCode = singularize(logicalName);
            String fallbackCode = singularize(table.tableName());
            if (fallbackCode.equals(candidateCode)) {
                fallbackCode = table.tableName().toLowerCase(Locale.ROOT);
            }
            String entityCode = allocateUniqueCode(candidateCode, fallbackCode, usedEntityCodes, 64);

            DslEntity entity = new DslEntity();
            entity.setEntityCode(entityCode);
            entity.setEntityName(resolveDisplayName(table.comment(), entityCode, 128));
            entity.setEntityType(inferEntityType(table, cols, defaultTimeCol, pkSet, fkSet));
            entity.setDatasourceCode(datasourceCode);
            entity.setDomainCode(domainCode);
            entity.setPhysicalTable("public".equalsIgnoreCase(schemaName)
                    ? table.tableName()
                    : schemaName + "." + table.tableName());
            entity.setPrimaryKey(primaryKey);
            entity.setDefaultTimeColumn(defaultTimeCol);
            entity.setDescription(resolveDescription(
                    table.comment(),
                    defaultEntityDescription(table, schemaName)));
            entity.setIsDeleted(false);
            entity.setCreator(CREATOR);

            draft.getEntities().add(entity);
            entitiesByTable.put(table.tableName(), entity);
        }

        // 4. Build DslAttribute, basic DslMetric, and optional enum DslDimension/DslDimensionValue
        Set<String> usedMetricCodes = new HashSet<>();
        Set<String> usedDimensionCodes = new HashSet<>();

        for (TableMeta table : tablesByName.values()) {
            String tableName = table.tableName();
            DslEntity entity = entitiesByTable.get(tableName);
            List<ColumnMeta> cols = columnsByTable.getOrDefault(tableName, List.of());
            Set<String> pkSet = new HashSet<>(pksByTable.getOrDefault(tableName, List.of()));
            if (entity.getPrimaryKey() != null) {
                pkSet.add(entity.getPrimaryKey());
            }
            Set<String> fkSet = fkColumnsByTable.getOrDefault(tableName, Set.of());

            // Entity count metric: <entity>_count = COUNT(<table>.<pk>)
            DslMetric countMetric = buildCountMetric(entity, tableName, usedMetricCodes);
            draft.getMetrics().add(countMetric);

            for (ColumnMeta col : cols) {
                if (shouldSkipColumn(col)) {
                    continue;
                }
                boolean isPk = pkSet.contains(col.columnName());
                boolean isFk = fkSet.contains(col.columnName());
                boolean isNumeric = isNumericType(col.dataType(), col.udtName());
                boolean isKeyLike = isPk || isFk || isIdColumnName(col.columnName());
                boolean isAggregatable = isNumeric && !isKeyLike;

                DslAttribute attr = new DslAttribute();
                attr.setEntityCode(entity.getEntityCode());
                attr.setEntityName(entity.getEntityName());
                attr.setAttributeCode(truncate(col.columnName().toLowerCase(Locale.ROOT), 64));
                attr.setAttributeName(resolveDisplayName(col.comment(), col.columnName(), 128));
                attr.setPhysicalColumn(col.columnName());
                attr.setDataType(normalizeDataType(col.dataType(), col.udtName()));
                attr.setAttributeType(isAggregatable ? "MEASURE" : "ATTRIBUTE");
                attr.setDescription(resolveDescription(
                        col.comment(),
                        entity.getPhysicalTable() + "." + col.columnName() + " (" + attr.getDataType() + ")"));
                attr.setIsQueryable(true);
                attr.setIsAggregatable(isAggregatable);
                attr.setIsDeleted(false);
                attr.setCreator(CREATOR);
                draft.getAttributes().add(attr);

                // Basic SUM metric for numeric qty/amount/cost/duration columns
                if (isAggregatable && isSumMetricCandidate(col.columnName())) {
                    DslMetric sumMetric = buildSumMetric(entity, tableName, col, attr, usedMetricCodes);
                    draft.getMetrics().add(sumMetric);
                }

                // Optional low-cardinality enum dimension sampling
                if (req.isSampleEnumValues() && isEnumCandidate(col, isPk, isFk)) {
                    sampleEnumDimension(
                            bizJdbc, schemaName, tableName, entity, col, attr,
                            maxEnumCardinality, usedDimensionCodes, draft);
                }
            }
        }

        // 5. Build DslRelation from foreign keys
        buildRelations(foreignKeys, entitiesByTable, draft);

        // 6. Optional fast LLM enrichment
        if (req.isEnrichWithLlm()) {
            enrichDraftWithLlm(draft);
        }

        log.info("[MetadataBootstrap] Generated draft for datasource={}, schema={}, entities={}, attributes={}, relations={}, dimensions={}, dimValues={}, metrics={}, warnings={}",
                datasourceCode, schemaName,
                draft.getEntities().size(), draft.getAttributes().size(),
                draft.getRelations().size(), draft.getDimensions().size(),
                draft.getDimensionValues().size(), draft.getMetrics().size(),
                draft.getWarnings().size());
        return draft;
    }

    /**
     * Idempotently inserts non-existing metadata entries from {@code draft} into {@code dsl_*} tables
     * and optionally triggers incremental embedding reindexing.
     */
    public BootstrapApplyResult applyDraft(BootstrapDraft draft, boolean reindex) {
        if (draft == null) {
            throw new DataAgentException("Bootstrap draft 不能为空");
        }
        BootstrapApplyResult result = new BootstrapApplyResult();
        long now = System.currentTimeMillis();

        applyEntities(draft.getEntities(), now, result);
        applyAttributes(draft.getAttributes(), now, result);
        applyRelations(draft.getRelations(), now, result);
        applyDimensions(draft.getDimensions(), now, result);
        applyDimensionValues(draft.getDimensionValues(), now, result);
        applyMetrics(draft.getMetrics(), now, result);

        if (reindex && embeddingSeedService != null) {
            Map<String, Integer> reindexCounts = embeddingSeedService.reindex(false);
            result.setReindexed(true);
            if (reindexCounts != null) {
                result.setReindexCounts(reindexCounts);
            }
        } else {
            result.setReindexed(false);
        }

        log.info("[MetadataBootstrap] Applied draft: entities={}/{}, attributes={}/{}, relations={}/{}, dimensions={}/{}, dimValues={}/{}, metrics={}/{}, reindexed={}",
                result.getEntitiesInserted(), result.getEntitiesSkipped(),
                result.getAttributesInserted(), result.getAttributesSkipped(),
                result.getRelationsInserted(), result.getRelationsSkipped(),
                result.getDimensionsInserted(), result.getDimensionsSkipped(),
                result.getDimensionValuesInserted(), result.getDimensionValuesSkipped(),
                result.getMetricsInserted(), result.getMetricsSkipped(),
                result.isReindexed());
        return result;
    }

    // =========================================================================
    // Schema Scanning Helpers
    // =========================================================================

    private Map<String, TableMeta> scanTables(JdbcTemplate bizJdbc,
                                              String schemaName,
                                              BootstrapRequest req,
                                              List<String> warnings) {
        List<Map<String, Object>> rows = safeList(bizJdbc.queryForList(SQL_TABLES, schemaName));
        Set<String> includeSet = normalizeLowerSet(req.getIncludeTables());
        Set<String> excludeSet = normalizeLowerSet(req.getExcludeTables());
        String schemaLower = schemaName.toLowerCase(Locale.ROOT);

        List<TableMeta> matched = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String tableName = getStr(row, "table_name");
            if (isBlank(tableName)) {
                continue;
            }
            String tableType = normalizeTableType(getStr(row, "table_type"));
            if (!req.isIncludeViews() && isViewType(tableType)) {
                continue;
            }
            String lower = tableName.toLowerCase(Locale.ROOT);
            String qualifiedLower = schemaLower + "." + lower;
            if (!includeSet.isEmpty() && !includeSet.contains(lower) && !includeSet.contains(qualifiedLower)) {
                continue;
            }
            if (!excludeSet.isEmpty() && (excludeSet.contains(lower) || excludeSet.contains(qualifiedLower))) {
                continue;
            }
            if (!isSafeIdentifier(tableName)) {
                warnings.add("Skipped table with unsafe SQL identifier: " + tableName);
                continue;
            }
            String comment = getStr(row, "table_comment");
            matched.add(new TableMeta(tableName, tableType, comment));
        }
        matched.sort(Comparator.comparingInt(t -> isViewType(t.tableType()) ? 1 : 0));
        Map<String, TableMeta> tables = new LinkedHashMap<>();
        for (TableMeta table : matched) {
            tables.put(table.tableName(), table);
        }
        return tables;
    }

    private Map<String, List<ColumnMeta>> scanColumns(JdbcTemplate bizJdbc,
                                                      String schemaName,
                                                      Set<String> includedTables,
                                                      List<String> warnings) {
        List<Map<String, Object>> rows = safeList(bizJdbc.queryForList(SQL_COLUMNS, schemaName));
        Map<String, List<ColumnMeta>> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String tableName = getStr(row, "table_name");
            if (tableName == null || !includedTables.contains(tableName)) {
                continue;
            }
            String columnName = getStr(row, "column_name");
            if (isBlank(columnName)) {
                continue;
            }
            if (!isSafeIdentifier(columnName)) {
                warnings.add("Skipped column with unsafe SQL identifier: " + tableName + "." + columnName);
                continue;
            }
            boolean nullable = !"NO".equalsIgnoreCase(getStr(row, "is_nullable"));
            ColumnMeta meta = new ColumnMeta(
                    tableName,
                    columnName,
                    defaultStr(getStr(row, "data_type"), ""),
                    defaultStr(getStr(row, "udt_name"), ""),
                    getInt(row, "character_maximum_length"),
                    nullable,
                    getInt(row, "ordinal_position"),
                    getStr(row, "column_comment")
            );
            result.computeIfAbsent(tableName, k -> new ArrayList<>()).add(meta);
        }
        return result;
    }

    private Map<String, List<String>> scanPrimaryKeys(JdbcTemplate bizJdbc,
                                                      String schemaName,
                                                      Set<String> includedTables,
                                                      List<String> warnings) {
        Map<String, List<String>> pks = new HashMap<>();
        try {
            List<Map<String, Object>> rows = safeList(bizJdbc.queryForList(SQL_PRIMARY_KEYS, schemaName));
            for (Map<String, Object> row : rows) {
                String tableName = getStr(row, "table_name");
                String colName = getStr(row, "column_name");
                if (tableName != null && colName != null
                        && includedTables.contains(tableName)
                        && isSafeIdentifier(colName)) {
                    pks.computeIfAbsent(tableName, k -> new ArrayList<>()).add(colName);
                }
            }
        } catch (Exception e) {
            log.warn("[MetadataBootstrap] Failed to scan primary keys in schema {}: {}", schemaName, e.getMessage());
            warnings.add("Failed to scan primary keys: " + e.getMessage());
        }
        return pks;
    }

    private List<ForeignKeyMeta> scanForeignKeys(JdbcTemplate bizJdbc,
                                                 String schemaName,
                                                 Set<String> includedTables,
                                                 List<String> warnings) {
        Map<String, MutableFk> grouped = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = safeList(bizJdbc.queryForList(SQL_FOREIGN_KEYS, schemaName));
            for (Map<String, Object> row : rows) {
                String constraintName = getStr(row, "constraint_name");
                String sourceTable = getStr(row, "source_table");
                String sourceColumn = getStr(row, "source_column");
                String targetSchema = getStr(row, "target_schema");
                String targetTable = getStr(row, "target_table");
                String targetColumn = getStr(row, "target_column");
                if (isBlank(sourceTable) || isBlank(sourceColumn)
                        || isBlank(targetTable) || isBlank(targetColumn)) {
                    continue;
                }
                if (!includedTables.contains(sourceTable) || !includedTables.contains(targetTable)) {
                    continue;
                }
                if (!isBlank(targetSchema) && !schemaName.equalsIgnoreCase(targetSchema)) {
                    continue;
                }
                if (!isSafeIdentifier(sourceColumn) || !isSafeIdentifier(targetColumn)) {
                    warnings.add("Skipped FK with unsafe column identifier: "
                            + sourceTable + "." + sourceColumn + " -> " + targetTable + "." + targetColumn);
                    continue;
                }
                String key = sourceTable + "::" + defaultStr(constraintName, sourceColumn + "->" + targetTable);
                MutableFk fk = grouped.computeIfAbsent(key, k -> new MutableFk(
                        defaultStr(constraintName, key), sourceTable, targetTable));
                fk.sourceColumns.add(sourceColumn);
                fk.targetColumns.add(targetColumn);
            }
        } catch (Exception e) {
            log.warn("[MetadataBootstrap] Failed to scan foreign keys in schema {}: {}", schemaName, e.getMessage());
            warnings.add("Failed to scan foreign keys: " + e.getMessage());
        }
        return grouped.values().stream()
                .map(m -> new ForeignKeyMeta(m.constraintName, m.sourceTable, m.targetTable,
                        List.copyOf(m.sourceColumns), List.copyOf(m.targetColumns)))
                .toList();
    }

    // =========================================================================
    // Modeling & Heuristic Builders
    // =========================================================================

    private void buildRelations(List<ForeignKeyMeta> foreignKeys,
                                Map<String, DslEntity> entitiesByTable,
                                BootstrapDraft draft) {
        Set<String> usedRelationCodes = new HashSet<>();
        for (ForeignKeyMeta fk : foreignKeys) {
            DslEntity sourceEntity = entitiesByTable.get(fk.sourceTable());
            DslEntity targetEntity = entitiesByTable.get(fk.targetTable());
            if (sourceEntity == null || targetEntity == null || fk.sourceColumns().isEmpty()) {
                continue;
            }
            String baseCode = "rel_" + sourceEntity.getEntityCode() + "_" + targetEntity.getEntityCode();
            String altCode = baseCode + "_" + fk.sourceColumns().get(0).toLowerCase(Locale.ROOT);
            String relationCode = allocateUniqueCode(baseCode, altCode, usedRelationCodes, 64);

            String sourceTableRef = sourceEntity.getPhysicalTable();
            String targetTableRef = targetEntity.getPhysicalTable();
            List<String> predicates = new ArrayList<>();
            for (int i = 0; i < fk.sourceColumns().size() && i < fk.targetColumns().size(); i++) {
                predicates.add(sourceTableRef + "." + fk.sourceColumns().get(i)
                        + " = " + targetTableRef + "." + fk.targetColumns().get(i));
            }
            String joinCondition = String.join(" AND ", predicates);

            DslRelation relation = new DslRelation();
            relation.setRelationCode(relationCode);
            relation.setSourceEntity(sourceEntity.getEntityCode());
            relation.setTargetEntity(targetEntity.getEntityCode());
            relation.setRelationType("MANY_TO_ONE");
            relation.setJoinType("LEFT JOIN");
            relation.setJoinCondition(truncate(joinCondition, 500));
            relation.setPriority(10);
            relation.setDescription(truncate(
                    "FK " + sourceTableRef + "." + String.join(",", fk.sourceColumns())
                            + " -> " + targetTableRef + "." + String.join(",", fk.targetColumns()),
                    500));
            relation.setIsDeleted(false);
            relation.setCreator(CREATOR);
            draft.getRelations().add(relation);
        }
    }

    private DslMetric buildCountMetric(DslEntity entity, String tableName, Set<String> usedMetricCodes) {
        String baseCode = entity.getEntityCode() + "_count";
        String metricCode = allocateUniqueCode(baseCode, tableName + "_count", usedMetricCodes, 64);

        String tableRef = entity.getPhysicalTable();
        DslMetric metric = new DslMetric();
        metric.setMetricCode(metricCode);
        metric.setMetricName(truncate(entity.getEntityName() + "数量", 128));
        metric.setMetricType("STATISTICS");
        metric.setEntityCode(entity.getEntityCode());
        metric.setAggregationType("COUNT");
        metric.setExpression(entity.getPrimaryKey() != null
                ? "COUNT(" + tableRef + "." + entity.getPrimaryKey() + ")"
                : "COUNT(*)");
        metric.setPrecisionValue(0);
        metric.setResultType("INTEGER");
        metric.setDescription(truncate("Auto-generated count metric for " + entity.getEntityName(), 500));
        metric.setIsDeleted(false);
        metric.setCreator(CREATOR);
        return metric;
    }

    private DslMetric buildSumMetric(DslEntity entity,
                                     String tableName,
                                     ColumnMeta col,
                                     DslAttribute attr,
                                     Set<String> usedMetricCodes) {
        String colLower = col.columnName().toLowerCase(Locale.ROOT);
        String baseCode = "total_" + colLower;
        String altCode = "total_" + entity.getEntityCode() + "_" + colLower;
        String metricCode = allocateUniqueCode(baseCode, altCode, usedMetricCodes, 64);
        boolean isInteger = isIntegerType(col.dataType(), col.udtName());

        String tableRef = entity.getPhysicalTable();
        DslMetric metric = new DslMetric();
        metric.setMetricCode(metricCode);
        metric.setMetricName(truncate("总" + attr.getAttributeName(), 128));
        metric.setMetricType("STATISTICS");
        metric.setEntityCode(entity.getEntityCode());
        metric.setAggregationType("SUM");
        metric.setExpression("SUM(" + tableRef + "." + col.columnName() + ")");
        metric.setPrecisionValue(isInteger ? 0 : 2);
        metric.setResultType(isInteger ? "INTEGER" : "NUMBER");
        metric.setDescription(truncate(
                "Auto-generated sum metric for " + tableRef + "." + col.columnName(), 500));
        metric.setIsDeleted(false);
        metric.setCreator(CREATOR);
        return metric;
    }

    private void sampleEnumDimension(JdbcTemplate bizJdbc,
                                     String schemaName,
                                     String tableName,
                                     DslEntity entity,
                                     ColumnMeta col,
                                     DslAttribute attr,
                                     int maxEnumCardinality,
                                     Set<String> usedDimensionCodes,
                                     BootstrapDraft draft) {
        // Strict identifier validation before building SQL to prevent SQL injection
        if (!isSafeIdentifier(schemaName)
                || !isSafeIdentifier(tableName)
                || !isSafeIdentifier(col.columnName())) {
            draft.getWarnings().add("Skipped enum sampling due to unsafe identifier: "
                    + schemaName + "." + tableName + "." + col.columnName());
            return;
        }

        int limit = maxEnumCardinality + 1;
        String sql = "SELECT DISTINCT " + col.columnName()
                + " FROM " + schemaName + "." + tableName
                + " WHERE " + col.columnName() + " IS NOT NULL LIMIT " + limit;

        List<String> rawValues;
        try {
            rawValues = bizJdbc.queryForList(sql, String.class);
        } catch (Exception e) {
            log.warn("[MetadataBootstrap] Enum sampling failed for {}.{}.{}: {}",
                    schemaName, tableName, col.columnName(), e.getMessage());
            draft.getWarnings().add("Enum sampling failed for " + tableName + "." + col.columnName()
                    + ": " + e.getMessage());
            return;
        }
        if (rawValues == null || rawValues.isEmpty()) {
            return;
        }

        Set<String> distinct = new LinkedHashSet<>();
        for (String val : rawValues) {
            if (val == null || val.isBlank()) {
                continue;
            }
            String trimmed = val.trim();
            if (trimmed.length() > MAX_ENUM_VALUE_LENGTH) {
                return;
            }
            distinct.add(trimmed);
        }
        if (distinct.isEmpty() || distinct.size() > maxEnumCardinality) {
            return;
        }

        String colLower = col.columnName().toLowerCase(Locale.ROOT);
        String preferredCode = GENERIC_DIMENSION_COLUMNS.contains(colLower)
                ? entity.getEntityCode() + "_" + colLower
                : colLower;
        String fallbackCode = entity.getEntityCode() + "_" + colLower;
        String dimensionCode = allocateUniqueCode(preferredCode, fallbackCode, usedDimensionCodes, 64);

        DslDimension dim = new DslDimension();
        dim.setDimensionCode(dimensionCode);
        dim.setDimensionName(truncate(attr.getAttributeName(), 128));
        dim.setEntityCode(entity.getEntityCode());
        dim.setAttributeCode(attr.getAttributeCode());
        dim.setDimensionType("ENUM");
        dim.setPhysicalColumn(entity.getPhysicalTable() + "." + col.columnName());
        dim.setDescription(truncate(
                "Auto-sampled enum dimension (" + distinct.size() + " values): "
                        + String.join(", ", distinct),
                500));
        dim.setIsQueryable(true);
        dim.setIsDeleted(false);
        dim.setCreator(CREATOR);
        draft.getDimensions().add(dim);

        for (String val : distinct) {
            DslDimensionValue dv = new DslDimensionValue();
            dv.setDimensionCode(dimensionCode);
            dv.setDimensionName(dim.getDimensionName());
            dv.setValueCode(truncate(val, 64));
            dv.setValueName(truncate(val, 128));
            dv.setPhysicalValue(truncate(val, 128));
            dv.setDescription(truncate(val, 500));
            dv.setIsDeleted(false);
            dv.setCreator(CREATOR);
            draft.getDimensionValues().add(dv);
        }
    }

    // =========================================================================
    // Optional Best-Effort Fast LLM Enrichment
    // =========================================================================

    private void enrichDraftWithLlm(BootstrapDraft draft) {
        if (draft.getEntities().isEmpty()) {
            return;
        }
        if (modelRouter == null) {
            draft.getWarnings().add("LLM enrichment skipped: DataAgentModelRouter is unavailable.");
            return;
        }
        try {
            String prompt = buildLlmEnrichmentPrompt(draft);
            String raw = callFastLlm(prompt);
            if (isBlank(raw)) {
                draft.getWarnings().add("LLM enrichment returned empty response; kept deterministic draft.");
                return;
            }
            applyLlmEnrichmentJson(draft, raw);
        } catch (Exception e) {
            log.warn("[MetadataBootstrap] Fast LLM enrichment failed (degrading cleanly): {}", e.getMessage());
            draft.getWarnings().add("LLM enrichment failed (degraded to deterministic draft): " + e.getMessage());
        }
    }

    protected String callFastLlm(String prompt) {
        OpenAIChatModel fastModel = modelRouter.resolveTier("fast");
        if (fastModel == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        fastModel.stream(List.of(new UserMessage(prompt)), List.of(), null)
                .doOnNext(resp -> {
                    if (resp != null && resp.getContent() != null) {
                        for (var block : resp.getContent()) {
                            if (block instanceof TextBlock tb && tb.getText() != null) {
                                sb.append(tb.getText());
                            }
                        }
                    }
                })
                .blockLast(LLM_ENRICH_TIMEOUT);
        return sb.toString().trim();
    }

    private String buildLlmEnrichmentPrompt(BootstrapDraft draft) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("entities", draft.getEntities().stream()
                .map(e -> Map.of(
                        "entityCode", defaultStr(e.getEntityCode(), ""),
                        "physicalTable", defaultStr(e.getPhysicalTable(), ""),
                        "entityName", defaultStr(e.getEntityName(), ""),
                        "description", defaultStr(e.getDescription(), "")))
                .toList());
        payload.put("attributes", draft.getAttributes().stream()
                .map(a -> Map.of(
                        "key", defaultStr(a.getEntityCode(), "") + "." + defaultStr(a.getAttributeCode(), ""),
                        "physicalColumn", defaultStr(a.getPhysicalColumn(), ""),
                        "dataType", defaultStr(a.getDataType(), ""),
                        "attributeName", defaultStr(a.getAttributeName(), "")))
                .toList());
        return """
                你是数据仓库语义建模助手。请为以下自动扫描出的实体和字段补充简洁准确的中文业务名称和中文描述。
                仅返回严格 JSON，不要包含 Markdown 代码块或额外说明，格式如下：
                {
                  "entities": { "<entityCode>": { "entityName": "中文名", "description": "简短业务说明" } },
                  "attributes": { "<entityCode>.<attributeCode>": { "attributeName": "中文名", "description": "简短业务说明" } }
                }

                输入元数据：
                """ + JSON.toJSONString(payload);
    }

    private void applyLlmEnrichmentJson(BootstrapDraft draft, String raw) {
        String cleaned = stripJsonFence(raw);
        JSONObject root = JSON.parseObject(cleaned);
        if (root == null) {
            draft.getWarnings().add("LLM enrichment returned non-JSON payload; kept deterministic draft.");
            return;
        }
        JSONObject entityMap = root.getJSONObject("entities");
        Map<String, String> updatedEntityNames = new HashMap<>();
        if (entityMap != null) {
            for (DslEntity entity : draft.getEntities()) {
                JSONObject item = entityMap.getJSONObject(entity.getEntityCode());
                if (item == null) {
                    continue;
                }
                String name = item.getString("entityName");
                String desc = item.getString("description");
                if (!isBlank(name)) {
                    entity.setEntityName(truncate(name.trim(), 128));
                    updatedEntityNames.put(entity.getEntityCode(), entity.getEntityName());
                }
                if (!isBlank(desc)) {
                    entity.setDescription(truncate(desc.trim(), 500));
                }
            }
        }
        JSONObject attrMap = root.getJSONObject("attributes");
        Map<String, String> updatedAttrNames = new HashMap<>();
        if (attrMap != null) {
            for (DslAttribute attr : draft.getAttributes()) {
                if (updatedEntityNames.containsKey(attr.getEntityCode())) {
                    attr.setEntityName(updatedEntityNames.get(attr.getEntityCode()));
                }
                String key = attr.getEntityCode() + "." + attr.getAttributeCode();
                JSONObject item = attrMap.getJSONObject(key);
                if (item == null) {
                    continue;
                }
                String name = item.getString("attributeName");
                String desc = item.getString("description");
                if (!isBlank(name)) {
                    attr.setAttributeName(truncate(name.trim(), 128));
                    updatedAttrNames.put(key, attr.getAttributeName());
                }
                if (!isBlank(desc)) {
                    attr.setDescription(truncate(desc.trim(), 500));
                }
            }
        }
        for (DslDimension dim : draft.getDimensions()) {
            String key = dim.getEntityCode() + "." + dim.getAttributeCode();
            if (updatedAttrNames.containsKey(key)) {
                dim.setDimensionName(updatedAttrNames.get(key));
            }
        }
    }

    // =========================================================================
    // Idempotent Persistence Helpers
    // =========================================================================

    private void applyEntities(List<DslEntity> entities, long now, BootstrapApplyResult result) {
        Set<String> seenCodes = new HashSet<>();
        for (DslEntity e : safeList(entities)) {
            if (e == null || isBlank(e.getEntityCode()) || isBlank(e.getPhysicalTable())) {
                result.setEntitiesSkipped(result.getEntitiesSkipped() + 1);
                continue;
            }
            String code = truncate(e.getEntityCode().trim(), 64);
            if (!seenCodes.add(code) || dslEntityMapper.selectByEntityCode(code) != null) {
                result.setEntitiesSkipped(result.getEntitiesSkipped() + 1);
                continue;
            }
            String creator = defaultStr(e.getCreator(), CREATOR);
            int affected = metaJdbcTemplate.update(
                    INSERT_ENTITY_SQL,
                    code,
                    truncate(defaultStr(e.getEntityName(), code), 128),
                    truncate(defaultStr(e.getEntityType(), "ENTITY"), 32),
                    truncate(e.resolvedDatasourceCode(), 64),
                    truncate(e.resolvedDomainCode(), 64),
                    truncate(e.getPhysicalTable().trim(), 128),
                    truncate(e.getPrimaryKey(), 64),
                    truncate(e.getDefaultTimeColumn(), 128),
                    truncate(e.getDescription(), 500),
                    truncate(creator, 64),
                    e.getCreatedDt() != null ? e.getCreatedDt() : now,
                    truncate(defaultStr(e.getLastEditor(), creator), 64),
                    e.getLastEditedDt() != null ? e.getLastEditedDt() : now
            );
            if (affected > 0) {
                result.setEntitiesInserted(result.getEntitiesInserted() + 1);
            } else {
                result.setEntitiesSkipped(result.getEntitiesSkipped() + 1);
            }
        }
    }

    private void applyAttributes(List<DslAttribute> attributes, long now, BootstrapApplyResult result) {
        Map<String, Set<String>> existingByEntity = new HashMap<>();
        for (DslAttribute a : safeList(attributes)) {
            if (a == null || isBlank(a.getEntityCode())
                    || isBlank(a.getAttributeCode()) || isBlank(a.getPhysicalColumn())) {
                result.setAttributesSkipped(result.getAttributesSkipped() + 1);
                continue;
            }
            String entityCode = truncate(a.getEntityCode().trim(), 64);
            String attrCode = truncate(a.getAttributeCode().trim(), 64);
            Set<String> existingCodes = existingByEntity.computeIfAbsent(entityCode, ec -> {
                List<DslAttribute> existing = safeList(dslAttributeMapper.selectByEntityCode(ec));
                Set<String> set = new HashSet<>();
                for (DslAttribute ex : existing) {
                    if (ex != null && ex.getAttributeCode() != null) {
                        set.add(ex.getAttributeCode());
                    }
                }
                return set;
            });
            if (!existingCodes.add(attrCode)) {
                result.setAttributesSkipped(result.getAttributesSkipped() + 1);
                continue;
            }
            String creator = defaultStr(a.getCreator(), CREATOR);
            int affected = metaJdbcTemplate.update(
                    INSERT_ATTRIBUTE_SQL,
                    entityCode,
                    attrCode,
                    truncate(defaultStr(a.getAttributeName(), attrCode), 128),
                    truncate(a.getPhysicalColumn().trim(), 128),
                    truncate(a.getDataType(), 32),
                    truncate(defaultStr(a.getAttributeType(), "ATTRIBUTE"), 32),
                    truncate(a.getDescription(), 500),
                    a.getIsQueryable() != null ? a.getIsQueryable() : Boolean.TRUE,
                    a.getIsAggregatable() != null ? a.getIsAggregatable() : Boolean.FALSE,
                    truncate(creator, 64),
                    a.getCreatedDt() != null ? a.getCreatedDt() : now,
                    truncate(defaultStr(a.getLastEditor(), creator), 64),
                    a.getLastEditedDt() != null ? a.getLastEditedDt() : now
            );
            if (affected > 0) {
                result.setAttributesInserted(result.getAttributesInserted() + 1);
            } else {
                result.setAttributesSkipped(result.getAttributesSkipped() + 1);
            }
        }
    }

    private void applyRelations(List<DslRelation> relations, long now, BootstrapApplyResult result) {
        List<DslRelation> list = safeList(relations);
        if (list.isEmpty()) {
            return;
        }
        Set<String> existingCodes = new HashSet<>();
        for (DslRelation ex : safeList(dslRelationMapper.selectAll())) {
            if (ex != null && ex.getRelationCode() != null) {
                existingCodes.add(ex.getRelationCode());
            }
        }
        for (DslRelation r : list) {
            if (r == null || isBlank(r.getRelationCode())
                    || isBlank(r.getSourceEntity())
                    || isBlank(r.getTargetEntity())
                    || isBlank(r.getJoinCondition())) {
                result.setRelationsSkipped(result.getRelationsSkipped() + 1);
                continue;
            }
            String code = truncate(r.getRelationCode().trim(), 64);
            if (!existingCodes.add(code)) {
                result.setRelationsSkipped(result.getRelationsSkipped() + 1);
                continue;
            }
            String creator = defaultStr(r.getCreator(), CREATOR);
            int affected = metaJdbcTemplate.update(
                    INSERT_RELATION_SQL,
                    code,
                    truncate(r.getSourceEntity().trim(), 64),
                    truncate(r.getTargetEntity().trim(), 64),
                    truncate(defaultStr(r.getRelationType(), "MANY_TO_ONE"), 32),
                    truncate(defaultStr(r.getJoinType(), "LEFT JOIN"), 32),
                    truncate(r.getJoinCondition().trim(), 500),
                    truncate(r.getTableAlias(), 64),
                    r.getPriority() != null ? r.getPriority() : 10,
                    truncate(r.getDescription(), 500),
                    truncate(creator, 64),
                    r.getCreatedDt() != null ? r.getCreatedDt() : now,
                    truncate(defaultStr(r.getLastEditor(), creator), 64),
                    r.getLastEditedDt() != null ? r.getLastEditedDt() : now
            );
            if (affected > 0) {
                result.setRelationsInserted(result.getRelationsInserted() + 1);
            } else {
                result.setRelationsSkipped(result.getRelationsSkipped() + 1);
            }
        }
    }

    private void applyDimensions(List<DslDimension> dimensions, long now, BootstrapApplyResult result) {
        Set<String> seenCodes = new HashSet<>();
        for (DslDimension d : safeList(dimensions)) {
            if (d == null || isBlank(d.getDimensionCode())
                    || isBlank(d.getEntityCode()) || isBlank(d.getPhysicalColumn())) {
                result.setDimensionsSkipped(result.getDimensionsSkipped() + 1);
                continue;
            }
            String code = truncate(d.getDimensionCode().trim(), 64);
            if (!seenCodes.add(code) || dslDimensionMapper.selectByDimensionCode(code) != null) {
                result.setDimensionsSkipped(result.getDimensionsSkipped() + 1);
                continue;
            }
            String creator = defaultStr(d.getCreator(), CREATOR);
            int affected = metaJdbcTemplate.update(
                    INSERT_DIMENSION_SQL,
                    code,
                    truncate(defaultStr(d.getDimensionName(), code), 128),
                    truncate(d.getEntityCode().trim(), 64),
                    truncate(d.getAttributeCode(), 64),
                    truncate(defaultStr(d.getDimensionType(), "ATTRIBUTE"), 32),
                    truncate(d.getPhysicalColumn().trim(), 128),
                    truncate(d.getDescription(), 500),
                    d.getIsQueryable() != null ? d.getIsQueryable() : Boolean.TRUE,
                    truncate(creator, 64),
                    d.getCreatedDt() != null ? d.getCreatedDt() : now,
                    truncate(defaultStr(d.getLastEditor(), creator), 64),
                    d.getLastEditedDt() != null ? d.getLastEditedDt() : now
            );
            if (affected > 0) {
                result.setDimensionsInserted(result.getDimensionsInserted() + 1);
            } else {
                result.setDimensionsSkipped(result.getDimensionsSkipped() + 1);
            }
        }
    }

    private void applyDimensionValues(List<DslDimensionValue> values, long now, BootstrapApplyResult result) {
        Map<String, Set<String>> existingByDim = new HashMap<>();
        for (DslDimensionValue dv : safeList(values)) {
            if (dv == null || isBlank(dv.getDimensionCode())
                    || isBlank(dv.getValueCode()) || isBlank(dv.getPhysicalValue())) {
                result.setDimensionValuesSkipped(result.getDimensionValuesSkipped() + 1);
                continue;
            }
            String dimCode = truncate(dv.getDimensionCode().trim(), 64);
            String valCode = truncate(dv.getValueCode().trim(), 64);
            Set<String> existingCodes = existingByDim.computeIfAbsent(dimCode, dc -> {
                List<DslDimensionValue> existing = safeList(dslDimensionValueMapper.selectByDimensionCode(dc));
                Set<String> set = new HashSet<>();
                for (DslDimensionValue ex : existing) {
                    if (ex != null && ex.getValueCode() != null) {
                        set.add(ex.getValueCode());
                    }
                }
                return set;
            });
            if (!existingCodes.add(valCode)) {
                result.setDimensionValuesSkipped(result.getDimensionValuesSkipped() + 1);
                continue;
            }
            String creator = defaultStr(dv.getCreator(), CREATOR);
            int affected = metaJdbcTemplate.update(
                    INSERT_DIMENSION_VALUE_SQL,
                    dimCode,
                    valCode,
                    truncate(defaultStr(dv.getValueName(), valCode), 128),
                    truncate(dv.getPhysicalValue().trim(), 128),
                    truncate(dv.getDescription(), 500),
                    truncate(creator, 64),
                    dv.getCreatedDt() != null ? dv.getCreatedDt() : now,
                    truncate(defaultStr(dv.getLastEditor(), creator), 64),
                    dv.getLastEditedDt() != null ? dv.getLastEditedDt() : now
            );
            if (affected > 0) {
                result.setDimensionValuesInserted(result.getDimensionValuesInserted() + 1);
            } else {
                result.setDimensionValuesSkipped(result.getDimensionValuesSkipped() + 1);
            }
        }
    }

    private void applyMetrics(List<DslMetric> metrics, long now, BootstrapApplyResult result) {
        Set<String> seenCodes = new HashSet<>();
        for (DslMetric m : safeList(metrics)) {
            if (m == null || isBlank(m.getMetricCode())
                    || isBlank(m.getEntityCode()) || isBlank(m.getExpression())) {
                result.setMetricsSkipped(result.getMetricsSkipped() + 1);
                continue;
            }
            String code = truncate(m.getMetricCode().trim(), 64);
            if (!seenCodes.add(code) || dslMetricMapper.selectByMetricCode(code) != null) {
                result.setMetricsSkipped(result.getMetricsSkipped() + 1);
                continue;
            }
            String creator = defaultStr(m.getCreator(), CREATOR);
            int affected = metaJdbcTemplate.update(
                    INSERT_METRIC_SQL,
                    code,
                    truncate(defaultStr(m.getMetricName(), code), 128),
                    truncate(defaultStr(m.getMetricType(), "STATISTICS"), 32),
                    truncate(m.getEntityCode().trim(), 64),
                    truncate(m.getAggregationType(), 32),
                    truncate(m.getExpression().trim(), 1000),
                    truncate(m.getFilterExpression(), 1000),
                    truncate(m.getDependentEntities(), 500),
                    truncate(m.getUnit(), 32),
                    m.getPrecisionValue(),
                    truncate(defaultStr(m.getResultType(), "NUMBER"), 32),
                    truncate(m.getDescription(), 500),
                    truncate(creator, 64),
                    m.getCreatedDt() != null ? m.getCreatedDt() : now,
                    truncate(defaultStr(m.getLastEditor(), creator), 64),
                    m.getLastEditedDt() != null ? m.getLastEditedDt() : now
            );
            if (affected > 0) {
                result.setMetricsInserted(result.getMetricsInserted() + 1);
            } else {
                result.setMetricsSkipped(result.getMetricsSkipped() + 1);
            }
        }
    }

    // =========================================================================
    // Pure Utility & Classification Helpers
    // =========================================================================

    public static boolean isSafeIdentifier(String identifier) {
        return identifier != null && SAFE_IDENTIFIER.matcher(identifier).matches();
    }

    private static void validateSafeIdentifier(String identifier, String label) {
        if (!isSafeIdentifier(identifier)) {
            throw new DataAgentException("非法的 SQL 标识符 (" + label + "): " + identifier);
        }
    }

    static String singularize(String tableName) {
        if (tableName == null) {
            return "";
        }
        String lower = tableName.trim().toLowerCase(Locale.ROOT);
        if (lower.endsWith("ies") && lower.length() > 4) {
            return lower.substring(0, lower.length() - 3) + "y";
        }
        if ((lower.endsWith("sses") || lower.endsWith("ches") || lower.endsWith("shes")
                || lower.endsWith("xes") || lower.endsWith("zes")) && lower.length() > 4) {
            return lower.substring(0, lower.length() - 2);
        }
        if (lower.endsWith("s") && lower.length() > 2
                && !lower.endsWith("ss")
                && !lower.endsWith("us")
                && !lower.endsWith("is")
                && !lower.endsWith("os")) {
            return lower.substring(0, lower.length() - 1);
        }
        return lower;
    }

    static String detectDefaultTimeColumn(List<ColumnMeta> columns) {
        if (columns == null || columns.isEmpty()) {
            return null;
        }
        String bestColumn = null;
        int bestPriority = Integer.MAX_VALUE;
        for (ColumnMeta col : columns) {
            if (!isDateTimeType(col.dataType(), col.udtName())) {
                continue;
            }
            int priority = timeColumnPriority(col.columnName());
            if (priority < bestPriority) {
                bestPriority = priority;
                bestColumn = col.columnName();
            }
        }
        return bestColumn;
    }

    private static int timeColumnPriority(String columnName) {
        String lower = columnName.toLowerCase(Locale.ROOT);
        if ("order_date".equals(lower)) {
            return 1;
        }
        if (lower.endsWith("_date") || "date".equals(lower)) {
            return 2;
        }
        if ("created_at".equals(lower)) {
            return 3;
        }
        if (lower.endsWith("_time") || "time".equals(lower)) {
            return 4;
        }
        if (lower.endsWith("_at")) {
            return 5;
        }
        return 6;
    }

    private static String resolvePrimaryKey(List<String> pkCols, List<ColumnMeta> cols) {
        if (pkCols != null && !pkCols.isEmpty()) {
            return pkCols.get(0);
        }
        for (ColumnMeta col : cols) {
            if ("id".equalsIgnoreCase(col.columnName())) {
                return col.columnName();
            }
        }
        return null;
    }

    private static String normalizeTableType(String rawType) {
        if (isBlank(rawType)) {
            return "BASE TABLE";
        }
        return rawType.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean isViewType(String tableType) {
        if (isBlank(tableType)) {
            return false;
        }
        String t = tableType.trim();
        return "VIEW".equalsIgnoreCase(t) || "MATERIALIZED VIEW".equalsIgnoreCase(t);
    }

    private static String stripViewPrefix(String tableName, String tableType) {
        if (!isViewType(tableType) || isBlank(tableName)) {
            return tableName;
        }
        String lower = tableName.toLowerCase(Locale.ROOT);
        String remainder = null;
        if (lower.startsWith("mv_") && tableName.length() > 3) {
            remainder = tableName.substring(3);
        } else if (lower.startsWith("v_") && tableName.length() > 2) {
            remainder = tableName.substring(2);
        }
        if (remainder != null && isSafeIdentifier(remainder)) {
            return remainder;
        }
        return tableName;
    }

    private static String inferEntityType(TableMeta table,
                                          List<ColumnMeta> cols,
                                          String defaultTimeCol,
                                          Set<String> pkSet,
                                          Set<String> fkSet) {
        String baseName = stripViewPrefix(table.tableName(), table.tableType()).toLowerCase(Locale.ROOT);
        if (baseName.startsWith("dim_") || baseName.endsWith("_dim")) {
            return "DIM";
        }
        if (baseName.startsWith("fact_") || baseName.startsWith("fct_")
                || baseName.startsWith("dwd_") || baseName.startsWith("dws_")
                || baseName.startsWith("ads_") || baseName.endsWith("_fact")) {
            return "FACT";
        }
        boolean hasMeasure = false;
        boolean hasColumns = false;
        for (ColumnMeta col : cols) {
            if (shouldSkipColumn(col)) {
                continue;
            }
            hasColumns = true;
            boolean isKeyLike = pkSet.contains(col.columnName())
                    || fkSet.contains(col.columnName())
                    || isIdColumnName(col.columnName());
            if (!isKeyLike && isNumericType(col.dataType(), col.udtName())) {
                hasMeasure = true;
            }
        }
        if (defaultTimeCol != null && hasMeasure) {
            return "FACT";
        }
        if (defaultTimeCol == null && !hasMeasure && hasColumns) {
            return "DIM";
        }
        return "ENTITY";
    }

    private static String defaultEntityDescription(TableMeta table, String schemaName) {
        if ("MATERIALIZED VIEW".equalsIgnoreCase(table.tableType())) {
            return "Auto-modeled from materialized view " + schemaName + "." + table.tableName();
        }
        if ("VIEW".equalsIgnoreCase(table.tableType())) {
            return "Auto-modeled from view " + schemaName + "." + table.tableName();
        }
        return "Auto-modeled from " + schemaName + "." + table.tableName();
    }

    private static boolean shouldSkipColumn(ColumnMeta col) {
        String dt = col.dataType().toLowerCase(Locale.ROOT);
        String udt = col.udtName().toLowerCase(Locale.ROOT);
        if (SKIPPED_DATA_TYPES.contains(dt) || SKIPPED_UDT_NAMES.contains(udt) || dt.endsWith("[]")) {
            return true;
        }
        return "user-defined".equals(dt) && SKIPPED_UDT_NAMES.contains(udt);
    }

    private static boolean isNumericType(String dataType, String udtName) {
        return isIntegerType(dataType, udtName) || isDecimalType(dataType, udtName);
    }

    private static boolean isIntegerType(String dataType, String udtName) {
        return INTEGER_DATA_TYPES.contains(dataType.toLowerCase(Locale.ROOT))
                || INTEGER_DATA_TYPES.contains(udtName.toLowerCase(Locale.ROOT));
    }

    private static boolean isDecimalType(String dataType, String udtName) {
        return DECIMAL_DATA_TYPES.contains(dataType.toLowerCase(Locale.ROOT))
                || DECIMAL_DATA_TYPES.contains(udtName.toLowerCase(Locale.ROOT));
    }

    private static boolean isStringType(String dataType, String udtName) {
        return STRING_DATA_TYPES.contains(dataType.toLowerCase(Locale.ROOT))
                || STRING_DATA_TYPES.contains(udtName.toLowerCase(Locale.ROOT));
    }

    private static boolean isDateTimeType(String dataType, String udtName) {
        return DATE_TIME_DATA_TYPES.contains(dataType.toLowerCase(Locale.ROOT))
                || DATE_TIME_DATA_TYPES.contains(udtName.toLowerCase(Locale.ROOT));
    }

    private static String normalizeDataType(String dataType, String udtName) {
        String dt = dataType.toLowerCase(Locale.ROOT);
        String udt = udtName.toLowerCase(Locale.ROOT);
        if ("bigint".equals(dt) || "int8".equals(udt) || "bigserial".equals(dt)) {
            return "bigint";
        }
        if (isIntegerType(dt, udt)) {
            return "int";
        }
        if (isDecimalType(dt, udt)) {
            return "decimal";
        }
        if (isStringType(dt, udt)) {
            return "varchar";
        }
        if ("boolean".equals(dt) || "bool".equals(udt)) {
            return "boolean";
        }
        if ("date".equals(dt) || "date".equals(udt)) {
            return "date";
        }
        if (isDateTimeType(dt, udt)) {
            return "timestamp";
        }
        if (dt.startsWith("time")) {
            return "time";
        }
        if ("uuid".equals(dt) || "uuid".equals(udt)) {
            return "uuid";
        }
        return truncate(isBlank(dt) ? udt : dt, 32);
    }

    private static boolean isIdColumnName(String columnName) {
        String lower = columnName.toLowerCase(Locale.ROOT);
        return "id".equals(lower) || lower.endsWith("_id");
    }

    private static boolean isSumMetricCandidate(String columnName) {
        String lower = columnName.toLowerCase(Locale.ROOT);
        for (String token : lower.split("_")) {
            if (SUM_METRIC_TOKENS.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isEnumCandidate(ColumnMeta col, boolean isPk, boolean isFk) {
        if (isPk || isFk) {
            return false;
        }
        if (!isStringType(col.dataType(), col.udtName())) {
            return false;
        }
        if (col.maxLength() != null && col.maxLength() > MAX_ENUM_COLUMN_LENGTH) {
            return false;
        }
        String lower = col.columnName().toLowerCase(Locale.ROOT);
        if (ENUM_EXCLUDED_TOKENS.contains(lower)) {
            return false;
        }
        for (String token : lower.split("_")) {
            if (ENUM_EXCLUDED_TOKENS.contains(token)) {
                return false;
            }
        }
        return true;
    }

    private static String resolveDisplayName(String comment, String fallbackIdentifier, int maxLen) {
        if (!isBlank(comment)) {
            String firstLine = comment.trim().split("[\\r\\n]+", 2)[0].trim();
            if (!firstLine.isEmpty()) {
                return truncate(firstLine, maxLen);
            }
        }
        return truncate(humanize(fallbackIdentifier), maxLen);
    }

    private static String resolveDescription(String comment, String fallback) {
        if (!isBlank(comment)) {
            return truncate(comment.trim(), 500);
        }
        return truncate(fallback, 500);
    }

    private static String humanize(String snake) {
        if (isBlank(snake)) {
            return "";
        }
        return Arrays.stream(snake.trim().split("_+"))
                .filter(part -> !part.isEmpty())
                .map(part -> Character.toUpperCase(part.charAt(0))
                        + (part.length() > 1 ? part.substring(1).toLowerCase(Locale.ROOT) : ""))
                .collect(Collectors.joining(" "));
    }

    private static String allocateUniqueCode(String preferred,
                                             String fallback,
                                             Set<String> usedCodes,
                                             int maxLen) {
        String candidate = truncate(preferred, maxLen);
        if (usedCodes.add(candidate)) {
            return candidate;
        }
        String alt = truncate(fallback, maxLen);
        if (usedCodes.add(alt)) {
            return alt;
        }
        int seq = 2;
        while (true) {
            String suffix = "_" + seq++;
            String numbered = truncate(alt, maxLen - suffix.length()) + suffix;
            if (usedCodes.add(numbered)) {
                return numbered;
            }
        }
    }

    private static String stripJsonFence(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                trimmed = trimmed.substring(firstNewline + 1).trim();
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
            }
        }
        return trimmed;
    }

    private static Set<String> normalizeLowerSet(List<String> values) {
        if (values == null || values.isEmpty()) {
            return Collections.emptySet();
        }
        return values.stream()
                .filter(v -> v != null && !v.isBlank())
                .map(v -> v.trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
    }

    private static String getStr(Map<String, Object> row, String key) {
        if (row == null) {
            return null;
        }
        Object val = row.get(key);
        if (val == null) {
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                if (key.equalsIgnoreCase(entry.getKey())) {
                    val = entry.getValue();
                    break;
                }
            }
        }
        return val == null ? null : String.valueOf(val);
    }

    private static Integer getInt(Map<String, Object> row, String key) {
        String s = getStr(row, key);
        if (isBlank(s)) {
            return null;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static String defaultStr(String value, String fallback) {
        return isBlank(value) ? fallback : value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
    }

    record TableMeta(String tableName, String tableType, String comment) {
    }

    record ColumnMeta(String tableName,
                      String columnName,
                      String dataType,
                      String udtName,
                      Integer maxLength,
                      boolean nullable,
                      Integer ordinalPosition,
                      String comment) {
    }

    record ForeignKeyMeta(String constraintName,
                          String sourceTable,
                          String targetTable,
                          List<String> sourceColumns,
                          List<String> targetColumns) {
    }

    private static final class MutableFk {
        final String constraintName;
        final String sourceTable;
        final String targetTable;
        final List<String> sourceColumns = new ArrayList<>();
        final List<String> targetColumns = new ArrayList<>();

        MutableFk(String constraintName, String sourceTable, String targetTable) {
            this.constraintName = constraintName;
            this.sourceTable = sourceTable;
            this.targetTable = targetTable;
        }
    }
}
