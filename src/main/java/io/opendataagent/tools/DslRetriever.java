package io.opendataagent.tools;

import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.config.RerankClient;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslRelation;
import io.opendataagent.model.entity.dsl.DslSynonym;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Hybrid semantic metadata retriever: fuses pgvector cosine recall with lexical exact/substring matching
 * (metric/dimension names, dimension enum values, synonyms, named filters, golden cases) via Reciprocal Rank
 * Fusion (RRF), plus optional reranking and keyword fallback when embeddings are unavailable.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DslRetriever {

    private static final double RRF_K = 60.0;
    private static final double EXACT_MATCH_BONUS = 0.05;

    private final IDslMetaDataService metaDataService;
    private final EmbeddingClient embeddingClient;
    private final RerankClient rerankClient;

    @Value("${dsl.retriever.recall-top-n:15}")
    private int recallTopN = 15;

    @Value("${dsl.retriever.metric-top-k:5}")
    private int metricTopK = 5;

    @Value("${dsl.retriever.dimension-top-k:8}")
    private int dimensionTopK = 8;

    @Value("${dsl.retriever.entity-top-k:5}")
    private int entityTopK = 5;

    @Value("${dsl.retriever.golden-case-top-k:3}")
    private int goldenCaseTopK = 3;

    @Value("${dsl.retriever.named-filter-top-k:5}")
    private int namedFilterTopK = 5;

    public DslCandidate retrieve(String question) {
        return retrieve(question, null);
    }

    public DslCandidate retrieve(String question, String domainCode) {
        log.info("━━━ DSL Retriever 启动 (domain={}) ━━━", domainCode);

        Set<String> allowedDomainEntities = resolveAllowedDomainEntities(domainCode);

        List<String> vectorMetricCodes = new ArrayList<>();
        List<String> vectorDimensionCodes = new ArrayList<>();
        List<String> vectorEntityCodes = new ArrayList<>();
        List<DslSynonym> vectorSynonyms = new ArrayList<>();
        List<DslGoldenCase> vectorGoldenCases = new ArrayList<>();
        List<DslFilter> vectorNamedFilters = new ArrayList<>();

        boolean vectorSucceeded = false;
        try {
            float[] questionVector = embeddingClient.embed(question);
            String vectorStr = EmbeddingClient.toVectorStr(questionVector);

            vectorMetricCodes.addAll(safeList(metaDataService.searchMetricsByVector(vectorStr, recallTopN)));
            vectorDimensionCodes.addAll(safeList(metaDataService.searchDimensionsByVector(vectorStr, recallTopN)));
            vectorEntityCodes.addAll(safeList(metaDataService.searchEntitiesByVector(vectorStr, recallTopN)));
            vectorSynonyms.addAll(safeList(metaDataService.searchSynonymRowsByVector(vectorStr, recallTopN)));
            if (goldenCaseTopK > 0) {
                vectorGoldenCases.addAll(safeList(metaDataService.searchGoldenCasesByVector(vectorStr, goldenCaseTopK)));
            }
            if (namedFilterTopK > 0) {
                vectorNamedFilters.addAll(safeList(metaDataService.searchNamedFiltersByVector(vectorStr, namedFilterTopK)));
            }
            vectorSucceeded = !vectorMetricCodes.isEmpty() || !vectorDimensionCodes.isEmpty()
                    || !vectorEntityCodes.isEmpty() || !vectorSynonyms.isEmpty();
            log.info("向量召回: metrics={}, dimensions={}, entities={}, synonyms={}, namedFilters={}, goldenCases={}",
                    vectorMetricCodes.size(), vectorDimensionCodes.size(), vectorEntityCodes.size(),
                    vectorSynonyms.size(), vectorNamedFilters.size(), vectorGoldenCases.size());
        } catch (Exception e) {
            log.warn("Embedding/向量召回不可用，降级为关键词+全量元数据召回: {}", e.getMessage());
        }

        // Always run lexical + enum-value recall and fuse with vector results via RRF
        LexicalRecallResult lexical = performLexicalRecall(question, !vectorSucceeded);

        List<DslSynonym> hitSynonyms = mergeSynonyms(lexical.synonyms(), vectorSynonyms);
        Set<String> exactMetricBoosts = new LinkedHashSet<>(lexical.exactMetricCodes());
        Set<String> exactDimensionBoosts = new LinkedHashSet<>(lexical.exactDimensionCodes());
        Set<String> exactEntityBoosts = new LinkedHashSet<>(lexical.exactEntityCodes());
        for (DslSynonym s : lexical.synonyms()) {
            if (s == null || s.getObjectType() == null || s.getObjectCode() == null) {
                continue;
            }
            switch (s.getObjectType().trim().toUpperCase(Locale.ROOT)) {
                case "METRIC" -> exactMetricBoosts.add(s.getObjectCode());
                case "DIMENSION" -> exactDimensionBoosts.add(s.getObjectCode());
                case "ENTITY" -> exactEntityBoosts.add(s.getObjectCode());
                default -> { }
            }
        }

        List<String> metricCodes = fuseRrf(
                vectorMetricCodes, lexical.metricCodes(), exactMetricBoosts, recallTopN);
        List<String> dimensionCodes = fuseRrf(
                vectorDimensionCodes, lexical.dimensionCodes(), exactDimensionBoosts, recallTopN);
        List<String> recalledEntityCodes = fuseRrf(
                vectorEntityCodes, lexical.entityCodes(), exactEntityBoosts, recallTopN);

        List<DslFilter> hitNamedFilters = fuseObjectsRrf(
                vectorNamedFilters, lexical.namedFilters(), lexical.exactNamedFilterCodes(),
                DslFilter::getFilterCode, namedFilterTopK);
        List<DslGoldenCase> hitGoldenCases = fuseObjectsRrf(
                vectorGoldenCases, lexical.goldenCases(), Set.of(),
                c -> c.getCaseCode() != null ? c.getCaseCode() : c.getQuestion(), goldenCaseTopK);

        expandBySynonyms(question, hitSynonyms, metricCodes, dimensionCodes);

        List<DslMetric> candidateMetrics = preserveOrder(
                metaDataService.getMetricsByCodes(metricCodes), metricCodes, DslMetric::getMetricCode);
        List<DslDimension> candidateDimensions = preserveOrder(
                metaDataService.getDimensionsByCodes(dimensionCodes), dimensionCodes, DslDimension::getDimensionCode);

        if (allowedDomainEntities != null) {
            candidateMetrics = candidateMetrics.stream()
                    .filter(m -> m.getEntityCode() != null && allowedDomainEntities.contains(m.getEntityCode()))
                    .collect(Collectors.toList());
            candidateDimensions = candidateDimensions.stream()
                    .filter(d -> d.getEntityCode() != null && allowedDomainEntities.contains(d.getEntityCode()))
                    .collect(Collectors.toList());
            recalledEntityCodes = recalledEntityCodes.stream()
                    .filter(allowedDomainEntities::contains)
                    .collect(Collectors.toList());
            hitNamedFilters = hitNamedFilters.stream()
                    .filter(f -> f.getEntityCode() == null || allowedDomainEntities.contains(f.getEntityCode()))
                    .collect(Collectors.toList());
        }

        List<DslMetric> rerankedMetrics = rerankClient.isEnabled()
                ? rerankMetrics(question, candidateMetrics)
                : candidateMetrics;
        List<DslDimension> rerankedDimensions = rerankClient.isEnabled()
                ? rerankDimensions(question, candidateDimensions)
                : candidateDimensions;

        if (isCountQuestion(question)) {
            rerankedMetrics = boostCountMetrics(rerankedMetrics);
        }

        List<DslMetric> topMetrics = rerankedMetrics.stream()
                .limit(metricTopK).collect(Collectors.toList());
        List<DslDimension> topDimensions = rerankedDimensions.stream()
                .limit(dimensionTopK).collect(Collectors.toList());

        log.info("候选指标: {}", topMetrics.stream()
                .map(DslMetric::getMetricCode).collect(Collectors.toList()));

        Set<String> entityCodes = topMetrics.stream()
                .map(DslMetric::getEntityCode)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        for (DslSynonym s : hitSynonyms) {
            if ("ENTITY".equalsIgnoreCase(s.getObjectType()) && s.getObjectCode() != null) {
                if (allowedDomainEntities == null || allowedDomainEntities.contains(s.getObjectCode())) {
                    entityCodes.add(s.getObjectCode());
                }
            }
        }
        for (DslDimension d : topDimensions) {
            if (d.getEntityCode() != null) {
                entityCodes.add(d.getEntityCode());
            }
        }
        for (DslFilter nf : hitNamedFilters) {
            if (nf.getEntityCode() != null) {
                entityCodes.add(nf.getEntityCode());
            }
        }
        recalledEntityCodes.stream()
                .filter(Objects::nonNull)
                .limit(entityTopK)
                .forEach(entityCodes::add);

        List<DslRelation> relations = metaDataService.getAllRelations();
        entityCodes.addAll(collectBridgeEntities(entityCodes, relations));

        List<DslEntity> entities =
                metaDataService.getEntitiesByCodes(new ArrayList<>(entityCodes));
        List<DslFilter> systemFilters = entities.stream()
                .flatMap(e -> safeList(metaDataService.getSystemFilters(e.getEntityCode())).stream())
                .collect(Collectors.toList());
        List<DslFilter> rowPermissionFilters = entities.stream()
                .flatMap(e -> safeList(metaDataService.getRowPermissionFilters(e.getEntityCode())).stream())
                .collect(Collectors.toList());
        List<DslAttribute> attributes = entities.stream()
                .flatMap(e -> safeList(metaDataService.getAttributesByEntityCode(e.getEntityCode())).stream())
                .collect(Collectors.toList());
        List<DslDimensionValue> dimensionValues = metaDataService.getDimensionValuesByCodes(
                topDimensions.stream()
                        .map(DslDimension::getDimensionCode)
                        .collect(Collectors.toList()));

        DslCandidate candidate = new DslCandidate();
        candidate.setMetrics(topMetrics);
        candidate.setEntities(entities);
        candidate.setDimensions(topDimensions);
        candidate.setDimensionValues(dimensionValues);
        candidate.setSynonyms(hitSynonyms);
        candidate.setRelations(relations);
        candidate.setSystemFilters(systemFilters);
        candidate.setNamedFilters(hitNamedFilters);
        candidate.setRowPermissionFilters(rowPermissionFilters);
        candidate.setAttributes(attributes);
        candidate.setGoldenCases(hitGoldenCases);

        log.info("━━━ DSL Retriever 完成: metrics={}, dimensions={}, entities={}, namedFilters={}, goldenCases={} ━━━",
                topMetrics.size(), topDimensions.size(), entities.size(),
                hitNamedFilters.size(), hitGoldenCases.size());
        return candidate;
    }

    private Set<String> resolveAllowedDomainEntities(String domainCode) {
        if (domainCode == null || domainCode.isBlank()) {
            return null;
        }
        String target = domainCode.trim();
        List<DslEntity> all = metaDataService.getAllEntities();
        if (all == null || all.isEmpty()) {
            return null;
        }
        return all.stream()
                .filter(e -> e != null && target.equalsIgnoreCase(e.resolvedDomainCode()))
                .map(DslEntity::getEntityCode)
                .collect(Collectors.toSet());
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
    }

    /**
     * Re-orders SQL IN(...) query results to strictly preserve the ranked order produced by
     * pgvector cosine search or keyword fallback before top-K truncation.
     */
    private static <T> List<T> preserveOrder(
            List<T> items, List<String> orderedCodes, java.util.function.Function<T, String> codeGetter) {
        if (items == null || items.isEmpty() || orderedCodes == null || orderedCodes.isEmpty()) {
            return items == null ? List.of() : items;
        }
        Map<String, T> byCode = new HashMap<>(items.size());
        for (T item : items) {
            if (item != null) {
                String code = codeGetter.apply(item);
                if (code != null) {
                    byCode.putIfAbsent(code, item);
                }
            }
        }
        List<T> ordered = new ArrayList<>(items.size());
        for (String code : orderedCodes) {
            T found = byCode.remove(code);
            if (found != null) {
                ordered.add(found);
            }
        }
        ordered.addAll(byCode.values());
        return ordered;
    }

    private record LexicalRecallResult(
            List<String> metricCodes,
            Set<String> exactMetricCodes,
            List<String> dimensionCodes,
            Set<String> exactDimensionCodes,
            List<String> entityCodes,
            Set<String> exactEntityCodes,
            List<DslSynonym> synonyms,
            List<DslFilter> namedFilters,
            Set<String> exactNamedFilterCodes,
            List<DslGoldenCase> goldenCases) {
    }

    /**
     * Lexical + dimension enum value recall executed on every query and fused with pgvector via RRF.
     * When {@code includeUnmatchedCatalog} is true (embedding unavailable), zero-score catalog entries
     * are kept as fallback so vague queries still receive candidate metadata.
     */
    private LexicalRecallResult performLexicalRecall(String question, boolean includeUnmatchedCatalog) {
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);

        List<DslSynonym> hitSynonyms = new ArrayList<>();
        for (DslSynonym s : safeList(metaDataService.getAllSynonyms())) {
            if (s != null && s.getSynonymText() != null && !s.getSynonymText().isBlank()
                    && q.contains(s.getSynonymText().toLowerCase(Locale.ROOT))) {
                hitSynonyms.add(s);
            }
        }

        // Metrics
        Set<String> exactMetrics = new LinkedHashSet<>();
        List<DslMetric> allMetrics = safeList(metaDataService.getAllMetrics());
        Map<String, Integer> metricScores = new LinkedHashMap<>();
        for (DslMetric m : allMetrics) {
            if (m == null || m.getMetricCode() == null) {
                continue;
            }
            boolean exact = containsTerm(q, m.getMetricName()) || containsTerm(q, m.getMetricCode());
            if (exact) {
                exactMetrics.add(m.getMetricCode());
            }
            int score = overlapScore(q, m.getMetricName(), m.getMetricCode(), m.getDescription())
                    + (exact ? 20 : 0);
            if (score > 0 || includeUnmatchedCatalog) {
                metricScores.put(m.getMetricCode(), score);
            }
        }
        List<String> lexMetrics = metricScores.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(recallTopN)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        // Dimensions + Dimension Enum Value matching (e.g. "冲压车间" -> workshop_name, "白班" -> shift)
        Set<String> exactDimensions = new LinkedHashSet<>();
        List<DslDimension> allDimensions = safeList(metaDataService.getAllDimensions());
        List<String> allDimCodes = allDimensions.stream()
                .filter(d -> d != null && d.getDimensionCode() != null)
                .map(DslDimension::getDimensionCode)
                .toList();
        Map<String, Integer> dimEnumBoost = new HashMap<>();
        if (!allDimCodes.isEmpty()) {
            for (DslDimensionValue dv : safeList(metaDataService.getDimensionValuesByCodes(allDimCodes))) {
                if (dv == null || dv.getDimensionCode() == null) {
                    continue;
                }
                if (containsTerm(q, dv.getValueName())
                        || containsTerm(q, dv.getValueCode())
                        || containsTerm(q, dv.getPhysicalValue())) {
                    exactDimensions.add(dv.getDimensionCode());
                    dimEnumBoost.merge(dv.getDimensionCode(), 25, Integer::sum);
                }
            }
        }
        Map<String, Integer> dimScores = new LinkedHashMap<>();
        for (DslDimension d : allDimensions) {
            if (d == null || d.getDimensionCode() == null) {
                continue;
            }
            boolean exact = containsTerm(q, d.getDimensionName()) || containsTerm(q, d.getDimensionCode());
            if (exact) {
                exactDimensions.add(d.getDimensionCode());
            }
            int score = overlapScore(q, d.getDimensionName(), d.getDimensionCode(), d.getDescription())
                    + (exact ? 20 : 0)
                    + dimEnumBoost.getOrDefault(d.getDimensionCode(), 0);
            if (score > 0 || includeUnmatchedCatalog) {
                dimScores.put(d.getDimensionCode(), score);
            }
        }
        List<String> lexDimensions = dimScores.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(recallTopN)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        // Entities
        Set<String> exactEntities = new LinkedHashSet<>();
        Map<String, Integer> entityScores = new LinkedHashMap<>();
        for (DslEntity e : safeList(metaDataService.getAllEntities())) {
            if (e == null || e.getEntityCode() == null) {
                continue;
            }
            boolean exact = containsTerm(q, e.getEntityName()) || containsTerm(q, e.getEntityCode());
            if (exact) {
                exactEntities.add(e.getEntityCode());
            }
            int score = overlapScore(q, e.getEntityName(), e.getEntityCode(), e.getDescription())
                    + (exact ? 20 : 0);
            if (score > 0 || includeUnmatchedCatalog) {
                entityScores.put(e.getEntityCode(), score);
            }
        }
        List<String> lexEntities = entityScores.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(recallTopN)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        // Named filters
        Set<String> exactFilters = new LinkedHashSet<>();
        List<DslFilter> lexFilters = new ArrayList<>();
        if (namedFilterTopK > 0) {
            List<Map.Entry<DslFilter, Integer>> scored = new ArrayList<>();
            for (DslFilter f : safeList(metaDataService.getAllNamedFilters())) {
                if (f == null || f.getFilterCode() == null || f.getExpression() == null) {
                    continue;
                }
                boolean exact = containsTerm(q, f.getFilterName()) || containsTerm(q, f.getFilterCode());
                if (exact) {
                    exactFilters.add(f.getFilterCode());
                }
                int score = overlapScore(q, f.getFilterName(), f.getFilterCode(), f.getDescription())
                        + (exact ? 25 : 0);
                if (score > 0 || includeUnmatchedCatalog) {
                    scored.add(Map.entry(f, score));
                }
            }
            scored.stream()
                    .sorted(Map.Entry.<DslFilter, Integer>comparingByValue().reversed())
                    .limit(namedFilterTopK)
                    .map(Map.Entry::getKey)
                    .forEach(lexFilters::add);
        }

        // Golden cases
        List<DslGoldenCase> lexGoldens = new ArrayList<>();
        if (goldenCaseTopK > 0) {
            List<Map.Entry<DslGoldenCase, Integer>> scored = new ArrayList<>();
            for (DslGoldenCase c : safeList(metaDataService.getAllGoldenCases())) {
                if (c == null || c.getQuestion() == null || c.getDslJson() == null) {
                    continue;
                }
                int score = overlapScore(q, c.getQuestion(), c.getDescription());
                if (score > 0 || includeUnmatchedCatalog) {
                    scored.add(Map.entry(c, score));
                }
            }
            scored.stream()
                    .sorted(Map.Entry.<DslGoldenCase, Integer>comparingByValue().reversed())
                    .limit(goldenCaseTopK)
                    .map(Map.Entry::getKey)
                    .forEach(lexGoldens::add);
        }

        if (includeUnmatchedCatalog) {
            log.info("关键词降级召回: metrics={}, dimensions={}, entities={}, synonyms={}, namedFilters={}, goldenCases={}",
                    lexMetrics.size(), lexDimensions.size(), lexEntities.size(),
                    hitSynonyms.size(), lexFilters.size(), lexGoldens.size());
        } else {
            log.info("混合词汇+枚举值命中: exactMetrics={}, exactDims={}, synonyms={}, lexFilters={}",
                    exactMetrics, exactDimensions, hitSynonyms.size(), lexFilters.size());
        }

        return new LexicalRecallResult(
                lexMetrics, exactMetrics,
                lexDimensions, exactDimensions,
                lexEntities, exactEntities,
                hitSynonyms, lexFilters, exactFilters, lexGoldens);
    }

    /**
     * Reciprocal Rank Fusion (RRF) combining vector recall order with lexical/enum-value recall order,
     * giving an explicit boost to codes whose canonical name, synonym, or enum value literally appears in the question.
     */
    static List<String> fuseRrf(
            List<String> vectorRanked,
            List<String> lexicalRanked,
            Set<String> exactBoosts,
            int limit) {
        Map<String, Double> scores = new LinkedHashMap<>();
        if (vectorRanked != null) {
            for (int i = 0; i < vectorRanked.size(); i++) {
                String code = vectorRanked.get(i);
                if (code != null && !code.isBlank()) {
                    scores.merge(code, 1.0 / (RRF_K + i + 1), Double::sum);
                }
            }
        }
        if (lexicalRanked != null) {
            for (int i = 0; i < lexicalRanked.size(); i++) {
                String code = lexicalRanked.get(i);
                if (code != null && !code.isBlank()) {
                    scores.merge(code, 1.0 / (RRF_K + i + 1), Double::sum);
                }
            }
        }
        if (exactBoosts != null) {
            for (String code : exactBoosts) {
                if (code != null && !code.isBlank()) {
                    scores.merge(code, EXACT_MATCH_BONUS, Double::sum);
                }
            }
        }
        return scores.entrySet().stream()
                .sorted((a, b) -> Double.compare(b.getValue(), a.getValue()))
                .limit(Math.max(1, limit))
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
    }

    private static <T> List<T> fuseObjectsRrf(
            List<T> vectorList,
            List<T> lexicalList,
            Set<String> exactKeys,
            java.util.function.Function<T, String> keyGetter,
            int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Map<String, T> byKey = new LinkedHashMap<>();
        List<String> vecKeys = new ArrayList<>();
        for (T item : safeList(vectorList)) {
            if (item == null) continue;
            String k = keyGetter.apply(item);
            if (k != null && !k.isBlank()) {
                byKey.putIfAbsent(k, item);
                vecKeys.add(k);
            }
        }
        List<String> lexKeys = new ArrayList<>();
        for (T item : safeList(lexicalList)) {
            if (item == null) continue;
            String k = keyGetter.apply(item);
            if (k != null && !k.isBlank()) {
                byKey.putIfAbsent(k, item);
                lexKeys.add(k);
            }
        }
        List<String> fused = fuseRrf(vecKeys, lexKeys, exactKeys, limit);
        List<T> result = new ArrayList<>(fused.size());
        for (String k : fused) {
            T obj = byKey.get(k);
            if (obj != null) {
                result.add(obj);
            }
        }
        return result;
    }

    private static List<DslSynonym> mergeSynonyms(List<DslSynonym> lexical, List<DslSynonym> vector) {
        Map<String, DslSynonym> merged = new LinkedHashMap<>();
        for (DslSynonym s : safeList(lexical)) {
            if (s != null) {
                merged.putIfAbsent(synonymKey(s), s);
            }
        }
        for (DslSynonym s : safeList(vector)) {
            if (s != null) {
                merged.putIfAbsent(synonymKey(s), s);
            }
        }
        return new ArrayList<>(merged.values());
    }

    private static String synonymKey(DslSynonym s) {
        return String.valueOf(s.getSynonymText()) + "|" + s.getObjectType() + "|" + s.getObjectCode();
    }

    private static boolean containsTerm(String lowerQuestion, String rawTerm) {
        if (lowerQuestion == null || lowerQuestion.isBlank() || rawTerm == null || rawTerm.isBlank()) {
            return false;
        }
        String t = rawTerm.trim().toLowerCase(Locale.ROOT);
        if (t.length() < 2) {
            return false;
        }
        return lowerQuestion.contains(t);
    }

    private int overlapScore(String lowerQuestion, String... fields) {
        if (lowerQuestion == null || lowerQuestion.isBlank()) {
            return 0;
        }
        int score = 0;
        for (String field : fields) {
            if (field == null || field.isBlank()) {
                continue;
            }
            String lower = field.toLowerCase(Locale.ROOT);
            if (lowerQuestion.contains(lower)) {
                score += 10;
            }
            // Bigram / word overlap for Chinese & English terms
            for (int i = 0; i < lower.length() - 1; i++) {
                String bigram = lower.substring(i, i + 2);
                if (!bigram.isBlank() && lowerQuestion.contains(bigram)) {
                    score += 1;
                }
            }
        }
        return score;
    }

    private Set<String> collectBridgeEntities(Set<String> entityCodes,
                                              List<DslRelation> relations) {
        Set<String> bridges = new LinkedHashSet<>();
        List<String> list = new ArrayList<>(entityCodes);
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                List<String> pathNodes = findEntityPathNodes(list.get(i), list.get(j), relations);
                bridges.addAll(pathNodes);
            }
        }
        bridges.removeAll(entityCodes);
        return bridges;
    }

    private List<String> findEntityPathNodes(String from, String to,
                                             List<DslRelation> relations) {
        if (from.equals(to)) {
            return List.of(from);
        }
        Map<String, List<String>> graph = new HashMap<>();
        for (DslRelation r : relations) {
            graph.computeIfAbsent(r.getSourceEntity(), k -> new ArrayList<>()).add(r.getTargetEntity());
            graph.computeIfAbsent(r.getTargetEntity(), k -> new ArrayList<>()).add(r.getSourceEntity());
        }
        Queue<String> queue = new ArrayDeque<>();
        Map<String, String> prev = new HashMap<>();
        queue.add(from);
        prev.put(from, null);
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            if (cur.equals(to)) {
                break;
            }
            for (String next : graph.getOrDefault(cur, List.of())) {
                if (prev.containsKey(next)) {
                    continue;
                }
                prev.put(next, cur);
                queue.add(next);
            }
        }
        if (!prev.containsKey(to)) {
            return List.of();
        }
        List<String> path = new ArrayList<>();
        String cur = to;
        while (cur != null) {
            path.add(0, cur);
            cur = prev.get(cur);
        }
        return path;
    }

    private void expandBySynonyms(String question,
                                  List<DslSynonym> hitSynonyms,
                                  List<String> metricCodes,
                                  List<String> dimensionCodes) {
        if (hitSynonyms == null || hitSynonyms.isEmpty()) {
            return;
        }
        Set<String> metricSet = new LinkedHashSet<>(metricCodes);
        Set<String> dimensionSet = new LinkedHashSet<>(dimensionCodes);
        Set<String> entityCodes = new LinkedHashSet<>();

        for (DslSynonym s : hitSynonyms) {
            if (s.getObjectCode() == null || s.getObjectType() == null) {
                continue;
            }
            String type = s.getObjectType().trim().toUpperCase();
            switch (type) {
                case "METRIC" -> metricSet.add(s.getObjectCode());
                case "DIMENSION" -> dimensionSet.add(s.getObjectCode());
                case "ENTITY" -> entityCodes.add(s.getObjectCode());
                default -> log.debug("忽略未知同义词类型: {}", type);
            }
        }

        if (!entityCodes.isEmpty()) {
            for (DslMetric m : metaDataService.getAllMetrics()) {
                if (entityCodes.contains(m.getEntityCode())) {
                    metricSet.add(m.getMetricCode());
                }
            }
        }

        metricCodes.clear();
        metricCodes.addAll(metricSet);
        dimensionCodes.clear();
        dimensionCodes.addAll(dimensionSet);
        log.info("同义词扩展后: metrics={}, dimensions={}, question={}",
                metricCodes.size(), dimensionCodes.size(), question);
    }

    private boolean isCountQuestion(String question) {
        if (question == null) {
            return false;
        }
        return question.contains("有多少")
                || question.contains("几个")
                || question.contains("几台")
                || question.contains("几单")
                || question.contains("数量")
                || question.contains("人数")
                || question.contains("总数");
    }

    private List<DslMetric> boostCountMetrics(List<DslMetric> metrics) {
        if (metrics == null || metrics.isEmpty()) {
            return metrics;
        }
        List<DslMetric> boosted = new ArrayList<>();
        List<DslMetric> others = new ArrayList<>();
        for (DslMetric m : metrics) {
            if (isCountMetric(m)) {
                boosted.add(m);
            } else {
                others.add(m);
            }
        }
        boosted.addAll(others);
        return boosted;
    }

    private boolean isCountMetric(DslMetric m) {
        String name = (m.getMetricName() == null ? "" : m.getMetricName())
                + (m.getMetricCode() == null ? "" : m.getMetricCode())
                + (m.getDescription() == null ? "" : m.getDescription());
        String lower = name.toLowerCase();
        return lower.contains("数量")
                || lower.contains("人数")
                || lower.contains("count")
                || lower.contains("统计");
    }

    private List<DslMetric> rerankMetrics(String question, List<DslMetric> candidates) {
        if (candidates.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> documents = candidates.stream()
                .map(m -> m.getMetricName() + " "
                        + (m.getDescription() != null ? m.getDescription() : ""))
                .collect(Collectors.toList());
        List<Double> scores = rerankClient.rerank(question, documents);
        return sortByScore(candidates, scores);
    }

    private List<DslDimension> rerankDimensions(String question, List<DslDimension> candidates) {
        if (candidates.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> documents = candidates.stream()
                .map(d -> d.getDimensionName() + " "
                        + (d.getDescription() != null ? d.getDescription() : ""))
                .collect(Collectors.toList());
        List<Double> scores = rerankClient.rerank(question, documents);
        return sortByScore(candidates, scores);
    }

    private <T> List<T> sortByScore(List<T> items, List<Double> scores) {
        if (scores == null || scores.size() != items.size()) {
            return items;
        }
        List<int[]> indexed = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            indexed.add(new int[]{i, i});
        }
        indexed.sort((a, b) -> Double.compare(scores.get(b[0]), scores.get(a[0])));
        return indexed.stream().map(idx -> items.get(idx[0])).collect(Collectors.toList());
    }
}
