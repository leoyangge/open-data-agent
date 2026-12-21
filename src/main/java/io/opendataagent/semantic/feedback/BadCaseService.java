package io.opendataagent.semantic.feedback;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.mapper.dsl.DslBadCaseMapper;
import io.opendataagent.mapper.dsl.DslGoldenCaseMapper;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.DslBadCase;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.semantic.validator.SemanticDslValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Bad Case capture, review, and human-approved promotion into {@code dsl_golden_case}.
 * Every promoted or manually created Golden Case must pass {@link SemanticDslValidator}
 * to prevent dirty samples from polluting online Few-Shot retrieval.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BadCaseService {

    private final DslBadCaseMapper badCaseMapper;
    private final DslGoldenCaseMapper goldenCaseMapper;
    private final SemanticDslValidator validator;
    private final EmbeddingClient embeddingClient;

    /**
     * Asynchronously record a failed/denied/flagged query without blocking the main query path.
     */
    @Async("memoryArchiveExecutor")
    public void recordAsync(String sessionId,
                            String question,
                            String intent,
                            String dslJson,
                            String generatedSql,
                            String failureStage,
                            String failureReason) {
        record(sessionId, question, intent, dslJson, generatedSql, failureStage, failureReason);
    }

    /**
     * Synchronously persist a Bad Case row; swallows DB errors with warning so query paths stay resilient.
     */
    public DslBadCase record(String sessionId,
                             String question,
                             String intent,
                             String dslJson,
                             String generatedSql,
                             String failureStage,
                             String failureReason) {
        if (question == null || question.isBlank()) {
            return null;
        }
        try {
            DslBadCase bad = new DslBadCase();
            bad.setSessionId(sessionId);
            bad.setQuestion(question.trim());
            bad.setIntent(intent);
            bad.setDslJson(dslJson);
            bad.setGeneratedSql(generatedSql);
            bad.setFailureStage(failureStage == null ? "UNKNOWN" : failureStage.trim().toUpperCase(Locale.ROOT));
            bad.setFailureReason(abbreviate(failureReason, 1000));
            bad.setStatus(DslBadCase.STATUS_PENDING);
            badCaseMapper.insertBadCase(bad);
            log.info("[BadCase] Recorded stage={}, sessionId={}, question={}",
                    bad.getFailureStage(), sessionId, abbreviate(question, 80));
            return bad;
        } catch (Exception e) {
            log.warn("[BadCase] Failed to persist bad case: {}", e.getMessage());
            return null;
        }
    }

    public List<DslBadCase> listByStatus(String status, int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 200);
        return badCaseMapper.selectByStatus(status, safeLimit);
    }

    public long countPending() {
        try {
            return badCaseMapper.countByStatus(DslBadCase.STATUS_PENDING);
        } catch (Exception e) {
            log.warn("[BadCase] Failed to count pending bad cases: {}", e.getMessage());
            return 0L;
        }
    }

    /**
     * Create a validated Golden Case directly (manual curation).
     */
    public DslGoldenCase createGoldenCase(String caseCode,
                                          String question,
                                          String intent,
                                          String dslJson,
                                          String description,
                                          String creator) {
        if (question == null || question.isBlank()) {
            throw new DataAgentException("question 不能为空");
        }
        String normalizedDsl = validateAndNormalizeDsl(dslJson, intent);
        String trimmedQuestion = question.trim();
        String code = (caseCode != null && !caseCode.isBlank())
                ? caseCode.trim()
                : "gc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String operator = (creator == null || creator.isBlank()) ? "admin" : creator.trim();
        long now = System.currentTimeMillis();

        DslGoldenCase gc = new DslGoldenCase();
        gc.setCaseCode(code);
        gc.setQuestion(trimmedQuestion);
        gc.setIntent(resolveIntentName(intent, normalizedDsl));
        gc.setDslJson(normalizedDsl);
        gc.setDescription(resolveDescription(description, trimmedQuestion));
        gc.setSource("MANUAL");
        gc.setCreator(operator);
        gc.setCreatedDt(now);
        gc.setLastEditor(operator);
        gc.setLastEditedDt(now);
        goldenCaseMapper.insertCase(gc);

        trySeedGoldenCaseEmbedding(gc);
        return gc;
    }

    /**
     * Human-reviewed promotion: validates corrected DSL, inserts into {@code dsl_golden_case},
     * attempts immediate embedding, and marks the Bad Case as PROMOTED.
     */
    public DslGoldenCase promoteToGoldenCase(Long badCaseId,
                                             String correctedDslJson,
                                             String intent,
                                             String description,
                                             String reviewer) {
        DslBadCase bad = badCaseMapper.selectById(badCaseId);
        if (bad == null) {
            throw new DataAgentException("Bad Case 不存在: id=" + badCaseId);
        }
        String targetIntent = (intent != null && !intent.isBlank()) ? intent : bad.getIntent();
        String dslToUse = (correctedDslJson != null && !correctedDslJson.isBlank())
                ? correctedDslJson
                : bad.getDslJson();
        String normalizedDsl = validateAndNormalizeDsl(dslToUse, targetIntent);

        String operator = (reviewer == null || reviewer.isBlank()) ? "reviewer" : reviewer.trim();
        long now = System.currentTimeMillis();

        DslGoldenCase gc = new DslGoldenCase();
        gc.setCaseCode("gc_bc_" + badCaseId + "_" + Long.toString(now, 36));
        gc.setQuestion(bad.getQuestion());
        gc.setIntent(resolveIntentName(targetIntent, normalizedDsl));
        gc.setDslJson(normalizedDsl);
        gc.setDescription(resolveDescription(description, bad.getQuestion()));
        gc.setSource("PROMOTED_BAD_CASE");
        gc.setCreator(operator);
        gc.setCreatedDt(now);
        gc.setLastEditor(operator);
        gc.setLastEditedDt(now);
        goldenCaseMapper.insertCase(gc);

        trySeedGoldenCaseEmbedding(gc);

        bad.setStatus(DslBadCase.STATUS_PROMOTED);
        bad.setCorrectedDsl(normalizedDsl);
        bad.setReviewedBy(gc.getCreator());
        badCaseMapper.updateReviewStatus(bad);

        log.info("[BadCase] Promoted badCaseId={} -> goldenCaseCode={}", badCaseId, gc.getCaseCode());
        return gc;
    }

    public void dismiss(Long badCaseId, String reviewer) {
        DslBadCase bad = badCaseMapper.selectById(badCaseId);
        if (bad == null) {
            throw new DataAgentException("Bad Case 不存在: id=" + badCaseId);
        }
        bad.setStatus(DslBadCase.STATUS_DISMISSED);
        bad.setReviewedBy(reviewer == null || reviewer.isBlank() ? "reviewer" : reviewer.trim());
        badCaseMapper.updateReviewStatus(bad);
    }

    private String validateAndNormalizeDsl(String dslJson, String intent) {
        if (dslJson == null || dslJson.isBlank()) {
            throw new DataAgentException("dslJson 不能为空");
        }
        SemanticQueryDSL parsed;
        try {
            parsed = JSON.parseObject(dslJson.trim(), SemanticQueryDSL.class);
        } catch (Exception e) {
            throw new DataAgentException("DSL JSON 解析失败: " + e.getMessage());
        }
        if (parsed == null) {
            throw new DataAgentException("DSL JSON 不能为空对象");
        }
        IntentResult.IntentType intentType = resolveIntentType(intent, parsed);
        SemanticDslValidator.ValidationResult result = validator.validate(parsed, intentType);
        if (!result.valid()) {
            throw new DataAgentException("DSL 校验未通过，禁止入库 Golden Case: " + result.errors());
        }
        return JSON.toJSONString(parsed);
    }

    private IntentResult.IntentType resolveIntentType(String intent, SemanticQueryDSL dsl) {
        if (intent != null && !intent.isBlank()) {
            return IntentResult.parseIntentType(intent);
        }
        if (dsl.resolveMetrics().isEmpty()) {
            return IntentResult.IntentType.DETAIL_QUERY;
        }
        boolean hasGrouping = (dsl.getDimensions() != null && !dsl.getDimensions().isEmpty())
                || dsl.getTimeDimension() != null;
        return hasGrouping ? IntentResult.IntentType.DIMENSION_ANALYSIS : IntentResult.IntentType.METRIC_QUERY;
    }

    private String resolveIntentName(String intent, String normalizedDslJson) {
        SemanticQueryDSL parsed = JSON.parseObject(normalizedDslJson, SemanticQueryDSL.class);
        return resolveIntentType(intent, parsed).name();
    }

    private void trySeedGoldenCaseEmbedding(DslGoldenCase gc) {
        if (gc.getId() == null || embeddingClient == null || embeddingClient.isDisabled()) {
            return;
        }
        try {
            String desc = gc.getDescription();
            boolean appendDesc = desc != null && !desc.isBlank() && !desc.equals(gc.getQuestion());
            String text = appendDesc ? (gc.getQuestion() + " " + desc) : gc.getQuestion();
            float[] vec = embeddingClient.embed(text);
            goldenCaseMapper.updateEmbedding(gc.getId(), EmbeddingClient.toVectorStr(vec));
        } catch (Exception e) {
            log.warn("[GoldenCase] Embedding skipped for caseCode={} (can reindex later): {}",
                    gc.getCaseCode(), e.getMessage());
        }
    }

    private static String resolveDescription(String description, String fallbackQuestion) {
        String raw = (description != null && !description.isBlank())
                ? description.trim()
                : (fallbackQuestion != null ? fallbackQuestion.trim() : null);
        return abbreviate(raw, 497);
    }

    private static String abbreviate(String text, int maxLen) {
        if (text == null) {
            return null;
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen) + "...";
    }
}
