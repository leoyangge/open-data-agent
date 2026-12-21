package io.opendataagent.controller;

import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.model.entity.dsl.DslBadCase;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslRelation;
import io.opendataagent.model.entity.dsl.DslSynonym;
import io.opendataagent.semantic.bootstrap.MetadataBootstrapModels;
import io.opendataagent.semantic.bootstrap.MetadataBootstrapService;
import io.opendataagent.semantic.feedback.BadCaseService;
import io.opendataagent.semantic.metadata.DslMetaDataServiceImpl;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.model.SemanticModelYamlModels;
import io.opendataagent.semantic.model.SemanticModelYamlService;
import io.opendataagent.semantic.seed.DslEmbeddingSeedService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Semantic metadata overview, multi-datasource inspection/reload, on-demand embedding reindex,
 * and Golden/Bad Case management endpoints.
 */
@RestController
@RequestMapping("/api/v1/metadata")
@RequiredArgsConstructor
public class MetadataController {

    private final IDslMetaDataService metaDataService;
    private final DslEmbeddingSeedService embeddingSeedService;
    private final BadCaseService badCaseService;
    private final BusinessDataSourceRouter dataSourceRouter;
    private final MetadataBootstrapService bootstrapService;
    private final SemanticModelYamlService semanticModelYamlService;

