package io.opendataagent.eval;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.config.RerankClient;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.*;
import io.opendataagent.semantic.enricher.SemanticDslEnricher;
import io.opendataagent.semantic.intent.RuleIntentClassifier;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.model.SemanticModelYamlModels.SemanticModelDocument;
import io.opendataagent.semantic.model.SemanticModelYamlService;
import io.opendataagent.semantic.security.SqlSafetyValidator;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.translator.PostgreSqlTranslator;
import io.opendataagent.semantic.validator.SemanticDslValidator;
import io.opendataagent.tools.CandidateContextTool;
import io.opendataagent.tools.DslGenerationTool;
import io.opendataagent.tools.DslRetriever;
import io.opendataagent.tools.IntentTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live End-to-End Smart Manufacturing NL2DSL2SQL Evaluation Runner.
 * <p>
 * Unlike {@link BaseCaseRegressionSuiteTest} (which tests the deterministic DSL -&gt; PostgreSQL compiler offline),
 * this runner evaluates the FULL live pipeline using your real configured LLM:
 * <pre>
 *   Natural Language Question
 *     -&gt; IntentTool (Rule + LLM)
 *     -&gt; DslRetriever (Zero-Embedding Lexical/Synonym/Enum RRF or Hybrid pgvector)
 *     -&gt; DslGenerationTool (Live LLM JSON DSL + closed-loop compile retry)
 *     -&gt; SemanticDslValidator -&gt; SemanticDslEnricher -&gt; PostgreSqlTranslator -&gt; SqlSafetyValidator
 * </pre>
 * <p>
 * Opt-in invocation (never runs during normal offline CI):
 * <pre>
 *   RUN_LIVE_E2E_EVAL=true LLM_API_KEY=... LLM_BASE_URL=https://api.deepseek.com LLM_MODEL_NAME=deepseek-chat \
 *     mvn -B test -Dtest=ManufacturingLiveE2eEvalTest
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "RUN_LIVE_E2E_EVAL", matches = "(?i)true|1|yes")
class ManufacturingLiveE2eEvalTest {

