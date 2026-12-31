package io.opendataagent.semantic.bootstrap;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MetadataBootstrapServiceTest {

    @Mock
    private BusinessDataSourceRouter dataSourceRouter;
    @Mock
    private JdbcTemplate bizJdbc;
    @Mock
    private JdbcTemplate metaJdbc;
    @Mock
    private DslEntityMapper entityMapper;
    @Mock
    private DslAttributeMapper attributeMapper;
    @Mock
    private DslRelationMapper relationMapper;
    @Mock
    private DslDimensionMapper dimensionMapper;
    @Mock
    private DslDimensionValueMapper dimensionValueMapper;
    @Mock
    private DslMetricMapper metricMapper;
    @Mock
    private DslEmbeddingSeedService embeddingSeedService;
    @Mock
    private DataAgentModelRouter modelRouter;

    private MetadataBootstrapService service;

    @BeforeEach
    void setUp() {
        service = new MetadataBootstrapService(
                dataSourceRouter,
                metaJdbc,
                entityMapper,
                attributeMapper,
                relationMapper,
                dimensionMapper,
                dimensionValueMapper,
                metricMapper,
                embeddingSeedService,
                modelRouter
        );
    }

    @Test
    void scansSchemaBuildsEntitiesAttributesRelationsMetricsAndLowCardinalityEnums() {
        when(dataSourceRouter.resolveJdbcTemplate("mes_db")).thenReturn(bizJdbc);

        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("demo_factory")))
                .thenReturn(List.of(
                        row("table_name", "production_lines", "table_comment", "生产线表"),
                        row("table_name", "work_orders", "table_comment", "生产工单表"),
                        row("table_name", "audit_logs", "table_comment", "系统日志")
                ));

        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_COLUMNS), eq("demo_factory")))
                .thenReturn(List.of(
                        col("production_lines", "id", "bigint", "int8", null, 1, "主键"),
                        col("production_lines", "line_code", "character varying", "varchar", 32, 2, "产线编码"),
                        col("production_lines", "line_name", "character varying", "varchar", 100, 3, "产线名称"),
                        col("work_orders", "id", "bigint", "int8", null, 1, "工单ID"),
                        col("work_orders", "order_no", "character varying", "varchar", 32, 2, "工单号"),
                        col("work_orders", "line_id", "bigint", "int8", null, 3, "所属产线ID"),
                        col("work_orders", "shift", "character varying", "varchar", 16, 4, "班次"),
                        col("work_orders", "status", "character varying", "varchar", 32, 5, "工单状态"),
                        col("work_orders", "region_tag", "character varying", "varchar", 32, 6, "高基数标签"),
                        col("work_orders", "remark", "character varying", "varchar", 50, 7, "备注"),
                        col("work_orders", "order_date", "date", "date", null, 8, "生产日期"),
                        col("work_orders", "created_at", "timestamp without time zone", "timestamp", null, 9, "创建时间"),
                        col("work_orders", "actual_qty", "integer", "int4", null, 10, "实际产量"),
                        col("work_orders", "unit_cost", "numeric", "numeric", null, 11, "单位成本"),
                        col("work_orders", "downtime_minutes", "integer", "int4", null, 12, "停机时长"),
                        col("work_orders", "raw_payload", "jsonb", "jsonb", null, 13, "原始报文")
                ));

        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_PRIMARY_KEYS), eq("demo_factory")))
                .thenReturn(List.of(
                        row("table_name", "production_lines", "column_name", "id", "ordinal_position", 1),
                        row("table_name", "work_orders", "column_name", "id", "ordinal_position", 1)
                ));

        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_FOREIGN_KEYS), eq("demo_factory")))
                .thenReturn(List.of(
                        row(
                                "constraint_name", "fk_work_orders_line",
                                "source_table", "work_orders",
                                "source_column", "line_id",
                                "target_schema", "demo_factory",
                                "target_table", "production_lines",
                                "target_column", "id"
                        ),
                        // FK pointing to excluded table should be ignored
                        row(
                                "constraint_name", "fk_work_orders_audit",
                                "source_table", "work_orders",
                                "source_column", "id",
                                "target_schema", "demo_factory",
                                "target_table", "audit_logs",
                                "target_column", "id"
                        )
                ));

        // Enum sampling queries: maxEnumCardinality = 3 -> LIMIT 4
        when(bizJdbc.queryForList(
                eq("SELECT DISTINCT shift FROM demo_factory.work_orders WHERE shift IS NOT NULL LIMIT 4"),
                eq(String.class)))
                .thenReturn(List.of("DAY", "NIGHT"));
        when(bizJdbc.queryForList(
                eq("SELECT DISTINCT status FROM demo_factory.work_orders WHERE status IS NOT NULL LIMIT 4"),
                eq(String.class)))
                .thenReturn(List.of("COMPLETED", "IN_PROGRESS", "DELAYED"));
        // Exceeds cardinality limit (4 > 3) -> should NOT create enum dimension
        when(bizJdbc.queryForList(
                eq("SELECT DISTINCT region_tag FROM demo_factory.work_orders WHERE region_tag IS NOT NULL LIMIT 4"),
                eq(String.class)))
                .thenReturn(List.of("R1", "R2", "R3", "R4"));

        BootstrapRequest req = new BootstrapRequest();
        req.setDatasourceCode("mes_db");
        req.setSchemaName("demo_factory");
        req.setDomainCode("manufacturing");
        req.setExcludeTables(List.of("audit_logs"));
        req.setSampleEnumValues(true);
        req.setMaxEnumCardinality(3);
        req.setEnrichWithLlm(false);

        BootstrapDraft draft = service.generateDraft(req);

        assertEquals("mes_db", draft.getDatasourceCode());
        assertEquals("demo_factory", draft.getSchemaName());
        assertEquals("manufacturing", draft.getDomainCode());

        // Entities: production_line & work_order (audit_logs excluded)
        assertEquals(2, draft.getEntities().size());
        DslEntity lineEntity = draft.getEntities().stream()
                .filter(e -> "production_line".equals(e.getEntityCode())).findFirst().orElseThrow();
        assertEquals("demo_factory.production_lines", lineEntity.getPhysicalTable());
        assertEquals("生产线表", lineEntity.getEntityName());
        assertEquals("id", lineEntity.getPrimaryKey());
        assertNull(lineEntity.getDefaultTimeColumn());

        DslEntity woEntity = draft.getEntities().stream()
                .filter(e -> "work_order".equals(e.getEntityCode())).findFirst().orElseThrow();
        assertEquals("demo_factory.work_orders", woEntity.getPhysicalTable());
        assertEquals("生产工单表", woEntity.getEntityName());
        assertEquals("id", woEntity.getPrimaryKey());
        assertEquals("order_date", woEntity.getDefaultTimeColumn());

        // Attributes: raw_payload (jsonb) skipped; PK/FK not aggregatable; numeric measures aggregatable
        assertTrue(draft.getAttributes().stream().noneMatch(a -> "raw_payload".equals(a.getAttributeCode())));
        DslAttribute lineIdAttr = draft.getAttributes().stream()
                .filter(a -> "work_order".equals(a.getEntityCode()) && "line_id".equals(a.getAttributeCode()))
                .findFirst().orElseThrow();
        assertFalse(Boolean.TRUE.equals(lineIdAttr.getIsAggregatable()));

        DslAttribute qtyAttr = draft.getAttributes().stream()
                .filter(a -> "work_order".equals(a.getEntityCode()) && "actual_qty".equals(a.getAttributeCode()))
                .findFirst().orElseThrow();
        assertTrue(Boolean.TRUE.equals(qtyAttr.getIsAggregatable()));
        assertEquals("MEASURE", qtyAttr.getAttributeType());

        // FK Relation
        assertEquals(1, draft.getRelations().size());
        DslRelation rel = draft.getRelations().get(0);
        assertEquals("rel_work_order_production_line", rel.getRelationCode());
        assertEquals("work_order", rel.getSourceEntity());
        assertEquals("production_line", rel.getTargetEntity());
        assertEquals("MANY_TO_ONE", rel.getRelationType());
        assertEquals("LEFT JOIN", rel.getJoinType());
        assertEquals("demo_factory.work_orders.line_id = demo_factory.production_lines.id", rel.getJoinCondition());

        // Dimensions & Values: shift (2) and work_order_status (3); region_tag skipped (>3), remark/order_no/line_code/line_name never queried
        assertEquals(2, draft.getDimensions().size());
        assertTrue(draft.getDimensions().stream().anyMatch(d ->
                "shift".equals(d.getDimensionCode()) && "demo_factory.work_orders.shift".equals(d.getPhysicalColumn())));
        assertTrue(draft.getDimensions().stream().anyMatch(d ->
                "work_order_status".equals(d.getDimensionCode()) && "demo_factory.work_orders.status".equals(d.getPhysicalColumn())));
        assertEquals(5, draft.getDimensionValues().size());
        verify(bizJdbc, never()).queryForList(contains("remark"), eq(String.class));
        verify(bizJdbc, never()).queryForList(contains("order_no"), eq(String.class));
        verify(bizJdbc, never()).queryForList(contains("line_code"), eq(String.class));
        verify(bizJdbc, never()).queryForList(contains("line_name"), eq(String.class));

        // Metrics: 2 count metrics + 3 sum metrics (actual_qty, unit_cost, downtime_minutes)
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "production_line_count".equals(m.getMetricCode())
                        && "COUNT(demo_factory.production_lines.id)".equals(m.getExpression())));
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "work_order_count".equals(m.getMetricCode())
                        && "COUNT(demo_factory.work_orders.id)".equals(m.getExpression())));
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "total_actual_qty".equals(m.getMetricCode())
                        && "SUM(demo_factory.work_orders.actual_qty)".equals(m.getExpression())
                        && "INTEGER".equals(m.getResultType())));
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "total_unit_cost".equals(m.getMetricCode())
                        && "SUM(demo_factory.work_orders.unit_cost)".equals(m.getExpression())
                        && "NUMBER".equals(m.getResultType())
                        && Integer.valueOf(2).equals(m.getPrecisionValue())));
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "total_downtime_minutes".equals(m.getMetricCode())
                        && "SUM(demo_factory.work_orders.downtime_minutes)".equals(m.getExpression())));

        // Deterministic mode never touches LLM router
        verify(modelRouter, never()).resolveTier(anyString());
    }

    @Test
    void detectsDefaultTimeColumnByPriorityAndUsesBareTableForPublicSchema() {
        when(dataSourceRouter.resolveJdbcTemplate("default")).thenReturn(bizJdbc);
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("public")))
                .thenReturn(List.of(
                        row("table_name", "sales_events", "table_comment", null),
                        row("table_name", "users", "table_comment", null),
                        row("table_name", "batches", "table_comment", null)
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_COLUMNS), eq("public")))
                .thenReturn(List.of(
                        // *_date preferred over created_at and *_time
                        col("sales_events", "updated_at", "timestamp with time zone", "timestamptz", null, 1, null),
                        col("sales_events", "event_time", "timestamp without time zone", "timestamp", null, 2, null),
                        col("sales_events", "created_at", "timestamp without time zone", "timestamp", null, 3, null),
                        col("sales_events", "biz_date", "date", "date", null, 4, null),
                        // created_at preferred over *_time
                        col("users", "last_login_time", "timestamp", "timestamp", null, 1, null),
                        col("users", "created_at", "timestamp", "timestamp", null, 2, null),
                        // *_time preferred over generic timestamp
                        col("batches", "logged_ts", "timestamp", "timestamp", null, 1, null),
                        col("batches", "start_time", "timestamp", "timestamp", null, 2, null)
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_PRIMARY_KEYS), eq("public")))
                .thenReturn(List.of());
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_FOREIGN_KEYS), eq("public")))
                .thenReturn(List.of());

        BootstrapRequest req = new BootstrapRequest();
        req.setSampleEnumValues(false);
        BootstrapDraft draft = service.generateDraft(req);

        Map<String, DslEntity> byCode = new LinkedHashMap<>();
        for (DslEntity e : draft.getEntities()) {
            byCode.put(e.getEntityCode(), e);
        }

        assertEquals("sales_events", byCode.get("sales_event").getPhysicalTable());
        assertEquals("biz_date", byCode.get("sales_event").getDefaultTimeColumn());
        assertEquals("created_at", byCode.get("user").getDefaultTimeColumn());
        assertEquals("start_time", byCode.get("batch").getDefaultTimeColumn());

        // Public schema keeps bare table name consistently in count metrics (no "public." prefix)
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "sales_event_count".equals(m.getMetricCode())
                        && "COUNT(*)".equals(m.getExpression())));
    }

    @Test
    void publicSchemaUsesBareTableInRelationsMetricsAndEnumDimensions() {
        when(dataSourceRouter.resolveJdbcTemplate("default")).thenReturn(bizJdbc);
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("public")))
                .thenReturn(List.of(
                        row("table_name", "customers", "table_comment", "客户表"),
                        row("table_name", "orders", "table_comment", "订单表")
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_COLUMNS), eq("public")))
                .thenReturn(List.of(
                        col("customers", "id", "bigint", "int8", null, 1, "主键"),
                        col("orders", "id", "bigint", "int8", null, 1, "主键"),
                        col("orders", "customer_id", "bigint", "int8", null, 2, "客户ID"),
                        col("orders", "status", "character varying", "varchar", 32, 3, "状态"),
                        col("orders", "order_amount", "numeric", "numeric", null, 4, "订单金额")
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_PRIMARY_KEYS), eq("public")))
                .thenReturn(List.of(
                        row("table_name", "customers", "column_name", "id", "ordinal_position", 1),
                        row("table_name", "orders", "column_name", "id", "ordinal_position", 1)
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_FOREIGN_KEYS), eq("public")))
                .thenReturn(List.of(
                        row("constraint_name", "fk_orders_customer",
                                "source_table", "orders", "source_column", "customer_id",
                                "target_schema", "public", "target_table", "customers", "target_column", "id")
                ));
        when(bizJdbc.queryForList(
                eq("SELECT DISTINCT status FROM public.orders WHERE status IS NOT NULL LIMIT 11"),
                eq(String.class)))
                .thenReturn(List.of("PAID", "REFUNDED"));

        BootstrapRequest req = new BootstrapRequest();
        req.setSchemaName("public");
        req.setSampleEnumValues(true);
        req.setMaxEnumCardinality(10);
        req.setEnrichWithLlm(false);

        BootstrapDraft draft = service.generateDraft(req);
        assertEquals("orders.customer_id = customers.id", draft.getRelations().get(0).getJoinCondition());
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "order_count".equals(m.getMetricCode()) && "COUNT(orders.id)".equals(m.getExpression())));
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "total_order_amount".equals(m.getMetricCode()) && "SUM(orders.order_amount)".equals(m.getExpression())));
        assertTrue(draft.getDimensions().stream().anyMatch(d ->
                "order_status".equals(d.getDimensionCode()) && "orders.status".equals(d.getPhysicalColumn())));
    }

    @Test
    void blocksSqlInjectionInSchemaTableAndColumnIdentifiers() {
        BootstrapRequest badSchemaReq = new BootstrapRequest();
        badSchemaReq.setSchemaName("public; DROP TABLE dsl_entity; --");

        assertThrows(DataAgentException.class, () -> service.generateDraft(badSchemaReq));
        verify(dataSourceRouter, never()).resolveJdbcTemplate(anyString());

        // Unsafe table and column names returned from DB catalog are skipped and never interpolated into SQL
        when(dataSourceRouter.resolveJdbcTemplate("default")).thenReturn(bizJdbc);
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("public")))
                .thenReturn(List.of(
                        row("table_name", "bad;table", "table_comment", null),
                        row("table_name", "orders", "table_comment", null)
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_COLUMNS), eq("public")))
                .thenReturn(List.of(
                        col("orders", "id", "bigint", "int8", null, 1, null),
                        col("orders", "status;DROP", "varchar", "varchar", 32, 2, null)
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_PRIMARY_KEYS), eq("public")))
                .thenReturn(List.of(row("table_name", "orders", "column_name", "id", "ordinal_position", 1)));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_FOREIGN_KEYS), eq("public")))
                .thenReturn(List.of());

        BootstrapRequest req = new BootstrapRequest();
        req.setSchemaName("public");
        req.setSampleEnumValues(true);

        BootstrapDraft draft = service.generateDraft(req);
        assertEquals(1, draft.getEntities().size());
        assertEquals("order", draft.getEntities().get(0).getEntityCode());
        assertEquals(1, draft.getAttributes().size());
        assertTrue(draft.getWarnings().stream().anyMatch(w -> w.contains("bad;table")));
        assertTrue(draft.getWarnings().stream().anyMatch(w -> w.contains("status;DROP")));
        verify(bizJdbc, never()).queryForList(anyString(), eq(String.class));
    }

    @Test
    void enrichesWithFastLlmAndDegradesCleanlyOnError() {
        when(dataSourceRouter.resolveJdbcTemplate("default")).thenReturn(bizJdbc);
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("public")))
                .thenReturn(List.of(row("table_name", "orders", "table_comment", null)));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_COLUMNS), eq("public")))
                .thenReturn(List.of(col("orders", "order_amount", "numeric", "numeric", null, 1, null)));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_PRIMARY_KEYS), eq("public")))
                .thenReturn(List.of());
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_FOREIGN_KEYS), eq("public")))
                .thenReturn(List.of());

        // 1. Successful LLM enrichment
        MetadataBootstrapService successLlmService = new MetadataBootstrapService(
                dataSourceRouter, metaJdbc, entityMapper, attributeMapper, relationMapper,
                dimensionMapper, dimensionValueMapper, metricMapper, embeddingSeedService, modelRouter) {
            @Override
            protected String callFastLlm(String prompt) {
                return """
                        ```json
                        {
                          "entities": {
                            "order": { "entityName": "销售订单", "description": "客户销售订单主表" }
                          },
                          "attributes": {
                            "order.order_amount": { "attributeName": "订单金额", "description": "订单成交总金额" }
                          }
                        }
                        ```
                        """;
            }
        };

        BootstrapRequest req = new BootstrapRequest();
        req.setSampleEnumValues(false);
        req.setEnrichWithLlm(true);

        BootstrapDraft enriched = successLlmService.generateDraft(req);
        assertEquals("销售订单", enriched.getEntities().get(0).getEntityName());
        assertEquals("客户销售订单主表", enriched.getEntities().get(0).getDescription());
        assertEquals("订单金额", enriched.getAttributes().get(0).getAttributeName());
        assertEquals("订单成交总金额", enriched.getAttributes().get(0).getDescription());
        assertTrue(enriched.getWarnings().isEmpty());

        // 2. Failing LLM degrades gracefully with warning
        MetadataBootstrapService failingLlmService = new MetadataBootstrapService(
                dataSourceRouter, metaJdbc, entityMapper, attributeMapper, relationMapper,
                dimensionMapper, dimensionValueMapper, metricMapper, embeddingSeedService, modelRouter) {
            @Override
            protected String callFastLlm(String prompt) {
                throw new RuntimeException("LLM timeout");
            }
        };

        BootstrapDraft degraded = failingLlmService.generateDraft(req);
        assertEquals("Order", degraded.getEntities().get(0).getEntityName());
        assertEquals("Order Amount", degraded.getAttributes().get(0).getAttributeName());
        assertTrue(degraded.getWarnings().stream().anyMatch(w -> w.contains("LLM timeout")));
    }

    @Test
    void appliesDraftIdempotentlyAndTriggersOptionalReindex() {
        BootstrapDraft draft = buildSampleDraft();

        // First apply: nothing exists in mappers yet
        when(entityMapper.selectByEntityCode("work_order")).thenReturn(null);
        when(attributeMapper.selectByEntityCode("work_order")).thenReturn(List.of());
        when(relationMapper.selectAll()).thenReturn(List.of());
        when(dimensionMapper.selectByDimensionCode("shift")).thenReturn(null);
        when(dimensionValueMapper.selectByDimensionCode("shift")).thenReturn(List.of());
        when(metricMapper.selectByMetricCode("work_order_count")).thenReturn(null);
        when(metaJdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        when(embeddingSeedService.reindex(false)).thenReturn(Map.of("dsl_entity", 1, "dsl_metric", 1));

        BootstrapApplyResult first = service.applyDraft(draft, true);
        assertEquals(1, first.getEntitiesInserted());
        assertEquals(0, first.getEntitiesSkipped());
        assertEquals(1, first.getAttributesInserted());
        assertEquals(1, first.getRelationsInserted());
        assertEquals(1, first.getDimensionsInserted());
        assertEquals(2, first.getDimensionValuesInserted());
        assertEquals(1, first.getMetricsInserted());
        assertTrue(first.isReindexed());
        assertEquals(1, first.getReindexCounts().get("dsl_entity"));
        verify(embeddingSeedService).reindex(false);

        // Second apply: all entries already exist in mappers -> 0 inserts, all skipped, no reindex
        DslEntity existingEntity = new DslEntity();
        existingEntity.setEntityCode("work_order");
        when(entityMapper.selectByEntityCode("work_order")).thenReturn(existingEntity);

        DslAttribute existingAttr = new DslAttribute();
        existingAttr.setEntityCode("work_order");
        existingAttr.setAttributeCode("shift");
        when(attributeMapper.selectByEntityCode("work_order")).thenReturn(List.of(existingAttr));

        DslRelation existingRel = new DslRelation();
        existingRel.setRelationCode("rel_work_order_line");
        when(relationMapper.selectAll()).thenReturn(List.of(existingRel));

        DslDimension existingDim = new DslDimension();
        existingDim.setDimensionCode("shift");
        when(dimensionMapper.selectByDimensionCode("shift")).thenReturn(existingDim);

        DslDimensionValue dv1 = new DslDimensionValue();
        dv1.setDimensionCode("shift");
        dv1.setValueCode("DAY");
        DslDimensionValue dv2 = new DslDimensionValue();
        dv2.setDimensionCode("shift");
        dv2.setValueCode("NIGHT");
        when(dimensionValueMapper.selectByDimensionCode("shift")).thenReturn(List.of(dv1, dv2));

        DslMetric existingMetric = new DslMetric();
        existingMetric.setMetricCode("work_order_count");
        when(metricMapper.selectByMetricCode("work_order_count")).thenReturn(existingMetric);

        BootstrapApplyResult second = service.applyDraft(draft, false);
        assertEquals(0, second.getEntitiesInserted());
        assertEquals(1, second.getEntitiesSkipped());
        assertEquals(0, second.getAttributesInserted());
        assertEquals(1, second.getAttributesSkipped());
        assertEquals(0, second.getRelationsInserted());
        assertEquals(1, second.getRelationsSkipped());
        assertEquals(0, second.getDimensionsInserted());
        assertEquals(1, second.getDimensionsSkipped());
        assertEquals(0, second.getDimensionValuesInserted());
        assertEquals(2, second.getDimensionValuesSkipped());
        assertEquals(0, second.getMetricsInserted());
        assertEquals(1, second.getMetricsSkipped());
        assertFalse(second.isReindexed());
        assertNotNull(second.getReindexCounts());
    }

    @Test
    void singularizeHandlesCommonPluralsAndAlreadySingularNames() {
        assertEquals("workshop", MetadataBootstrapService.singularize("workshops"));
        assertEquals("production_line", MetadataBootstrapService.singularize("production_lines"));
        assertEquals("work_order", MetadataBootstrapService.singularize("work_orders"));
        assertEquals("category", MetadataBootstrapService.singularize("categories"));
        assertEquals("batch", MetadataBootstrapService.singularize("batches"));
        assertEquals("address", MetadataBootstrapService.singularize("addresses"));
        assertEquals("status", MetadataBootstrapService.singularize("status"));
        assertEquals("analysis", MetadataBootstrapService.singularize("analysis"));
    }

    @Test
    void scansBaseTablesViewsAndMaterializedViewsIncludingKeylessViewsAndIncludeFilter() {
        // Guard PostgreSQL catalog queries cover r/p/v/m and avoid information_schema.columns (which omits materialized views)
        assertTrue(MetadataBootstrapService.SQL_TABLES.contains("pg_catalog.pg_class"));
        assertTrue(MetadataBootstrapService.SQL_TABLES.contains("c.relkind IN ('r', 'p', 'v', 'm')"));
        assertTrue(MetadataBootstrapService.SQL_COLUMNS.contains("pg_catalog.pg_attribute"));
        assertTrue(MetadataBootstrapService.SQL_COLUMNS.contains("pg_catalog.pg_type"));
        assertTrue(MetadataBootstrapService.SQL_COLUMNS.contains("pg_catalog.pg_description"));
        assertTrue(MetadataBootstrapService.SQL_COLUMNS.contains("a.attnum > 0"));
        assertTrue(MetadataBootstrapService.SQL_COLUMNS.contains("NOT a.attisdropped"));
        assertTrue(MetadataBootstrapService.SQL_COLUMNS.contains("relkind IN ('r', 'p', 'v', 'm')"));

        when(dataSourceRouter.resolveJdbcTemplate("default")).thenReturn(bizJdbc);
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("analytics")))
                .thenReturn(List.of(
                        row("table_name", "dim_customers", "table_type", "BASE TABLE", "table_comment", "客户维表"),
                        row("table_name", "v_sales_orders", "table_type", "VIEW", "table_comment", "有效销售订单视图"),
                        row("table_name", "mv_daily_sales", "table_type", "MATERIALIZED VIEW", "table_comment", null),
                        row("table_name", "v_internal_debug", "table_type", "VIEW", "table_comment", "内部调试视图")
                ));

        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_COLUMNS), eq("analytics")))
                .thenReturn(List.of(
                        col("dim_customers", "id", "bigint", "int8", null, 1, "主键"),
                        col("dim_customers", "customer_name", "character varying", "varchar", 100, 2, "客户名称"),
                        col("v_sales_orders", "id", "bigint", "int8", null, 1, "订单ID"),
                        col("v_sales_orders", "biz_date", "date", "date", null, 2, "业务日期"),
                        col("v_sales_orders", "channel", "character varying", "varchar", 32, 3, "渠道"),
                        col("v_sales_orders", "net_amount", "numeric", "numeric", null, 4, "净成交额"),
                        col("v_sales_orders", "item_qty", "integer", "int4", null, 5, "商品件数"),
                        col("mv_daily_sales", "biz_date", "date", "date", null, 1, "业务日期"),
                        col("mv_daily_sales", "region_code", "character varying", "varchar", 32, 2, "大区编码"),
                        col("mv_daily_sales", "total_amount", "numeric", "numeric", null, 3, "销售总额"),
                        col("mv_daily_sales", "order_qty", "bigint", "int8", null, 4, "订单量"),
                        col("mv_daily_sales", "tags", "ARRAY", "_text", null, 5, "标签数组")
                ));

        // Only base table has PK; views and materialized views have no PK/FK constraints
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_PRIMARY_KEYS), eq("analytics")))
                .thenReturn(List.of(
                        row("table_name", "dim_customers", "column_name", "id", "ordinal_position", 1)
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_FOREIGN_KEYS), eq("analytics")))
                .thenReturn(List.of());
        when(bizJdbc.queryForList(
                eq("SELECT DISTINCT channel FROM analytics.v_sales_orders WHERE channel IS NOT NULL LIMIT 21"),
                eq(String.class)))
                .thenReturn(List.of("ONLINE", "RETAIL"));

        BootstrapRequest req = new BootstrapRequest();
        req.setSchemaName("analytics");
        req.setDomainCode("sales");
        req.setIncludeTables(List.of("dim_customers", "v_sales_orders", "mv_daily_sales"));
        req.setSampleEnumValues(true);
        req.setEnrichWithLlm(false);

        BootstrapDraft draft = service.generateDraft(req);

        assertEquals(3, draft.getEntities().size());
        assertTrue(draft.getEntities().stream().noneMatch(e -> e.getPhysicalTable().contains("v_internal_debug")));

        DslEntity dimCustomer = draft.getEntities().stream()
                .filter(e -> "dim_customer".equals(e.getEntityCode())).findFirst().orElseThrow();
        assertEquals("DIM", dimCustomer.getEntityType());
        assertEquals("analytics.dim_customers", dimCustomer.getPhysicalTable());
        assertEquals("id", dimCustomer.getPrimaryKey());

        DslEntity salesOrder = draft.getEntities().stream()
                .filter(e -> "sales_order".equals(e.getEntityCode())).findFirst().orElseThrow();
        assertEquals("FACT", salesOrder.getEntityType());
        assertEquals("analytics.v_sales_orders", salesOrder.getPhysicalTable());
        assertEquals("id", salesOrder.getPrimaryKey());
        assertEquals("biz_date", salesOrder.getDefaultTimeColumn());

        DslEntity dailySale = draft.getEntities().stream()
                .filter(e -> "daily_sale".equals(e.getEntityCode())).findFirst().orElseThrow();
        assertEquals("FACT", dailySale.getEntityType());
        assertEquals("analytics.mv_daily_sales", dailySale.getPhysicalTable());
        assertNull(dailySale.getPrimaryKey());
        assertEquals("biz_date", dailySale.getDefaultTimeColumn());
        assertTrue(dailySale.getDescription().contains("materialized view"));

        // ARRAY column skipped on materialized view
        assertTrue(draft.getAttributes().stream().noneMatch(a ->
                "daily_sale".equals(a.getEntityCode()) && "tags".equals(a.getAttributeCode())));

        // Count metrics respect PK presence vs keyless materialized view
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "sales_order_count".equals(m.getMetricCode())
                        && "COUNT(analytics.v_sales_orders.id)".equals(m.getExpression())));
        assertTrue(draft.getMetrics().stream().anyMatch(m ->
                "daily_sale_count".equals(m.getMetricCode())
                        && "COUNT(*)".equals(m.getExpression())));

        // Enum dimension sampled on view cleanly
        assertTrue(draft.getDimensions().stream().anyMatch(d ->
                "channel".equals(d.getDimensionCode())
                        && "analytics.v_sales_orders.channel".equals(d.getPhysicalColumn())));
        assertEquals(2, draft.getDimensionValues().size());
        assertTrue(draft.getRelations().isEmpty());
    }

    @Test
    void respectsIncludeViewsFalseAndReportsAccurateEmptySchemaWarning() {
        when(dataSourceRouter.resolveJdbcTemplate("default")).thenReturn(bizJdbc);
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("analytics")))
                .thenReturn(List.of(
                        row("table_name", "orders", "table_type", "BASE TABLE", "table_comment", "订单表"),
                        row("table_name", "v_orders", "table_type", "VIEW", "table_comment", "订单视图"),
                        row("table_name", "mv_orders", "table_type", "MATERIALIZED VIEW", "table_comment", "订单物化视图")
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_COLUMNS), eq("analytics")))
                .thenReturn(List.of(
                        col("orders", "id", "bigint", "int8", null, 1, "主键")
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_PRIMARY_KEYS), eq("analytics")))
                .thenReturn(List.of());
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_FOREIGN_KEYS), eq("analytics")))
                .thenReturn(List.of());

        BootstrapRequest baseOnlyReq = new BootstrapRequest();
        baseOnlyReq.setSchemaName("analytics");
        baseOnlyReq.setIncludeViews(false);
        baseOnlyReq.setSampleEnumValues(false);

        BootstrapDraft baseOnlyDraft = service.generateDraft(baseOnlyReq);
        assertEquals(1, baseOnlyDraft.getEntities().size());
        assertEquals("analytics.orders", baseOnlyDraft.getEntities().get(0).getPhysicalTable());

        // Empty schema warnings
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("analytics")))
                .thenReturn(List.of());

        BootstrapRequest emptyWithViews = new BootstrapRequest();
        emptyWithViews.setSchemaName("analytics");
        emptyWithViews.setIncludeViews(true);
        BootstrapDraft emptyViewsDraft = service.generateDraft(emptyWithViews);
        assertEquals(List.of("No eligible tables or views found in schema 'analytics'."),
                emptyViewsDraft.getWarnings());

        BootstrapRequest emptyBaseOnly = new BootstrapRequest();
        emptyBaseOnly.setSchemaName("analytics");
        emptyBaseOnly.setIncludeViews(false);
        BootstrapDraft emptyBaseDraft = service.generateDraft(emptyBaseOnly);
        assertEquals(List.of("No eligible base tables found in schema 'analytics'."),
                emptyBaseDraft.getWarnings());
    }

    @Test
    void handlesViewAndBaseTableEntityCodeCollisionCleanly() {
        when(dataSourceRouter.resolveJdbcTemplate("default")).thenReturn(bizJdbc);
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("analytics")))
                .thenReturn(List.of(
                        row("table_name", "sales_orders", "table_type", "BASE TABLE", "table_comment", "订单表"),
                        row("table_name", "v_sales_orders", "table_type", "VIEW", "table_comment", "订单视图")
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_COLUMNS), eq("analytics")))
                .thenReturn(List.of(
                        col("sales_orders", "id", "bigint", "int8", null, 1, null),
                        col("v_sales_orders", "id", "bigint", "int8", null, 1, null)
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_PRIMARY_KEYS), eq("analytics")))
                .thenReturn(List.of());
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_FOREIGN_KEYS), eq("analytics")))
                .thenReturn(List.of());

        BootstrapRequest req = new BootstrapRequest();
        req.setSchemaName("analytics");
        req.setSampleEnumValues(false);

        BootstrapDraft draft = service.generateDraft(req);
        assertEquals(2, draft.getEntities().size());
        assertEquals(
                List.of("sales_order", "v_sales_order"),
                draft.getEntities().stream().map(DslEntity::getEntityCode).toList());
    }

    @Test
    void prioritizesBaseTableOverMaterializedViewOnEntityCodeCollision() {
        assertTrue(MetadataBootstrapService.SQL_TABLES.contains(
                "ORDER BY CASE WHEN c.relkind IN ('r', 'p') THEN 0 ELSE 1 END, c.relname"));

        when(dataSourceRouter.resolveJdbcTemplate("default")).thenReturn(bizJdbc);
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_TABLES), eq("analytics")))
                .thenReturn(List.of(
                        // Deliberately return materialized view before base table (alphabetical order)
                        row("table_name", "mv_sales_orders", "table_type", "MATERIALIZED VIEW", "table_comment", "订单物化视图"),
                        row("table_name", "sales_orders", "table_type", "BASE TABLE", "table_comment", "订单表"),
                        row("table_name", "v_sales_orders", "table_type", "VIEW", "table_comment", "订单视图")
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_COLUMNS), eq("analytics")))
                .thenReturn(List.of(
                        col("mv_sales_orders", "id", "bigint", "int8", null, 1, null),
                        col("sales_orders", "id", "bigint", "int8", null, 1, null),
                        col("v_sales_orders", "id", "bigint", "int8", null, 1, null)
                ));
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_PRIMARY_KEYS), eq("analytics")))
                .thenReturn(List.of());
        when(bizJdbc.queryForList(eq(MetadataBootstrapService.SQL_FOREIGN_KEYS), eq("analytics")))
                .thenReturn(List.of());

        BootstrapRequest req = new BootstrapRequest();
        req.setSchemaName("analytics");
        req.setSampleEnumValues(false);

        BootstrapDraft draft = service.generateDraft(req);
        assertEquals(3, draft.getEntities().size());
        Map<String, String> tableToCode = new LinkedHashMap<>();
        for (DslEntity entity : draft.getEntities()) {
            tableToCode.put(entity.getPhysicalTable(), entity.getEntityCode());
        }
        assertEquals("sales_order", tableToCode.get("analytics.sales_orders"));
        assertEquals("mv_sales_order", tableToCode.get("analytics.mv_sales_orders"));
        assertEquals("v_sales_order", tableToCode.get("analytics.v_sales_orders"));
    }

    private BootstrapDraft buildSampleDraft() {
        BootstrapDraft draft = new BootstrapDraft();
        draft.setDatasourceCode("default");
        draft.setSchemaName("demo_factory");
        draft.setDomainCode("manufacturing");

        DslEntity entity = new DslEntity();
        entity.setEntityCode("work_order");
        entity.setEntityName("生产工单");
        entity.setPhysicalTable("demo_factory.work_orders");
        entity.setPrimaryKey("id");
        entity.setDefaultTimeColumn("order_date");
        draft.getEntities().add(entity);

        DslAttribute attr = new DslAttribute();
        attr.setEntityCode("work_order");
        attr.setAttributeCode("shift");
        attr.setAttributeName("班次");
        attr.setPhysicalColumn("shift");
        attr.setDataType("varchar");
        draft.getAttributes().add(attr);

        DslRelation rel = new DslRelation();
        rel.setRelationCode("rel_work_order_line");
        rel.setSourceEntity("work_order");
        rel.setTargetEntity("production_line");
        rel.setRelationType("MANY_TO_ONE");
        rel.setJoinType("LEFT JOIN");
        rel.setJoinCondition("work_orders.line_id = production_lines.id");
        draft.getRelations().add(rel);

        DslDimension dim = new DslDimension();
        dim.setDimensionCode("shift");
        dim.setDimensionName("班次");
        dim.setEntityCode("work_order");
        dim.setAttributeCode("shift");
        dim.setDimensionType("ENUM");
        dim.setPhysicalColumn("work_orders.shift");
        draft.getDimensions().add(dim);

        DslDimensionValue dvDay = new DslDimensionValue();
        dvDay.setDimensionCode("shift");
        dvDay.setValueCode("DAY");
        dvDay.setValueName("DAY");
        dvDay.setPhysicalValue("DAY");
        draft.getDimensionValues().add(dvDay);

        DslDimensionValue dvNight = new DslDimensionValue();
        dvNight.setDimensionCode("shift");
        dvNight.setValueCode("NIGHT");
        dvNight.setValueName("NIGHT");
        dvNight.setPhysicalValue("NIGHT");
        draft.getDimensionValues().add(dvNight);

        DslMetric metric = new DslMetric();
        metric.setMetricCode("work_order_count");
        metric.setMetricName("生产工单数量");
        metric.setEntityCode("work_order");
        metric.setAggregationType("COUNT");
        metric.setExpression("COUNT(work_orders.id)");
        draft.getMetrics().add(metric);

        return draft;
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> col(String table,
                                           String column,
                                           String dataType,
                                           String udtName,
                                           Integer maxLen,
                                           int ordinal,
                                           String comment) {
        return row(
                "table_name", table,
                "column_name", column,
                "data_type", dataType,
                "udt_name", udtName,
                "character_maximum_length", maxLen,
                "is_nullable", "NO",
                "ordinal_position", ordinal,
                "column_comment", comment
        );
    }
}
