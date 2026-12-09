package io.opendataagent.eval;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.enums.SqlDialect;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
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
import io.opendataagent.semantic.enricher.SemanticDslEnricher;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.security.SqlSafetyValidator;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.translator.PostgreSqlTranslator;
import io.opendataagent.semantic.validator.SemanticDslValidator;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproducible offline multi-domain PostgreSQL NL2DSL2SQL benchmark runner.
 * <p>
 * Evaluates {@code src/test/resources/eval/benchmark_multi_domain.json} across:
 * <ul>
 *   <li>Domains: Smart Manufacturing ({@code manufacturing}) &amp; E-Commerce Orders ({@code ecommerce})</li>
 *   <li>Pipeline: {@link SemanticDslValidator} -&gt; {@link SemanticDslEnricher} -&gt;
 *       {@link PostgreSqlTranslator} ({@link SqlDialect#POSTGRESQL}) -&gt;
 *       {@link SqlSafetyValidator} (JSqlParser PostgreSQL AST)</li>
 *   <li>Output: Console report with exact compile pass rate, PostgreSQL SQL &amp; AST validation rate,
 *       per-domain / per-category breakdown, and average/P95 compile latency.</li>
 * </ul>
 */
class Nl2Dsl2SqlBenchmarkRunnerTest {

    private final Map<String, InMemoryDomainMetadata> domains = Map.of(
            "manufacturing", InMemoryDomainMetadata.manufacturing(),
            "ecommerce", InMemoryDomainMetadata.ecommerce()
    );

    private final PostgreSqlTranslator pgTranslator = new PostgreSqlTranslator();
    private final SqlSafetyValidator safetyValidator = new SqlSafetyValidator();

    @Test
    void runsMultiDomainPostgresBenchmarkAndReportsMetrics() throws Exception {
        assertEquals(SqlDialect.POSTGRESQL, pgTranslator.getDialect());

        InputStream in = getClass().getClassLoader()
                .getResourceAsStream("eval/benchmark_multi_domain.json");
        assertNotNull(in, "Missing eval/benchmark_multi_domain.json");
        JSONArray cases = JSON.parseArray(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        assertTrue(cases.size() >= 20, "Benchmark dataset must contain >= 20 multi-domain cases");

        int totalCases = cases.size();
        int passedCases = 0;
        List<String> failures = new ArrayList<>();
        List<Double> latenciesMs = new ArrayList<>();

        Map<String, int[]> domainStats = new LinkedHashMap<>();
        Map<String, int[]> categoryStats = new LinkedHashMap<>();
        int[] pgSqlStats = new int[]{0, 0}; // [passed, total]

        for (int i = 0; i < cases.size(); i++) {
            JSONObject tc = cases.getJSONObject(i);
            String id = tc.getString("id");
            String domain = tc.getString("domain");
            String category = tc.getString("category");

            domainStats.computeIfAbsent(domain, k -> new int[]{0, 0})[1]++;
            categoryStats.computeIfAbsent(category, k -> new int[]{0, 0})[1]++;

            long startNs = System.nanoTime();
            String failure = evaluateCase(tc, pgSqlStats);
            double elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0;
            latenciesMs.add(elapsedMs);

            if (failure == null) {
                passedCases++;
                domainStats.get(domain)[0]++;
                categoryStats.get(category)[0]++;
            } else {
                failures.add(id + " [" + domain + "/" + category + "]: " + failure);
            }
        }

        printBenchmarkReport(totalCases, passedCases, domainStats, categoryStats, pgSqlStats, latenciesMs);

        assertTrue(failures.isEmpty(),
                "Benchmark failures (" + failures.size() + "/" + totalCases + "):\n  - "
                        + String.join("\n  - ", failures));
        assertEquals(totalCases, passedCases, "All benchmark cases must pass compilation & PostgreSQL AST validation");
    }

    private String evaluateCase(JSONObject tc, int[] pgSqlStats) {
        String domain = tc.getString("domain");
        InMemoryDomainMetadata metadata = domains.get(domain);
        if (metadata == null) {
            return "Unknown benchmark domain: " + domain;
        }

        SemanticDslValidator validator = new SemanticDslValidator(metadata);
        SemanticDslEnricher enricher = new SemanticDslEnricher(metadata);

        SemanticQueryDSL dsl = JSON.parseObject(tc.getJSONObject("dsl").toJSONString(), SemanticQueryDSL.class);
        IntentResult.IntentType intent = IntentResult.parseIntentType(tc.getString("intent"));
        boolean expectValid = Boolean.TRUE.equals(tc.getBoolean("expectValid"));

        SemanticDslValidator.ValidationResult validation = validator.validate(dsl, intent);
        if (!expectValid) {
            if (validation.valid()) {
                return "Expected validation failure, but DSL passed validation";
            }
            String expectedErr = tc.getString("expectedValidationErrorContains");
            if (expectedErr != null && validation.errors().stream().noneMatch(e -> e.contains(expectedErr))) {
                return "Expected validation error containing '" + expectedErr + "', actual: " + validation.errors();
            }
            return null;
        }

        if (!validation.valid()) {
            return "Unexpected validation errors: " + validation.errors();
        }

        boolean enableRls = Boolean.TRUE.equals(tc.getBoolean("enableRls"));
        Map<String, String> userContext = new LinkedHashMap<>();
        JSONObject ctxJson = tc.getJSONObject("userContext");
        if (ctxJson != null) {
            ctxJson.forEach((k, v) -> userContext.put(k, String.valueOf(v)));
        }

        DslCandidate candidate = metadata.toCandidate(enableRls);
        String expectEnrichErr = tc.getString("expectEnrichErrorContains");
        if (expectEnrichErr != null) {
            try {
                enricher.enrich(dsl, candidate, userContext);
                return "Expected DataAgentException containing '" + expectEnrichErr + "', but enrich succeeded";
            } catch (DataAgentException ex) {
                if (ex.getMessage() == null || !ex.getMessage().contains(expectEnrichErr)) {
                    return "Expected enrich error containing '" + expectEnrichErr + "', actual: " + ex.getMessage();
                }
                return null;
            }
        }

        EnrichedQueryDSL enriched;
        try {
            enriched = enricher.enrich(dsl, candidate, userContext);
        } catch (Exception ex) {
            return "Enrichment threw " + ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }

        pgSqlStats[1]++;
        try {
            DslTranslator.TranslatedSql translated = pgTranslator.translate(enriched);
            if (translated == null || translated.sql() == null || translated.sql().isBlank()) {
                return "[PG] blank SQL";
            }
            safetyValidator.validate(translated.sql(), enriched);

            String fragErr = verifyExpectedFragments(translated.sql(), tc.getJSONArray("expectedPgContains"), "[PG]");
            if (fragErr != null) {
                return fragErr;
            }
            String paramErr = verifyExpectedParams(tc.getJSONArray("expectedParams"), translated.parameters(), "[PG]");
            if (paramErr != null) {
                return paramErr;
            }
            pgSqlStats[0]++;
            return null;
        } catch (Exception ex) {
            return "[PG] " + ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }
    }

    private String verifyExpectedFragments(String sql, JSONArray expected, String label) {
        if (expected == null) {
            return null;
        }
        for (int i = 0; i < expected.size(); i++) {
            String frag = expected.getString(i);
            if (!sql.contains(frag)) {
                return label + " missing fragment '" + frag + "' in SQL: " + sql;
            }
        }
        return null;
    }

    private String verifyExpectedParams(JSONArray expected, List<Object> actual, String label) {
        if (expected == null) {
            return null;
        }
        if (expected.size() != actual.size()) {
            return label + " param count mismatch: expected " + expected.size() + " (" + expected
                    + "), actual " + actual.size() + " (" + actual + ")";
        }
        for (int i = 0; i < expected.size(); i++) {
            Object exp = expected.get(i);
            Object act = actual.get(i);
            boolean match;
            if (act instanceof BigDecimal bd && exp instanceof Number num) {
                match = bd.compareTo(new BigDecimal(num.toString())) == 0;
            } else if (act instanceof java.sql.Date dt && exp instanceof String s) {
                match = s.equals(dt.toLocalDate().toString());
            } else {
                match = Objects.equals(exp, act);
            }
            if (!match) {
                return label + " param mismatch at index " + i + ": expected " + exp + ", actual " + act;
            }
        }
        return null;
    }

    private void printBenchmarkReport(
            int totalCases,
            int passedCases,
            Map<String, int[]> domainStats,
            Map<String, int[]> categoryStats,
            int[] pgSqlStats,
            List<Double> latenciesMs) {

        Collections.sort(latenciesMs);
        double avgMs = latenciesMs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        int p95Idx = Math.min(latenciesMs.size() - 1, (int) Math.ceil(latenciesMs.size() * 0.95) - 1);
        double p95Ms = latenciesMs.isEmpty() ? 0.0 : latenciesMs.get(Math.max(0, p95Idx));

        StringBuilder sb = new StringBuilder();
        sb.append("\n================================================================================\n");
        sb.append("  Open Data Agent v0.5.0 — Multi-Domain PostgreSQL NL2DSL2SQL Benchmark Report\n");
        sb.append("================================================================================\n");
        sb.append(String.format(Locale.ROOT, "  Overall Compile Pass Rate : %d / %d (%.2f%%)%n",
                passedCases, totalCases, totalCases == 0 ? 0.0 : passedCases * 100.0 / totalCases));
        sb.append(String.format(Locale.ROOT, "  PostgreSQL SQL + AST Pass : %d / %d (%.2f%%)%n",
                pgSqlStats[0], pgSqlStats[1],
                pgSqlStats[1] == 0 ? 0.0 : pgSqlStats[0] * 100.0 / pgSqlStats[1]));
        sb.append(String.format(Locale.ROOT, "  Compile Latency           : avg = %.2f ms | p95 = %.2f ms%n",
                avgMs, p95Ms));

        sb.append("\n  [By Domain]\n");
        domainStats.forEach((d, s) -> sb.append(String.format(Locale.ROOT,
                "    %-16s : %2d / %2d (%.1f%%)%n", d, s[0], s[1], s[1] == 0 ? 0.0 : s[0] * 100.0 / s[1])));

        sb.append("\n  [By Category]\n");
        categoryStats.forEach((c, s) -> sb.append(String.format(Locale.ROOT,
                "    %-18s : %2d / %2d (%.1f%%)%n", c, s[0], s[1], s[1] == 0 ? 0.0 : s[0] * 100.0 / s[1])));
        sb.append("================================================================================\n");
        System.out.print(sb);
    }

    /**
     * Reusable in-memory domain metadata fixture supporting Smart Manufacturing and E-Commerce domains.
     */
    private static final class InMemoryDomainMetadata implements IDslMetaDataService {

        private final List<DslEntity> entities;
        private final List<DslAttribute> attributes;
        private final List<DslRelation> relations;
        private final List<DslMetric> metrics;
        private final List<DslDimension> dimensions;
        private final List<DslDimensionValue> dimValues;
        private final List<DslFilter> namedFilters;
        private final List<DslFilter> rlsFilters;

        private InMemoryDomainMetadata(
                List<DslEntity> entities,
                List<DslAttribute> attributes,
                List<DslRelation> relations,
                List<DslMetric> metrics,
                List<DslDimension> dimensions,
                List<DslDimensionValue> dimValues,
                List<DslFilter> namedFilters,
                List<DslFilter> rlsFilters) {
            this.entities = entities;
            this.attributes = attributes;
            this.relations = relations;
            this.metrics = metrics;
            this.dimensions = dimensions;
            this.dimValues = dimValues;
            this.namedFilters = namedFilters;
            this.rlsFilters = rlsFilters;
        }

        static InMemoryDomainMetadata manufacturing() {
            return new InMemoryDomainMetadata(
                    List.of(
                            entity("workshop", "车间", "workshops", "id", null, "manufacturing"),
                            entity("production_line", "产线", "production_lines", "id", null, "manufacturing"),
                            entity("equipment", "设备", "equipments", "id", null, "manufacturing"),
                            entity("work_order", "生产工单", "work_orders", "id", "order_date", "manufacturing")
                    ),
                    List.of(
                            attr("workshop", "workshop_name", "workshop_name", "varchar"),
                            attr("workshop", "plant_area", "plant_area", "varchar"),
                            attr("production_line", "line_name", "line_name", "varchar"),
                            attr("production_line", "status", "status", "varchar"),
                            attr("work_order", "order_no", "order_no", "varchar"),
                            attr("work_order", "product_name", "product_name", "varchar"),
                            attr("work_order", "shift", "shift", "varchar"),
                            attr("work_order", "order_date", "order_date", "date"),
                            attr("work_order", "status", "status", "varchar"),
                            attr("work_order", "actual_qty", "actual_qty", "int"),
                            attr("work_order", "downtime_minutes", "downtime_minutes", "int")
                    ),
                    List.of(
                            rel("rel_line_workshop", "production_line", "workshop", "MANY_TO_ONE", "LEFT JOIN",
                                    "production_lines.workshop_id = workshops.id"),
                            rel("rel_equipment_line", "equipment", "production_line", "MANY_TO_ONE", "LEFT JOIN",
                                    "equipments.line_id = production_lines.id"),
                            rel("rel_work_order_line", "work_order", "production_line", "MANY_TO_ONE", "LEFT JOIN",
                                    "work_orders.line_id = production_lines.id")
                    ),
                    List.of(
                            metric("total_output", "work_order", "SUM", "SUM(work_orders.actual_qty)", null,
                                    "POSITIVE", null, null),
                            metric("completed_output", "work_order", "SUM", "SUM(work_orders.actual_qty)",
                                    "work_orders.status = 'COMPLETED'", "POSITIVE", null, null),
                            metric("yield_rate", "work_order", "RATIO",
                                    "ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)",
                                    null, "POSITIVE", "SUM(work_orders.good_qty)", "SUM(work_orders.actual_qty)"),
                            metric("total_downtime", "work_order", "SUM", "SUM(work_orders.downtime_minutes)", null,
                                    "NEGATIVE", null, null),
                            metric("work_order_count", "work_order", "COUNT", "COUNT(work_orders.id)", null,
                                    "NEUTRAL", null, null),
                            metric("workshop_budget_sum", "workshop", "SUM", "SUM(workshops.budget)", null,
                                    "NEUTRAL", null, null)
                    ),
                    List.of(
                            dim("workshop_name", "workshop", "workshop_name", "workshops.workshop_name"),
                            dim("plant_area", "workshop", "plant_area", "workshops.plant_area"),
                            dim("line_name", "production_line", "line_name", "production_lines.line_name"),
                            dim("shift", "work_order", "shift", "work_orders.shift"),
                            dim("order_status", "work_order", "status", "work_orders.status")
                    ),
                    List.of(
                            dimVal("plant_area", "EAST_PLANT", "东厂区", "EAST_PLANT"),
                            dimVal("plant_area", "WEST_PLANT", "西厂区", "WEST_PLANT"),
                            dimVal("shift", "DAY", "白班", "DAY"),
                            dimVal("shift", "NIGHT", "夜班", "NIGHT"),
                            dimVal("order_status", "COMPLETED", "已完工", "COMPLETED"),
                            dimVal("order_status", "DELAYED", "已延期", "DELAYED")
                    ),
                    List.of(
                            filter("abnormal_work_order", "异常工单", "work_order", DslFilter.SCOPE_NAMED,
                                    "work_orders.status = 'DELAYED' OR work_orders.downtime_minutes >= 60")
                    ),
                    List.of(
                            filter("rls_plant_area", "厂区权限", "workshop", DslFilter.SCOPE_ROW_PERMISSION,
                                    "workshops.plant_area = :user.plantArea")
                    )
            );
        }

        static InMemoryDomainMetadata ecommerce() {
            return new InMemoryDomainMetadata(
                    List.of(
                            entity("region", "销售大区", "regions", "id", null, "ecommerce"),
                            entity("customer", "客户", "customers", "id", null, "ecommerce"),
                            entity("store", "门店", "stores", "id", null, "ecommerce"),
                            entity("ec_order", "电商订单", "ec_orders", "id", "order_date", "ecommerce"),
                            entity("order_item", "订单明细", "order_items", "id", "created_date", "ecommerce")
                    ),
                    List.of(
                            attr("region", "region_name", "region_name", "varchar"),
                            attr("region", "tenant_id", "tenant_id", "varchar"),
                            attr("customer", "tier", "tier", "varchar"),
                            attr("customer", "credit_limit", "credit_limit", "decimal"),
                            attr("store", "store_name", "store_name", "varchar"),
                            attr("ec_order", "order_no", "order_no", "varchar"),
                            attr("ec_order", "order_date", "order_date", "date"),
                            attr("ec_order", "channel", "channel", "varchar"),
                            attr("ec_order", "order_status", "order_status", "varchar"),
                            attr("ec_order", "total_amount", "total_amount", "decimal"),
                            attr("order_item", "category", "category", "varchar"),
                            attr("order_item", "quantity", "quantity", "int")
                    ),
                    List.of(
                            rel("rel_customer_region", "customer", "region", "MANY_TO_ONE", "LEFT JOIN",
                                    "customers.region_id = regions.id"),
                            rel("rel_store_region", "store", "region", "MANY_TO_ONE", "LEFT JOIN",
                                    "stores.region_id = regions.id"),
                            rel("rel_order_customer", "ec_order", "customer", "MANY_TO_ONE", "LEFT JOIN",
                                    "ec_orders.customer_id = customers.id"),
                            rel("rel_order_store", "ec_order", "store", "MANY_TO_ONE", "LEFT JOIN",
                                    "ec_orders.store_id = stores.id"),
                            rel("rel_item_order", "order_item", "ec_order", "MANY_TO_ONE", "LEFT JOIN",
                                    "order_items.order_id = ec_orders.id")
                    ),
                    List.of(
                            metric("gmv", "ec_order", "SUM", "SUM(ec_orders.total_amount)", null,
                                    "POSITIVE", null, null),
                            metric("paid_gmv", "ec_order", "SUM", "SUM(ec_orders.total_amount)",
                                    "ec_orders.order_status = 'PAID'", "POSITIVE", null, null),
                            metric("order_count", "ec_order", "COUNT", "COUNT(ec_orders.id)", null,
                                    "NEUTRAL", null, null),
                            metric("avg_order_value", "ec_order", "RATIO",
                                    "ROUND(SUM(ec_orders.total_amount) * 1.0 / NULLIF(COUNT(ec_orders.id), 0), 2)",
                                    null, "POSITIVE", "SUM(ec_orders.total_amount)", "COUNT(ec_orders.id)"),
                            metric("item_qty", "order_item", "SUM", "SUM(order_items.quantity)", null,
                                    "POSITIVE", null, null),
                            metric("customer_credit_sum", "customer", "SUM", "SUM(customers.credit_limit)", null,
                                    "NEUTRAL", null, null)
                    ),
                    List.of(
                            dim("region_name", "region", "region_name", "regions.region_name"),
                            dim("customer_tier", "customer", "tier", "customers.tier"),
                            dim("store_name", "store", "store_name", "stores.store_name"),
                            dim("channel", "ec_order", "channel", "ec_orders.channel"),
                            dim("ec_order_status", "ec_order", "order_status", "ec_orders.order_status"),
                            dim("category", "order_item", "category", "order_items.category")
                    ),
                    List.of(
                            dimVal("channel", "APP", "移动端", "APP"),
                            dimVal("channel", "WEB", "网页端", "WEB"),
                            dimVal("channel", "MINIAPP", "小程序", "MINIAPP"),
                            dimVal("customer_tier", "VIP", "VIP会员", "VIP"),
                            dimVal("customer_tier", "NORMAL", "普通会员", "NORMAL"),
                            dimVal("ec_order_status", "PAID", "已支付", "PAID"),
                            dimVal("ec_order_status", "CANCELLED", "已取消", "CANCELLED"),
                            dimVal("ec_order_status", "REFUNDED", "已退款", "REFUNDED")
                    ),
                    List.of(
                            filter("high_value_order", "高客单订单", "ec_order", DslFilter.SCOPE_NAMED,
                                    "ec_orders.total_amount >= 1000")
                    ),
                    List.of(
                            filter("rls_tenant_region", "多租户隔离", "region", DslFilter.SCOPE_ROW_PERMISSION,
                                    "regions.tenant_id = :user.tenantId")
                    )
            );
        }

        DslCandidate toCandidate(boolean enableRls) {
            DslCandidate c = new DslCandidate();
            c.setEntities(entities);
            c.setAttributes(attributes);
            c.setRelations(relations);
            c.setMetrics(metrics);
            c.setDimensions(dimensions);
            c.setDimensionValues(dimValues);
            c.setSystemFilters(List.of());
            c.setNamedFilters(namedFilters);
            c.setRowPermissionFilters(enableRls ? rlsFilters : List.of());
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
        @Override public DslMetricDimension getMetricDimension(String m, String d) { return null; }
        @Override public List<DslMetricDimension> getMetricDimensionsByMetricCode(String m) { return List.of(); }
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

        private static DslEntity entity(String code, String name, String table, String pk,
                                        String defaultTimeCol, String domain) {
            DslEntity e = new DslEntity();
            e.setEntityCode(code);
            e.setEntityName(name);
            e.setPhysicalTable(table);
            e.setPrimaryKey(pk);
            e.setDefaultTimeColumn(defaultTimeCol);
            e.setDomainCode(domain);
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
                                        String polarity, String numExpr, String denExpr) {
            DslMetric m = new DslMetric();
            m.setMetricCode(code);
            m.setEntityCode(entity);
            m.setAggregationType(agg);
            m.setExpression(expr);
            m.setFilterExpression(filterExpr);
            m.setPolarity(polarity);
            m.setNumeratorExpression(numExpr);
            m.setDenominatorExpression(denExpr);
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
    }
}