    @Test
    void evaluatesEndToEndManufacturingNl2Dsl2SqlAccuracyWithLiveLlm() throws Exception {
        String apiKey = System.getenv("LLM_API_KEY");
        assertTrue(apiKey != null && !apiKey.isBlank(),
                "LLM_API_KEY must be set when RUN_LIVE_E2E_EVAL=true");
        String baseUrl = envOrDefault("LLM_BASE_URL", "https://api.deepseek.com");
        String modelName = envOrDefault("LLM_MODEL_NAME", "deepseek-chat");

        // Load full declarative manufacturing model directly from examples/semantic-model-manufacturing.yaml
        Path yamlPath = Path.of("examples/semantic-model-manufacturing.yaml");
        String yamlText = Files.readString(yamlPath, StandardCharsets.UTF_8);
        SemanticModelYamlService yamlService = new SemanticModelYamlService(null, null, null, null);
        SemanticModelDocument doc = yamlService.parseDocument(yamlText);
        YamlBackedMetadataService metadata = YamlBackedMetadataService.fromDocument(doc);

        OpenAIChatModel chatModel = OpenAIChatModel.builder()
                .apiKey(apiKey.trim())
                .baseUrl(baseUrl.trim())
                .modelName(modelName.trim())
                .stream(false)
                .build();

        IntentTool intentTool = new IntentTool(chatModel, new RuleIntentClassifier());
        EmbeddingClient embeddingClient = new EmbeddingClient(
                envOrDefault("EMBEDDING_ENABLED", "auto"),
                envOrDefault("EMBEDDING_BASE_URL", ""),
                envOrDefault("EMBEDDING_API_KEY", ""),
                envOrDefault("EMBEDDING_MODEL", "BAAI/bge-m3"),
                "/v1/embeddings", 1500, 5000);
        RerankClient rerankClient = new RerankClient(false, "http://localhost:8083", "", "bge-reranker");
        DslRetriever retriever = new DslRetriever(metadata, embeddingClient, rerankClient);
        CandidateContextTool contextTool = new CandidateContextTool();
        DslGenerationTool dslGenTool = new DslGenerationTool(chatModel, contextTool);
        SemanticDslValidator validator = new SemanticDslValidator(metadata);
        SemanticDslEnricher enricher = new SemanticDslEnricher(metadata);
        PostgreSqlTranslator translator = new PostgreSqlTranslator();
        SqlSafetyValidator safetyValidator = new SqlSafetyValidator();

        InputStream in = getClass().getClassLoader().getResourceAsStream("eval/base_cases_manufacturing.json");
        assertNotNull(in, "Missing eval/base_cases_manufacturing.json");
        JSONArray cases = JSON.parseArray(new String(in.readAllBytes(), StandardCharsets.UTF_8));

        int totalExecutable = 0;
        int compiledClean = 0;
        int intentMatched = 0;
        long totalLatencyMs = 0L;
        List<String> failures = new ArrayList<>();

        for (int i = 0; i < cases.size(); i++) {
            JSONObject tc = cases.getJSONObject(i);
            if (!Boolean.TRUE.equals(tc.getBoolean("expectValid"))
                    || tc.getString("expectEnrichErrorContains") != null) {
                continue;
            }
            totalExecutable++;
            String id = tc.getString("id");
            String question = tc.getString("question");
            String expectedIntent = tc.getString("intent");
            Map<String, String> userCtx = new java.util.LinkedHashMap<>();
            if (tc.getJSONObject("userContext") != null) {
                tc.getJSONObject("userContext").forEach((k, v) -> userCtx.put(k, String.valueOf(v)));
            }

            long start = System.nanoTime();
            try {
                IntentResult intentRes = intentTool.classify(question);
                IntentResult.IntentType intentType = IntentResult.parseIntentType(intentRes.getIntent());
                if (expectedIntent.equalsIgnoreCase(intentType.name())) {
                    intentMatched++;
                }

                DslCandidate candidate = retriever.retrieve(question, "manufacturing");
                String candidateCtx = contextTool.buildCandidateContext(candidate);

                List<DslGenerationTool.AttemptFeedback> feedbacks = new ArrayList<>();
                boolean ok = false;
                String lastErr = null;
                for (int attempt = 1; attempt <= 3; attempt++) {
                    try {
                        SemanticQueryDSL dsl = dslGenTool.generateWithFeedback(question, intentType, candidateCtx, feedbacks);
                        var val = validator.validate(dsl, intentType);
                        if (!val.valid()) {
                            lastErr = "VALIDATE: " + val.errors();
                            feedbacks.add(new DslGenerationTool.AttemptFeedback(JSON.toJSONString(dsl), "VALIDATE", lastErr));
                            continue;
                        }
                        EnrichedQueryDSL enriched = enricher.enrich(dsl, candidate, userCtx);
                        DslTranslator.TranslatedSql sql = translator.translate(enriched);
                        safetyValidator.validate(sql.sql(), enriched);
                        ok = true;
                        break;
                    } catch (Exception ex) {
                        lastErr = ex.getMessage();
                        feedbacks.add(new DslGenerationTool.AttemptFeedback(null, "COMPILE", lastErr));
                    }
                }
                if (ok) {
                    compiledClean++;
                } else {
                    failures.add(id + " (" + question + "): " + lastErr);
                }
            } catch (Exception e) {
                failures.add(id + " (" + question + "): " + e.getMessage());
            }
            totalLatencyMs += (System.nanoTime() - start) / 1_000_000L;
        }

        double compileRate = totalExecutable == 0 ? 0.0 : (compiledClean * 100.0 / totalExecutable);
        double intentRate = totalExecutable == 0 ? 0.0 : (intentMatched * 100.0 / totalExecutable);
        double avgLatency = totalExecutable == 0 ? 0.0 : (totalLatencyMs * 1.0 / totalExecutable);

        System.out.println("\n======================================================================");
        System.out.println("  Open Data Agent — Live Smart Manufacturing E2E NL2DSL2SQL Eval");
        System.out.printf("  Model: %s (%s) | Embedding: %s%n", modelName, baseUrl, embeddingClient.isEnabled() ? "ON" : "OFF");
        System.out.println("======================================================================");
        System.out.printf("  Executable Cases        : %d%n", totalExecutable);
        System.out.printf("  Intent Match Rate       : %d/%d (%.1f%%)%n", intentMatched, totalExecutable, intentRate);
        System.out.printf("  E2E Compile+AST Pass    : %d/%d (%.1f%%)%n", compiledClean, totalExecutable, compileRate);
        System.out.printf("  Average Latency         : %.0f ms/query%n", avgLatency);
        if (!failures.isEmpty()) {
            System.out.println("  Failures:");
            failures.forEach(f -> System.out.println("    - " + f));
        }
        System.out.println("======================================================================\n");

        assertTrue(compileRate >= 80.0,
                "Expected >= 80% live E2E compile+AST pass rate, actual: " + compileRate + "%, failures=" + failures);
    }

