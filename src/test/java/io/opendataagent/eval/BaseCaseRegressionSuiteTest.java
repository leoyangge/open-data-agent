package io.opendataagent.eval;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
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
import io.opendataagent.semantic.enricher.SemanticDslEnricher;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.security.SqlSafetyValidator;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.translator.PostgreSqlTranslator;
import io.opendataagent.semantic.validator.SemanticDslValidator;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Offline Base Case regression evaluation suite (PostgreSQL).
 * Runs all canonical smart manufacturing cases through:
 * SemanticDslValidator -> SemanticDslEnricher -> PostgreSqlTranslator.
 */
class BaseCaseRegressionSuiteTest {

    private final InMemoryManufacturingMetadata metadata = new InMemoryManufacturingMetadata();
    private final PostgreSqlTranslator pgTranslator = new PostgreSqlTranslator();
    private final SqlSafetyValidator safetyValidator = new SqlSafetyValidator();

    @TestFactory
    Stream<DynamicTest> executesAllManufacturingBaseCasesOnPostgres() throws Exception {
        InputStream in = getClass().getClassLoader()
                .getResourceAsStream("eval/base_cases_manufacturing.json");
        assertNotNull(in, "Missing eval/base_cases_manufacturing.json");
        String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        JSONArray cases = JSON.parseArray(json);
        assertTrue(cases.size() >= 10, "Base case suite must contain comprehensive scenarios");

        List<DynamicTest> tests = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            JSONObject tc = cases.getJSONObject(i);
            String title = tc.getString("id") + " - " + tc.getString("name");
            tests.add(DynamicTest.dynamicTest(title, () -> runCase(tc)));
        }
        return tests.stream();
    }

    private void runCase(JSONObject tc) {
        SemanticDslValidator validator = new SemanticDslValidator(metadata);
        validator.setStrictMetricDimension(Boolean.TRUE.equals(tc.getBoolean("strictMetricDimension")));
        SemanticDslEnricher enricher = new SemanticDslEnricher(metadata);

        SemanticQueryDSL dsl = JSON.parseObject(tc.getJSONObject("dsl").toJSONString(), SemanticQueryDSL.class);
        IntentResult.IntentType intent = IntentResult.parseIntentType(tc.getString("intent"));
        boolean expectValid = Boolean.TRUE.equals(tc.getBoolean("expectValid"));

        SemanticDslValidator.ValidationResult validation = validator.validate(dsl, intent);
        if (!expectValid) {
            assertFalse(validation.valid(), "Expected validation failure for " + tc.getString("id"));
            String expectedErr = tc.getString("expectedValidationErrorContains");
            if (expectedErr != null) {
                assertTrue(validation.errors().stream().anyMatch(e -> e.contains(expectedErr)),
                        "Expected validation error containing '" + expectedErr + "', actual: " + validation.errors());
            }
            return;
        }
        assertTrue(validation.valid(),
                "Expected valid DSL for " + tc.getString("id") + ", errors: " + validation.errors());

        boolean enablePlantRls = Boolean.TRUE.equals(tc.getBoolean("enablePlantRls"));
        Map<String, String> userContext = new LinkedHashMap<>();
        JSONObject ctxJson = tc.getJSONObject("userContext");
        if (ctxJson != null) {
            ctxJson.forEach((k, v) -> userContext.put(k, String.valueOf(v)));
        }

        DslCandidate candidate = metadata.toCandidate(enablePlantRls);
        String enrichErr = tc.getString("expectEnrichErrorContains");
        if (enrichErr != null) {
            DataAgentException ex = assertThrows(DataAgentException.class,
                    () -> enricher.enrich(dsl, candidate, userContext));
            assertTrue(ex.getMessage().contains(enrichErr),
                    "Expected enrich error containing '" + enrichErr + "', actual: " + ex.getMessage());
            return;
        }

        EnrichedQueryDSL enriched = enricher.enrich(dsl, candidate, userContext);
        DslTranslator.TranslatedSql pg = pgTranslator.translate(enriched);
        // Cross-check every compiled SQL against JSqlParser AST safety & physical table whitelist
        safetyValidator.validate(pg.sql(), enriched);

        JSONArray pgExpects = tc.getJSONArray("expectedPgContains");
        if (pgExpects != null) {
            for (int j = 0; j < pgExpects.size(); j++) {
                String frag = pgExpects.getString(j);
                assertTrue(pg.sql().contains(frag),
                        "[PG] Missing fragment: " + frag + "\nActual SQL: " + pg.sql());
            }
        }

        JSONArray expectedParams = tc.getJSONArray("expectedParams");
        if (expectedParams != null) {
            assertParamsMatch(expectedParams, pg.parameters(), "[PG]");
        }
    }

    private void assertParamsMatch(JSONArray expected, List<Object> actual, String label) {
        assertEquals(expected.size(), actual.size(), label + " parameter count mismatch: " + actual);
        for (int i = 0; i < expected.size(); i++) {
            Object exp = expected.get(i);
            Object act = actual.get(i);
            if (act instanceof BigDecimal bd && exp instanceof Number num) {
                assertEquals(0, bd.compareTo(new BigDecimal(num.toString())),
                        label + " numeric param mismatch at index " + i);
            } else if (act instanceof java.sql.Date dt && exp instanceof String s) {
                assertEquals(s, dt.toLocalDate().toString(),
                        label + " date param mismatch at index " + i);
            } else if (act instanceof java.sql.Timestamp ts && exp instanceof String s) {
                String formatted = ts.toInstant()
                        .atZone(SemanticTimeRange.getDefaultZoneId())
                        .toLocalDateTime()
                        .toString();
                assertEquals(s, formatted,
                        label + " timestamp param mismatch at index " + i);
            } else {
                assertEquals(exp, act, label + " param mismatch at index " + i);
            }
        }
    }

    /**
     * Self-contained smart manufacturing semantic fixture mirroring docker/initdb/03_demo_manufacturing.sql.
     */
    private static class InMemoryManufacturingMetadata implements IDslMetaDataService {

        private final List<DslEntity> entities = List.of(
                entity("workshop", "车间", "workshops", "id", null),
                entity("production_line", "产线", "production_lines", "id", null),
                entity("equipment", "设备", "equipments", "id", null),
                entity("work_order", "生产工单", "work_orders", "id", "order_date"),
                entity("downtime_event", "设备停机事件", "downtime_events", "id", "start_time"),
                entity("defect_record", "质量不良记录", "defect_records", "id", "inspected_at")
        );

        private final List<DslAttribute> attributes = List.of(
                attr("workshop", "workshop_name", "workshop_name", "varchar"),
                attr("workshop", "plant_area", "plant_area", "varchar"),
                attr("production_line", "line_name", "line_name", "varchar"),
                attr("production_line", "status", "status", "varchar"),
                attr("equipment", "equipment_code", "equipment_code", "varchar"),
                attr("equipment", "equipment_name", "equipment_name", "varchar"),
                attr("equipment", "equipment_type", "equipment_type", "varchar"),
                attr("equipment", "status", "status", "varchar"),
                attr("work_order", "order_no", "order_no", "varchar"),
                attr("work_order", "product_name", "product_name", "varchar"),
                attr("work_order", "shift", "shift", "varchar"),
                attr("work_order", "order_date", "order_date", "date"),
                attr("work_order", "started_at", "started_at", "timestamptz"),
                attr("work_order", "status", "status", "varchar"),
                attr("work_order", "planned_qty", "planned_qty", "int"),
                attr("work_order", "actual_qty", "actual_qty", "int"),
                attr("work_order", "downtime_minutes", "downtime_minutes", "int"),
                attr("work_order", "planned_runtime_minutes", "planned_runtime_minutes", "int"),
                attr("work_order", "ideal_cycle_seconds", "ideal_cycle_seconds", "numeric"),
                attr("downtime_event", "event_no", "event_no", "varchar"),
                attr("downtime_event", "fault_category", "fault_category", "varchar"),
                attr("downtime_event", "fault_reason", "fault_reason", "varchar"),
                attr("downtime_event", "start_time", "start_time", "timestamptz"),
                attr("downtime_event", "duration_minutes", "duration_minutes", "int"),
                attr("downtime_event", "is_planned", "is_planned", "boolean"),
                attr("defect_record", "record_no", "record_no", "varchar"),
                attr("defect_record", "defect_category", "defect_category", "varchar"),
                attr("defect_record", "defect_reason", "defect_reason", "varchar"),
                attr("defect_record", "inspected_defect_qty", "defect_qty", "int"),
                attr("defect_record", "inspected_at", "inspected_at", "timestamptz"),
                attr("defect_record", "disposition", "disposition", "varchar")
        );

        private final List<DslRelation> relations = List.of(
                rel("rel_line_workshop", "production_line", "workshop",
                        "MANY_TO_ONE", "LEFT JOIN", "production_lines.workshop_id = workshops.id"),
                rel("rel_equipment_line", "equipment", "production_line",
                        "MANY_TO_ONE", "LEFT JOIN", "equipments.line_id = production_lines.id"),
                rel("rel_work_order_line", "work_order", "production_line",
                        "MANY_TO_ONE", "LEFT JOIN", "work_orders.line_id = production_lines.id"),
                rel("rel_downtime_equipment", "downtime_event", "equipment",
                        "MANY_TO_ONE", "LEFT JOIN", "downtime_events.equipment_id = equipments.id"),
                rel("rel_downtime_line", "downtime_event", "production_line",
                        "MANY_TO_ONE", "LEFT JOIN", "downtime_events.line_id = production_lines.id"),
                rel("rel_defect_work_order", "defect_record", "work_order",
                        "MANY_TO_ONE", "LEFT JOIN", "defect_records.work_order_id = work_orders.id"),
                rel("rel_defect_equipment", "defect_record", "equipment",
                        "MANY_TO_ONE", "LEFT JOIN", "defect_records.equipment_id = equipments.id")
        );

        private final List<DslMetric> metrics = List.of(
                metric("total_output", "work_order", "SUM", "SUM(work_orders.actual_qty)", null, "POSITIVE", null, null),
                metric("completed_output", "work_order", "SUM", "SUM(work_orders.actual_qty)", "work_orders.status = 'COMPLETED'", "POSITIVE", null, null),
                metric("yield_rate", "work_order", "RATIO",
                        "ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)", null,
                        "POSITIVE", "SUM(work_orders.good_qty)", "SUM(work_orders.actual_qty)"),
                metric("total_downtime", "work_order", "SUM", "SUM(work_orders.downtime_minutes)", null, "NEGATIVE", null, null),
                metric("work_order_count", "work_order", "COUNT", "COUNT(work_orders.id)", null, "NEUTRAL", null, null),
                metric("equipment_count", "equipment", "COUNT", "COUNT(equipments.id)", null, "NEUTRAL", null, null),
                metric("workshop_budget_sum", "workshop", "SUM", "SUM(workshops.budget)", null, "NEUTRAL", null, null),
                metric("oee", "work_order", "RATIO",
                        "ROUND(SUM(work_orders.good_qty * work_orders.ideal_cycle_seconds) * 100.0 / NULLIF(SUM(work_orders.planned_runtime_minutes) * 60.0, 0), 2)", null,
                        "POSITIVE", "SUM(work_orders.good_qty * work_orders.ideal_cycle_seconds)", "SUM(work_orders.planned_runtime_minutes) * 60.0"),
                metric("availability_rate", "work_order", "RATIO",
                        "ROUND(SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0)) * 100.0 / NULLIF(SUM(work_orders.planned_runtime_minutes), 0), 2)", null,
                        "POSITIVE", "SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0))", "SUM(work_orders.planned_runtime_minutes)"),
                metric("plan_achievement_rate", "work_order", "RATIO",
                        "ROUND(SUM(work_orders.actual_qty) * 100.0 / NULLIF(SUM(work_orders.planned_qty), 0), 2)", null,
                        "POSITIVE", "SUM(work_orders.actual_qty)", "SUM(work_orders.planned_qty)"),
                metric("defect_rate", "work_order", "RATIO",
                        "ROUND(SUM(work_orders.defect_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)", null,
                        "NEGATIVE", "SUM(work_orders.defect_qty)", "SUM(work_orders.actual_qty)"),
                metric("equipment_downtime", "downtime_event", "SUM", "SUM(downtime_events.duration_minutes)", null, "NEGATIVE", null, null),
                metric("downtime_count", "downtime_event", "COUNT", "COUNT(downtime_events.id)", null, "NEGATIVE", null, null),
                metric("mttr_minutes", "downtime_event", "RATIO",
                        "ROUND(SUM(downtime_events.duration_minutes) * 1.0 / NULLIF(COUNT(downtime_events.id), 0), 2)", null,
                        "NEGATIVE", "SUM(downtime_events.duration_minutes)", "COUNT(downtime_events.id)"),
                metric("defect_record_qty", "defect_record", "SUM", "SUM(defect_records.defect_qty)", null, "NEGATIVE", null, null)
        );

        private final List<DslFilter> namedFilters = List.of(
                filter("abnormal_work_order", "异常工单", "work_order", DslFilter.SCOPE_NAMED,
                        "work_orders.status = 'DELAYED' OR work_orders.downtime_minutes >= 60"),
                filter("unplanned_downtime", "非计划停机", "downtime_event", DslFilter.SCOPE_NAMED,
                        "downtime_events.is_planned = false"),
                filter("scrap_defect", "报废不良", "defect_record", DslFilter.SCOPE_NAMED,
                        "defect_records.disposition = 'SCRAP'")
        );

        private final List<DslFilter> plantRlsFilters = List.of(
                filter("rls_plant_area", "厂区权限", "workshop", DslFilter.SCOPE_ROW_PERMISSION,
                        "workshops.plant_area = :user.plantArea")
        );

        private final List<DslDimension> dimensions = List.of(
                dim("workshop_name", "workshop", "workshop_name", "workshops.workshop_name"),
                dim("plant_area", "workshop", "plant_area", "workshops.plant_area"),
                dim("line_name", "production_line", "line_name", "production_lines.line_name"),
                dim("shift", "work_order", "shift", "work_orders.shift"),
                dim("order_status", "work_order", "status", "work_orders.status"),
                dim("equipment_status", "equipment", "status", "equipments.status"),
                dim("equipment_name", "equipment", "equipment_name", "equipments.equipment_name"),
                dim("equipment_type", "equipment", "equipment_type", "equipments.equipment_type"),
                dim("fault_category", "downtime_event", "fault_category", "downtime_events.fault_category"),
                dim("defect_category", "defect_record", "defect_category", "defect_records.defect_category"),
                dim("disposition", "defect_record", "disposition", "defect_records.disposition")
        );

        private final List<DslDimensionValue> dimValues = List.of(
                dimVal("plant_area", "EAST_PLANT", "东厂区", "EAST_PLANT"),
                dimVal("plant_area", "WEST_PLANT", "西厂区", "WEST_PLANT"),
                dimVal("shift", "DAY", "白班", "DAY"),
                dimVal("shift", "NIGHT", "夜班", "NIGHT"),
                dimVal("order_status", "COMPLETED", "已完工", "COMPLETED"),
                dimVal("order_status", "DELAYED", "已延期", "DELAYED"),
                dimVal("fault_category", "SENSOR", "传感器异常", "SENSOR"),
                dimVal("fault_category", "MECHANICAL", "机械故障", "MECHANICAL"),
                dimVal("defect_category", "WELD_SPATTER", "焊渣飞溅", "WELD_SPATTER"),
                dimVal("disposition", "SCRAP", "报废", "SCRAP"),
                dimVal("disposition", "REWORK", "返工", "REWORK")
        );

        private final List<DslMetricDimension> metricDimensions = List.of(
                md("total_output", "workshop_name"),
                md("total_output", "line_name"),
                md("yield_rate", "workshop_name"),
                md("total_downtime", "workshop_name"),
                md("total_downtime", "line_name"),
                md("oee", "workshop_name"),
                md("equipment_downtime", "equipment_name"),
                md("equipment_downtime", "fault_category"),
                md("mttr_minutes", "fault_category"),
                md("defect_record_qty", "defect_category")
        );

        DslCandidate toCandidate(boolean enablePlantRls) {
            DslCandidate c = new DslCandidate();
            c.setEntities(entities);
            c.setAttributes(attributes);
            c.setRelations(relations);
            c.setMetrics(metrics);
            c.setDimensions(dimensions);
            c.setDimensionValues(dimValues);
            c.setSystemFilters(List.of());
            c.setNamedFilters(namedFilters);
            c.setRowPermissionFilters(enablePlantRls ? plantRlsFilters : List.of());
            c.setSynonyms(List.of());
            c.setGoldenCases(List.of());
            return c;
        }

        @Override public List<DslDataSource> getAllEnabledDataSources() { return List.of(); }
        @Override public DslDataSource getDataSourceByCode(String code) { return null; }
        @Override public DslEntity getEntityByCode(String code) {
            return entities.stream().filter(e -> Objects.equals(e.getEntityCode(), code)).findFirst().orElse(null);
        }
        @Override public List<DslEntity> getEntitiesByCodes(List<String> codes) {
            return entities.stream().filter(e -> codes.contains(e.getEntityCode())).toList();
        }
        @Override public List<DslEntity> getAllEntities() { return entities; }
        @Override public List<DslAttribute> getAttributesByEntityCode(String code) {
            return attributes.stream().filter(a -> Objects.equals(a.getEntityCode(), code)).toList();
        }
        @Override public List<DslRelation> getAllRelations() { return relations; }
        @Override public DslMetric getMetricByCode(String code) {
            return metrics.stream().filter(m -> Objects.equals(m.getMetricCode(), code)).findFirst().orElse(null);
        }
        @Override public List<DslMetric> getMetricsByCodes(List<String> codes) {
            return metrics.stream().filter(m -> codes.contains(m.getMetricCode())).toList();
        }
        @Override public List<DslMetric> getAllMetrics() { return metrics; }
        @Override public DslDimension getDimensionByCode(String code) {
            return dimensions.stream().filter(d -> Objects.equals(d.getDimensionCode(), code)).findFirst().orElse(null);
        }
        @Override public List<DslDimension> getDimensionsByCodes(List<String> codes) {
            return dimensions.stream().filter(d -> codes.contains(d.getDimensionCode())).toList();
        }
        @Override public List<DslDimension> getAllDimensions() { return dimensions; }
        @Override public List<DslDimensionValue> getDimensionValuesByCodes(List<String> codes) {
            return dimValues.stream().filter(v -> codes.contains(v.getDimensionCode())).toList();
        }
        @Override public DslMetricDimension getMetricDimension(String m, String d) {
            return metricDimensions.stream()
                    .filter(x -> Objects.equals(x.getMetricCode(), m) && Objects.equals(x.getDimensionCode(), d))
                    .findFirst().orElse(null);
        }
        @Override public List<DslMetricDimension> getMetricDimensionsByMetricCode(String m) {
            return metricDimensions.stream().filter(x -> Objects.equals(x.getMetricCode(), m)).toList();
        }
        @Override public List<DslFilter> getSystemFilters(String entityCode) { return List.of(); }
        @Override public List<DslFilter> getRowPermissionFilters(String entityCode) { return List.of(); }
        @Override public List<DslFilter> getAllNamedFilters() { return namedFilters; }
        @Override public DslFilter getFilterByCode(String filterCode) {
            return namedFilters.stream().filter(f -> Objects.equals(f.getFilterCode(), filterCode)).findFirst().orElse(null);
        }
        @Override public List<DslFilter> searchNamedFiltersByVector(String v, int l) { return List.of(); }
        @Override public List<DslSynonym> getAllSynonyms() { return List.of(); }
        @Override public List<DslSynonym> getSynonymsByText(String text) { return List.of(); }
        @Override public List<String> searchEntitiesByVector(String v, int l) { return List.of(); }
        @Override public List<String> searchMetricsByVector(String v, int l) { return List.of(); }
        @Override public List<String> searchDimensionsByVector(String v, int l) { return List.of(); }
        @Override public List<String> searchSynonymsByVector(String v, int l) { return List.of(); }
        @Override public List<DslSynonym> searchSynonymRowsByVector(String v, int l) { return List.of(); }
        @Override public List<DslGoldenCase> getAllGoldenCases() { return List.of(); }
        @Override public List<DslGoldenCase> searchGoldenCasesByVector(String v, int l) { return List.of(); }

        private static DslEntity entity(String code, String name, String table, String pk, String defaultTimeCol) {
            DslEntity e = new DslEntity();
            e.setEntityCode(code);
            e.setEntityName(name);
            e.setPhysicalTable(table);
            e.setPrimaryKey(pk);
            e.setDefaultTimeColumn(defaultTimeCol);
            return e;
        }
        private static DslAttribute attr(String entity, String code, String col, String type) {
            DslAttribute a = new DslAttribute();
            a.setEntityCode(entity);
            a.setAttributeCode(code);
            a.setPhysicalColumn(col);
            a.setDataType(type);
            a.setIsQueryable(true);
            return a;
        }
        private static DslRelation rel(String code, String src, String tgt, String type, String join, String cond) {
            DslRelation r = new DslRelation();
            r.setRelationCode(code);
            r.setSourceEntity(src);
            r.setTargetEntity(tgt);
            r.setRelationType(type);
            r.setJoinType(join);
            r.setJoinCondition(cond);
            r.setPriority(10);
            r.setIsDeleted(false);
            return r;
        }
        private static DslMetric metric(String code, String entity, String agg, String expr, String filterExpr,
                                        String polarity, String numeratorExpr, String denominatorExpr) {
            DslMetric m = new DslMetric();
            m.setMetricCode(code);
            m.setEntityCode(entity);
            m.setAggregationType(agg);
            m.setExpression(expr);
            m.setFilterExpression(filterExpr);
            m.setPolarity(polarity);
            m.setNumeratorExpression(numeratorExpr);
            m.setDenominatorExpression(denominatorExpr);
            return m;
        }
        private static DslFilter filter(String code, String name, String entity, String scope, String expr) {
            DslFilter f = new DslFilter();
            f.setFilterCode(code);
            f.setFilterName(name);
            f.setEntityCode(entity);
            f.setFilterScope(scope);
            f.setExpression(expr);
            f.setIsSystem(DslFilter.SCOPE_SYSTEM.equals(scope));
            return f;
        }
        private static DslDimension dim(String code, String entity, String attrCode, String col) {
            DslDimension d = new DslDimension();
            d.setDimensionCode(code);
            d.setEntityCode(entity);
            d.setAttributeCode(attrCode);
            d.setPhysicalColumn(col);
            d.setIsQueryable(true);
            return d;
        }
        private static DslDimensionValue dimVal(String dim, String code, String name, String physical) {
            DslDimensionValue v = new DslDimensionValue();
            v.setDimensionCode(dim);
            v.setValueCode(code);
            v.setValueName(name);
            v.setPhysicalValue(physical);
            return v;
        }
        private static DslMetricDimension md(String metric, String dim) {
            DslMetricDimension rel = new DslMetricDimension();
            rel.setMetricCode(metric);
            rel.setDimensionCode(dim);
            rel.setIsRequired(false);
            return rel;
        }
    }
}
