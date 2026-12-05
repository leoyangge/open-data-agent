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
 * Semantic metadata retriever: pgvector recall (metrics, dimensions, entities, synonyms)
 * + synonym expansion + optional rerank + keyword/catalog fallback when embeddings are unavailable.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DslRetriever {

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

        List<String> metricCodes = new ArrayList<>();
        List<String> dimensionCodes = new ArrayList<>();
        List<String> recalledEntityCodes = new ArrayList<>();
        List<DslSynonym> hitSynonyms = new ArrayList<>();
        List<DslGoldenCase> hitGoldenCases = new ArrayList<>();
        List<DslFilter> hitNamedFilters = new ArrayList<>();

        boolean vectorSucceeded = false;
        try {
            float[] questionVector = embeddingClient.embed(question);
            String vectorStr = EmbeddingClient.toVectorStr(questionVector);

            metricCodes.addAll(metaDataService.searchMetricsByVector(vectorStr, recallTopN));
            dimensionCodes.addAll(metaDataService.searchDimensionsByVector(vectorStr, recallTopN));
            recalledEntityCodes.addAll(metaDataService.searchEntitiesByVector(vectorStr, recallTopN));
            hitSynonyms.addAll(metaDataService.searchSynonymRowsByVector(vectorStr, recallTopN));
            if (goldenCaseTopK > 0) {
                List<DslGoldenCase> gc = metaDataService.searchGoldenCasesByVector(vectorStr, goldenCaseTopK);
                if (gc != null) {
                    hitGoldenCases.addAll(gc);
                }
            }
            if (namedFilterTopK > 0) {
                List<DslFilter> nf = metaDataService.searchNamedFiltersByVector(vectorStr, namedFilterTopK);
                if (nf != null) {
                    hitNamedFilters.addAll(nf);
                }
            }
            vectorSucceeded = !metricCodes.isEmpty() || !dimensionCodes.isEmpty()
                    || !recalledEntityCodes.isEmpty() || !hitSynonyms.isEmpty();
            log.info("向量召回: metrics={}, dimensions={}, entities={}, synonyms={}, namedFilters={}, goldenCases={}",
                    metricCodes.size(), dimensionCodes.size(), recalledEntityCodes.size(),
                    hitSynonyms.size(), hitNamedFilters.size(), hitGoldenCases.size());
        } catch (Exception e) {
            log.warn("Embedding/向量召回不可用，降级为关键词+全量元数据召回: {}", e.getMessage());
        }

        if (!vectorSucceeded) {
            fallbackKeywordRecall(question, metricCodes, dimensionCodes,
                    recalledEntityCodes, hitSynonyms, hitGoldenCases, hitNamedFilters);
        } else {
            if (hitGoldenCases.isEmpty() && goldenCaseTopK > 0) {
                fallbackGoldenCaseRecall(question, hitGoldenCases);
            }
            if (hitNamedFilters.isEmpty() && namedFilterTopK > 0) {
                fallbackNamedFilterRecall(question, hitNamedFilters);
            }
        }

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

    /**
     * Fallback recall when embedding service is unreachable or embeddings have not been seeded yet.
     * Ranks metadata by substring/token overlap with the user question and keeps top candidates.
     */
    private void fallbackKeywordRecall(String question,
                                       List<String> metricCodes,
                                       List<String> dimensionCodes,
                                       List<String> entityCodes,
                                       List<DslSynonym> hitSynonyms,
                                       List<DslGoldenCase> hitGoldenCases,
                                       List<DslFilter> hitNamedFilters) {
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);

        List<DslSynonym> allSynonyms = metaDataService.getAllSynonyms();
        if (allSynonyms != null) {
            for (DslSynonym s : allSynonyms) {
                if (s != null && s.getSynonymText() != null && !s.getSynonymText().isBlank()
                        && q.contains(s.getSynonymText().toLowerCase(Locale.ROOT))) {
                    hitSynonyms.add(s);
                }
            }
        }

        List<DslMetric> allMetrics = metaDataService.getAllMetrics();
        if (allMetrics != null) {
            allMetrics.stream()
                    .sorted(Comparator.comparingInt((DslMetric m) ->
                            overlapScore(q, m.getMetricName(), m.getMetricCode(), m.getDescription())).reversed())
                    .limit(recallTopN)
                    .map(DslMetric::getMetricCode)
                    .forEach(metricCodes::add);
        }

        List<DslDimension> allDimensions = metaDataService.getAllDimensions();
        if (allDimensions != null) {
            allDimensions.stream()
                    .sorted(Comparator.comparingInt((DslDimension d) ->
                            overlapScore(q, d.getDimensionName(), d.getDimensionCode(), d.getDescription())).reversed())
                    .limit(recallTopN)
                    .map(DslDimension::getDimensionCode)
                    .forEach(dimensionCodes::add);
        }

        List<DslEntity> allEntities = metaDataService.getAllEntities();
        if (allEntities != null) {
            allEntities.stream()
                    .sorted(Comparator.comparingInt((DslEntity e) ->
                            overlapScore(q, e.getEntityName(), e.getEntityCode(), e.getDescription())).reversed())
                    .limit(recallTopN)
                    .map(DslEntity::getEntityCode)
                    .forEach(entityCodes::add);
        }

        if (goldenCaseTopK > 0) {
            fallbackGoldenCaseRecall(question, hitGoldenCases);
        }
        if (namedFilterTopK > 0) {
            fallbackNamedFilterRecall(question, hitNamedFilters);
        }

        log.info("关键词降级召回: metrics={}, dimensions={}, entities={}, synonyms={}, namedFilters={}, goldenCases={}",
                metricCodes.size(), dimensionCodes.size(), entityCodes.size(),
                hitSynonyms.size(), hitNamedFilters.size(), hitGoldenCases.size());
    }

    private void fallbackNamedFilterRecall(String question, List<DslFilter> target) {
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        List<DslFilter> allFilters = metaDataService.getAllNamedFilters();
        if (allFilters == null || allFilters.isEmpty()) {
            return;
        }
        allFilters.stream()
                .filter(f -> f != null && f.getFilterCode() != null && f.getExpression() != null)
                .sorted(Comparator.comparingInt((DslFilter f) ->
                        overlapScore(q, f.getFilterName(), f.getFilterCode(), f.getDescription())).reversed())
                .limit(namedFilterTopK)
                .forEach(target::add);
    }

    private void fallbackGoldenCaseRecall(String question, List<DslGoldenCase> target) {
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        List<DslGoldenCase> allCases = metaDataService.getAllGoldenCases();
        if (allCases == null || allCases.isEmpty()) {
            return;
        }
        allCases.stream()
                .filter(c -> c != null && c.getQuestion() != null && c.getDslJson() != null)
                .sorted(Comparator.comparingInt((DslGoldenCase c) ->
                        overlapScore(q, c.getQuestion(), c.getDescription())).reversed())
                .limit(goldenCaseTopK)
                .forEach(target::add);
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
        return question.contains("多少")
                || question.contains("几个")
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