    private static String envOrDefault(String key, String def) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? def : v;
    }

    private static final class YamlBackedMetadataService implements IDslMetaDataService {
        private final List<DslEntity> entities = new ArrayList<>();
        private final List<DslAttribute> attributes = new ArrayList<>();
        private final List<DslRelation> relations = new ArrayList<>();
        private final List<DslMetric> metrics = new ArrayList<>();
        private final List<DslDimension> dimensions = new ArrayList<>();
        private final List<DslDimensionValue> dimValues = new ArrayList<>();
        private final List<DslMetricDimension> metricDims = new ArrayList<>();
        private final List<DslFilter> filters = new ArrayList<>();
        private final List<DslSynonym> synonyms = new ArrayList<>();
        private final List<DslGoldenCase> goldenCases = new ArrayList<>();

        static YamlBackedMetadataService fromDocument(SemanticModelDocument doc) {
            YamlBackedMetadataService svc = new YamlBackedMetadataService();
            String domain = doc.getDomain() == null ? "manufacturing" : doc.getDomain();
            if (doc.getEntities() != null) {
                for (var e : doc.getEntities()) {
                    DslEntity ent = new DslEntity();
                    ent.setEntityCode(e.getCode());
                    ent.setEntityName(e.getName());
                    ent.setEntityType(e.getType());
                    ent.setDatasourceCode(e.getDatasource());
                    ent.setDomainCode(domain);
                    ent.setPhysicalTable(e.getPhysicalTable());
                    ent.setPrimaryKey(e.getPrimaryKey());
                    ent.setDefaultTimeColumn(e.getDefaultTimeColumn());
                    ent.setDescription(e.getDescription());
                    svc.entities.add(ent);
                }
            }
            if (doc.getAttributes() != null) {
                for (var a : doc.getAttributes()) {
                    DslAttribute attr = new DslAttribute();
                    attr.setEntityCode(a.getEntityCode());
                    attr.setAttributeCode(a.getCode());
                    attr.setAttributeName(a.getName());
                    attr.setPhysicalColumn(a.getPhysicalColumn());
                    attr.setDataType(a.getDataType());
                    attr.setAttributeType(a.getType());
                    attr.setIsQueryable(a.getQueryable());
                    attr.setIsAggregatable(a.getAggregatable());
                    attr.setDescription(a.getDescription());
                    svc.attributes.add(attr);
                }
            }
            if (doc.getRelations() != null) {
                for (var r : doc.getRelations()) {
                    DslRelation rel = new DslRelation();
                    rel.setRelationCode(r.getCode());
                    rel.setSourceEntity(r.getSourceEntity());
                    rel.setTargetEntity(r.getTargetEntity());
                    rel.setRelationType(r.getRelationType());
                    rel.setJoinType(r.getJoinType());
                    rel.setJoinCondition(r.getJoinCondition());
                    rel.setTableAlias(r.getTableAlias());
                    rel.setPriority(r.getPriority() == null ? 10 : r.getPriority());
                    rel.setIsDeleted(false);
                    svc.relations.add(rel);
                }
            }
            if (doc.getMetrics() != null) {
                for (var m : doc.getMetrics()) {
                    DslMetric met = new DslMetric();
                    met.setMetricCode(m.getCode());
                    met.setMetricName(m.getName());
                    met.setMetricType(m.getType());
                    met.setEntityCode(m.getEntityCode());
                    met.setAggregationType(m.getAggregationType());
                    met.setExpression(m.getExpression());
                    met.setFilterExpression(m.getFilterExpression());
                    met.setUnit(m.getUnit());
                    met.setPrecisionValue(m.getPrecisionValue());
                    met.setResultType(m.getResultType());
                    met.setPolarity(m.getPolarity());
                    met.setNumeratorExpression(m.getNumeratorExpression());
                    met.setDenominatorExpression(m.getDenominatorExpression());
                    met.setDescription(m.getDescription());
                    svc.metrics.add(met);
                }
            }
            if (doc.getDimensions() != null) {
                for (var d : doc.getDimensions()) {
                    DslDimension dim = new DslDimension();
                    dim.setDimensionCode(d.getCode());
                    dim.setDimensionName(d.getName());
                    dim.setEntityCode(d.getEntityCode());
                    dim.setAttributeCode(d.getAttributeCode());
                    dim.setDimensionType(d.getType());
                    dim.setPhysicalColumn(d.getPhysicalColumn());
                    dim.setIsQueryable(d.getQueryable());
                    dim.setDescription(d.getDescription());
                    svc.dimensions.add(dim);
                }
            }
            if (doc.getDimensionValues() != null) {
                for (var dv : doc.getDimensionValues()) {
                    DslDimensionValue v = new DslDimensionValue();
                    v.setDimensionCode(dv.getDimensionCode());
                    v.setValueCode(dv.getValueCode());
                    v.setValueName(dv.getValueName());
                    v.setPhysicalValue(dv.getPhysicalValue());
                    v.setDescription(dv.getDescription());
                    svc.dimValues.add(v);
                }
            }
            if (doc.getMetricDimensions() != null) {
                for (var md : doc.getMetricDimensions()) {
                    DslMetricDimension item = new DslMetricDimension();
                    item.setMetricCode(md.getMetricCode());
                    item.setDimensionCode(md.getDimensionCode());
                    item.setRelationType(md.getRelationType());
                    item.setIsRequired(md.getRequired());
                    svc.metricDims.add(item);
                }
            }
            if (doc.getFilters() != null) {
                for (var f : doc.getFilters()) {
                    DslFilter flt = new DslFilter();
                    flt.setFilterCode(f.getCode());
                    flt.setFilterName(f.getName());
                    flt.setEntityCode(f.getEntityCode());
                    flt.setAttributeCode(f.getAttributeCode());
                    flt.setOperatorType(f.getOperatorType());
                    flt.setFilterScope(f.getScope());
                    flt.setExpression(f.getExpression());
                    flt.setDescription(f.getDescription());
                    flt.setIsSystem(DslFilter.SCOPE_SYSTEM.equalsIgnoreCase(f.getScope()));
                    svc.filters.add(flt);
                }
            }
            if (doc.getSynonyms() != null) {
                for (var s : doc.getSynonyms()) {
                    DslSynonym syn = new DslSynonym();
                    syn.setSynonymText(s.getSynonymText());
                    syn.setObjectType(s.getObjectType());
                    syn.setObjectCode(s.getObjectCode());
                    syn.setStandardName(s.getStandardName());
                    syn.setDescription(s.getDescription());
                    svc.synonyms.add(syn);
                }
            }
            if (doc.getGoldenCases() != null) {
                for (var gc : doc.getGoldenCases()) {
                    DslGoldenCase g = new DslGoldenCase();
                    g.setCaseCode(gc.getCode());
                    g.setQuestion(gc.getQuestion());
                    g.setIntent(gc.getIntent());
                    g.setDslJson(gc.getDslJson());
                    g.setDescription(gc.getDescription());
                    g.setSource(gc.getSource());
                    svc.goldenCases.add(g);
                }
            }
            return svc;
        }

        @Override public List<DslDataSource> getAllEnabledDataSources() { return List.of(); }
        @Override public DslDataSource getDataSourceByCode(String code) { return null; }
        @Override public DslEntity getEntityByCode(String code) { return entities.stream().filter(e -> Objects.equals(e.getEntityCode(), code)).findFirst().orElse(null); }
        @Override public List<DslEntity> getEntitiesByCodes(List<String> codes) { return entities.stream().filter(e -> codes.contains(e.getEntityCode())).toList(); }
        @Override public List<DslEntity> getAllEntities() { return entities; }
        @Override public List<DslAttribute> getAttributesByEntityCode(String code) { return attributes.stream().filter(a -> Objects.equals(a.getEntityCode(), code)).toList(); }
        @Override public List<DslRelation> getAllRelations() { return relations; }
        @Override public DslMetric getMetricByCode(String code) { return metrics.stream().filter(m -> Objects.equals(m.getMetricCode(), code)).findFirst().orElse(null); }
        @Override public List<DslMetric> getMetricsByCodes(List<String> codes) { return metrics.stream().filter(m -> codes.contains(m.getMetricCode())).toList(); }
        @Override public List<DslMetric> getAllMetrics() { return metrics; }
        @Override public DslDimension getDimensionByCode(String code) { return dimensions.stream().filter(d -> Objects.equals(d.getDimensionCode(), code)).findFirst().orElse(null); }
        @Override public List<DslDimension> getDimensionsByCodes(List<String> codes) { return dimensions.stream().filter(d -> codes.contains(d.getDimensionCode())).toList(); }
        @Override public List<DslDimension> getAllDimensions() { return dimensions; }
        @Override public List<DslDimensionValue> getDimensionValuesByCodes(List<String> codes) { return dimValues.stream().filter(v -> codes.contains(v.getDimensionCode())).toList(); }
        @Override public DslMetricDimension getMetricDimension(String m, String d) { return metricDims.stream().filter(x -> Objects.equals(x.getMetricCode(), m) && Objects.equals(x.getDimensionCode(), d)).findFirst().orElse(null); }
        @Override public List<DslMetricDimension> getMetricDimensionsByMetricCode(String m) { return metricDims.stream().filter(x -> Objects.equals(x.getMetricCode(), m)).toList(); }
        @Override public List<DslFilter> getSystemFilters(String entityCode) { return filters.stream().filter(f -> DslFilter.SCOPE_SYSTEM.equalsIgnoreCase(f.getFilterScope()) && Objects.equals(f.getEntityCode(), entityCode)).toList(); }
        @Override public List<DslFilter> getRowPermissionFilters(String entityCode) { return filters.stream().filter(f -> DslFilter.SCOPE_ROW_PERMISSION.equalsIgnoreCase(f.getFilterScope()) && Objects.equals(f.getEntityCode(), entityCode)).toList(); }
        @Override public List<DslFilter> getAllNamedFilters() { return filters.stream().filter(f -> DslFilter.SCOPE_NAMED.equalsIgnoreCase(f.getFilterScope())).toList(); }
        @Override public DslFilter getFilterByCode(String filterCode) { return filters.stream().filter(f -> Objects.equals(f.getFilterCode(), filterCode)).findFirst().orElse(null); }
        @Override public List<DslFilter> searchNamedFiltersByVector(String v, int l) { return List.of(); }
        @Override public List<DslSynonym> getAllSynonyms() { return synonyms; }
        @Override public List<DslSynonym> getSynonymsByText(String text) { return synonyms.stream().filter(s -> Objects.equals(s.getSynonymText(), text)).toList(); }
        @Override public List<String> searchEntitiesByVector(String v, int l) { return List.of(); }
        @Override public List<String> searchMetricsByVector(String v, int l) { return List.of(); }
        @Override public List<String> searchDimensionsByVector(String v, int l) { return List.of(); }
        @Override public List<String> searchSynonymsByVector(String v, int l) { return List.of(); }
        @Override public List<DslSynonym> searchSynonymRowsByVector(String v, int l) { return List.of(); }
        @Override public List<DslGoldenCase> getAllGoldenCases() { return goldenCases; }
        @Override public List<DslGoldenCase> searchGoldenCasesByVector(String v, int l) { return List.of(); }
    }
}