    @GetMapping(value = "/overview", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> overview(
            @RequestParam(name = "domain", required = false) String domain) {
        List<DslEntity> entities = safeList(metaDataService.getAllEntities());
        if (domain != null && !domain.isBlank()) {
            String target = domain.trim();
            entities = entities.stream()
                    .filter(e -> target.equalsIgnoreCase(e.resolvedDomainCode()))
                    .toList();
        }
        Set<String> entityCodeSet = entities.stream()
                .map(DslEntity::getEntityCode)
                .collect(Collectors.toSet());

        List<DslMetric> metrics = safeList(metaDataService.getAllMetrics());
        List<DslDimension> dimensions = safeList(metaDataService.getAllDimensions());
        List<DslFilter> namedFilters = safeList(metaDataService.getAllNamedFilters());
        if (domain != null && !domain.isBlank()) {
            metrics = metrics.stream().filter(m -> entityCodeSet.contains(m.getEntityCode())).toList();
            dimensions = dimensions.stream().filter(d -> entityCodeSet.contains(d.getEntityCode())).toList();
            namedFilters = namedFilters.stream().filter(f -> entityCodeSet.contains(f.getEntityCode())).toList();
        }

        List<DslRelation> relations = safeList(metaDataService.getAllRelations());
        List<DslSynonym> synonyms = safeList(metaDataService.getAllSynonyms());
        List<DslGoldenCase> goldenCases = safeList(metaDataService.getAllGoldenCases());
        List<Map<String, Object>> datasources = dataSourceRouter.listConfiguredDataSources();

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("datasources", datasources.size());
        counts.put("entities", entities.size());
        counts.put("metrics", metrics.size());
        counts.put("dimensions", dimensions.size());
        counts.put("namedFilters", namedFilters.size());
        counts.put("relations", relations.size());
        counts.put("synonyms", synonyms.size());
        counts.put("goldenCases", goldenCases.size());
        counts.put("pendingBadCases", badCaseService.countPending());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("counts", counts);
        result.put("datasources", datasources);
        result.put("entities", entities.stream()
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("code", safe(e.getEntityCode()));
                    m.put("name", safe(e.getEntityName()));
                    m.put("table", safe(e.getPhysicalTable()));
                    m.put("datasource", e.resolvedDatasourceCode());
                    m.put("domain", e.resolvedDomainCode());
                    m.put("defaultTimeColumn", safe(e.getDefaultTimeColumn()));
                    return m;
                })
                .toList());
        result.put("metrics", metrics.stream()
                .map(m -> Map.of(
                        "code", safe(m.getMetricCode()),
                        "name", safe(m.getMetricName()),
                        "entity", safe(m.getEntityCode())))
                .toList());
        result.put("dimensions", dimensions.stream()
                .map(d -> Map.of(
                        "code", safe(d.getDimensionCode()),
                        "name", safe(d.getDimensionName()),
                        "entity", safe(d.getEntityCode())))
                .toList());
        result.put("namedFilters", namedFilters.stream()
                .map(f -> Map.of(
                        "code", safe(f.getFilterCode()),
                        "name", safe(f.getFilterName()),
                        "entity", safe(f.getEntityCode())))
                .toList());
        result.put("suggestedQuestions", buildSuggestedQuestions(entities, metrics, dimensions));
        if (metaDataService instanceof DslMetaDataServiceImpl impl) {
            result.put("cacheStats", impl.getCacheStats());
        }
        return result;
    }

    @GetMapping(value = "/datasources", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Map<String, Object>> listDataSources() {
        return dataSourceRouter.listConfiguredDataSources();
    }

    @PostMapping(value = "/datasources/reload", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> reloadDataSources() {
        int closed = dataSourceRouter.reload();
        metaDataService.evictCache();
        return Map.of("ok", true, "reloadedPools", closed);
    }

    @PostMapping(value = "/reindex", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> reindex(
            @RequestParam(name = "force", defaultValue = "false") boolean force) {
        Map<String, Integer> seeded = embeddingSeedService.reindex(force);
        metaDataService.evictCache();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("force", force);
        resp.put("seeded", seeded);
        return resp;
    }

    @GetMapping(value = "/golden-cases", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<DslGoldenCase> listGoldenCases() {
        return safeList(metaDataService.getAllGoldenCases());
    }

    @PostMapping(value = "/golden-cases",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> createGoldenCase(@RequestBody Map<String, String> body) {
        DslGoldenCase created = badCaseService.createGoldenCase(
                body.get("caseCode"),
                body.get("question"),
                body.get("intent"),
                body.get("dslJson"),
                body.get("description"),
                body.get("creator"));
        metaDataService.evictCache();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("goldenCase", created);
        return resp;
    }

    @GetMapping(value = "/bad-cases", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<DslBadCase> listBadCases(
            @RequestParam(name = "status", defaultValue = "PENDING") String status,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return safeList(badCaseService.listByStatus(status, limit));
    }

    @PostMapping(value = "/bad-cases/feedback",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> submitBadCaseFeedback(@RequestBody Map<String, String> body) {
        DslBadCase recorded = badCaseService.record(
                body.get("sessionId"),
                body.get("question"),
                body.get("intent"),
                body.get("dslJson"),
                body.get("generatedSql"),
                "USER_FEEDBACK",
                body.getOrDefault("reason", "User flagged answer as incorrect"));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", recorded != null);
        resp.put("badCase", recorded);
        return resp;
    }

    @PostMapping(value = "/bad-cases/{id}/promote",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> promoteBadCase(
            @PathVariable Long id,
            @RequestBody Map<String, String> body) {
        DslGoldenCase promoted = badCaseService.promoteToGoldenCase(
                id,
                body.get("correctedDsl"),
                body.get("intent"),
                body.get("description"),
                body.get("reviewer"));
        metaDataService.evictCache();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("goldenCase", promoted);
        return resp;
    }

    @PostMapping(value = "/bad-cases/{id}/dismiss",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> dismissBadCase(
            @PathVariable Long id,
            @RequestParam(name = "reviewer", defaultValue = "reviewer") String reviewer) {
        badCaseService.dismiss(id, reviewer);
        return Map.of("ok", true, "id", id, "status", DslBadCase.STATUS_DISMISSED);
    }

    /**
     * Scan PostgreSQL information_schema + pg_constraint + low-cardinality enums to generate a reviewable DSL draft.
     */
    @PostMapping(value = "/bootstrap",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public MetadataBootstrapModels.BootstrapDraft generateBootstrapDraft(
            @RequestBody(required = false) MetadataBootstrapModels.BootstrapRequest request) {
        return bootstrapService.generateDraft(
                request == null ? new MetadataBootstrapModels.BootstrapRequest() : request);
    }

    /**
     * Idempotently persist a reviewed bootstrap draft into dsl_* tables and optionally rebuild pgvector embeddings.
     */
    @PostMapping(value = "/bootstrap/apply",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public MetadataBootstrapModels.BootstrapApplyResult applyBootstrapDraft(
            @RequestBody MetadataBootstrapModels.BootstrapApplyRequest request) {
        MetadataBootstrapModels.BootstrapApplyResult res = bootstrapService.applyDraft(
                request != null ? request.getDraft() : null,
                request != null && request.isReindex());
        metaDataService.evictCache();
        return res;
    }

    /**
     * Export declarative semantic model YAML (Semantic Model as Code), optionally scoped to a domain.
     */
    @GetMapping(value = "/yaml/export", produces = "text/yaml;charset=UTF-8")
    public String exportSemanticModelYaml(
            @RequestParam(name = "domain", required = false) String domain) {
        return semanticModelYamlService.exportYaml(domain);
    }

    /**
     * Safely parse and validate a declarative semantic model YAML document without writing to the database.
     */
    @PostMapping(value = "/yaml/validate",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public SemanticModelYamlModels.YamlValidationResult validateSemanticModelYaml(
            @RequestBody(required = false) SemanticModelYamlModels.YamlValidateRequest request) {
        return semanticModelYamlService.validateYaml(request != null ? request.getYaml() : null);
    }

    /**
     * Validate and idempotently apply a declarative semantic model YAML document into data_agent.dsl_* tables.
     */
    @PostMapping(value = "/yaml/apply",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public SemanticModelYamlModels.YamlApplyResult applySemanticModelYaml(
            @RequestBody(required = false) SemanticModelYamlModels.YamlApplyRequest request) {
        return semanticModelYamlService.applyYaml(
                request != null ? request.getYaml() : null,
                request != null && request.isReindex());
    }

    private List<String> buildSuggestedQuestions(
            List<DslEntity> entities,
            List<DslMetric> metrics,
            List<DslDimension> dimensions) {
        List<String> suggestions = new ArrayList<>();
        if (!metrics.isEmpty()) {
            DslMetric m0 = metrics.get(0);
            suggestions.add(displayName(m0.getMetricName(), m0.getMetricCode()) + "是多少？");
        }
        if (!metrics.isEmpty() && !dimensions.isEmpty()) {
            DslMetric m0 = metrics.get(0);
            DslDimension d0 = dimensions.get(0);
            suggestions.add("按" + displayName(d0.getDimensionName(), d0.getDimensionCode())
                    + "对比" + displayName(m0.getMetricName(), m0.getMetricCode()));
        }
        if (metrics.size() > 1 && dimensions.size() > 1) {
            DslMetric m1 = metrics.get(1);
            DslDimension d1 = dimensions.get(1);
            suggestions.add("哪个" + displayName(d1.getDimensionName(), d1.getDimensionCode())
                    + "的" + displayName(m1.getMetricName(), m1.getMetricCode()) + "最高？");
        } else if (!metrics.isEmpty() && !dimensions.isEmpty()) {
            DslMetric m0 = metrics.get(0);
            DslDimension d0 = dimensions.get(0);
            suggestions.add("哪个" + displayName(d0.getDimensionName(), d0.getDimensionCode())
                    + "的" + displayName(m0.getMetricName(), m0.getMetricCode()) + "最高？");
        }
        if (!entities.isEmpty()) {
            DslEntity last = entities.get(entities.size() - 1);
            suggestions.add("列出" + displayName(last.getEntityName(), last.getEntityCode()) + "明细（前10条）");
        }
        return suggestions;
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String displayName(String name, String code) {
        return (name != null && !name.isBlank()) ? name.trim() : safe(code);
    }
}
