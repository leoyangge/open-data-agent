package io.opendataagent.semantic.pipeline;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.BusinessDataSourceProperties;
import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.enums.SqlDialect;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
import io.opendataagent.model.entity.ReviewResult;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.semantic.clarify.QueryClarificationService;
import io.opendataagent.semantic.feedback.BadCaseService;
import io.opendataagent.semantic.metadata.DslMetaDataServiceImpl;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.tools.CandidateContextTool;
import io.opendataagent.tools.DslGenerationTool;
import io.opendataagent.tools.EnrichmentTool;
import io.opendataagent.tools.IntentTool;
import io.opendataagent.tools.RetrievalTool;
import io.opendataagent.tools.ReviewTool;
import io.opendataagent.tools.SqlExecuteTool;
import io.opendataagent.tools.TranslationTool;
import io.opendataagent.tools.ValidationTool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Deterministic server-side NL -> SemanticQueryDSL -> EnrichedQueryDSL -> SQL -> EXPLAIN -> Execute pipeline.
 * <p>
 * Establishes a hard security and accuracy boundary: the LLM only ever produces {@link SemanticQueryDSL}.
 * Validation, physical mapping, BFS JOIN resolution, RLS/SYSTEM filter injection, deterministic SQL translation,
 * JSqlParser AST safety validation, PostgreSQL EXPLAIN dry-run, and read-only execution all run strictly on
 * the server via an immutable {@link CompiledQueryPlan}.
 */
@Slf4j
@Service
public class SemanticQueryPipeline {

    private static final int DSL_CACHE_MAX_SIZE = 512;
    private static final long DSL_CACHE_TTL_MS = 10 * 60_000L;

    private final IntentTool intentTool;
    private final RetrievalTool retrievalTool;
    private final CandidateContextTool candidateContextTool;
    private final DslGenerationTool dslGenerationTool;
    private final ValidationTool validationTool;
    private final EnrichmentTool enrichmentTool;
    private final TranslationTool translationTool;
    private final SqlExecuteTool sqlExecuteTool;
    private final ReviewTool reviewTool;
    private final BadCaseService badCaseService;
    private final BusinessDataSourceRouter dataSourceRouter;
    private final BusinessDataSourceProperties businessDataSourceProperties;
    private final QueryClarificationService clarificationService;
    private final IDslMetaDataService metaDataService;

    private final Map<String, CachedDslEntry> dslCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedDslEntry> eldest) {
                    return size() > DSL_CACHE_MAX_SIZE;
                }
            });

    @Value("${dsl.pipeline.max-compile-attempts:3}")
    private int maxCompileAttempts = 3;

    @Value("${dsl.review.llm-enabled:false}")
    private boolean llmReviewEnabled = false;

    @Value("${dsl.result.llm-max-rows:30}")
    private int llmMaxRows = 30;

    @Value("${dsl.pipeline.dsl-cache-enabled:true}")
    private boolean dslCacheEnabled = true;

    public SemanticQueryPipeline(
            IntentTool intentTool,
            RetrievalTool retrievalTool,
            CandidateContextTool candidateContextTool,
            DslGenerationTool dslGenerationTool,
            ValidationTool validationTool,
            EnrichmentTool enrichmentTool,
            TranslationTool translationTool,
            SqlExecuteTool sqlExecuteTool,
            ReviewTool reviewTool,
            BadCaseService badCaseService,
            BusinessDataSourceRouter dataSourceRouter,
            BusinessDataSourceProperties businessDataSourceProperties,
            QueryClarificationService clarificationService) {
        this(intentTool, retrievalTool, candidateContextTool, dslGenerationTool,
                validationTool, enrichmentTool, translationTool, sqlExecuteTool,
                reviewTool, badCaseService, dataSourceRouter, businessDataSourceProperties,
                clarificationService, null);
    }

    @Autowired
    public SemanticQueryPipeline(
            IntentTool intentTool,
            RetrievalTool retrievalTool,
            CandidateContextTool candidateContextTool,
            DslGenerationTool dslGenerationTool,
            ValidationTool validationTool,
            EnrichmentTool enrichmentTool,
            TranslationTool translationTool,
            SqlExecuteTool sqlExecuteTool,
            @Autowired(required = false) ReviewTool reviewTool,
            @Autowired(required = false) BadCaseService badCaseService,
            @Autowired(required = false) BusinessDataSourceRouter dataSourceRouter,
            @Autowired(required = false) BusinessDataSourceProperties businessDataSourceProperties,
            @Autowired(required = false) QueryClarificationService clarificationService,
            @Autowired(required = false) IDslMetaDataService metaDataService) {
        this.intentTool = intentTool;
        this.retrievalTool = retrievalTool;
        this.candidateContextTool = candidateContextTool;
        this.dslGenerationTool = dslGenerationTool;
        this.validationTool = validationTool;
        this.enrichmentTool = enrichmentTool;
        this.translationTool = translationTool;
        this.sqlExecuteTool = sqlExecuteTool;
        this.reviewTool = reviewTool;
        this.badCaseService = badCaseService;
        this.dataSourceRouter = dataSourceRouter;
        this.businessDataSourceProperties = businessDataSourceProperties;
        this.clarificationService = clarificationService;
        this.metaDataService = metaDataService;
        if (metaDataService instanceof DslMetaDataServiceImpl impl) {
            impl.addEvictListener(this::clearDslCache);
        }
    }

    public void setMaxCompileAttempts(int maxCompileAttempts) {
        this.maxCompileAttempts = Math.max(1, maxCompileAttempts);
    }

    public void setLlmReviewEnabled(boolean llmReviewEnabled) {
        this.llmReviewEnabled = llmReviewEnabled;
    }

    public void setLlmMaxRows(int llmMaxRows) {
        this.llmMaxRows = Math.max(1, llmMaxRows);
    }

    public void setDslCacheEnabled(boolean dslCacheEnabled) {
        this.dslCacheEnabled = dslCacheEnabled;
    }

    public void clearDslCache() {
        dslCache.clear();
    }

    public int getDslCacheSize() {
        return dslCache.size();
    }

    public int getDbMaxRows() {
        return businessDataSourceProperties != null && businessDataSourceProperties.getMaxRows() > 0
                ? businessDataSourceProperties.getMaxRows()
                : 500;
    }

    public enum PrepareStatus {
        READY,
        NON_BUSINESS,
        NEEDS_CLARIFICATION
    }

    public record PrepareOutcome(
            PrepareStatus status,
            IntentResult intentResult,
            DslCandidate candidate,
            String candidateContext,
            QueryClarificationService.ClarificationResult clarification) {

        public String formatClarificationMessage() {
            if (clarification == null || !clarification.needsClarification()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("为了确保查询口径准确，").append(clarification.reason())
                    .append("。请确认您想查询以下哪一项：\n");
            List<String> opts = clarification.suggestedQuestions();
            for (int i = 0; i < opts.size(); i++) {
                sb.append(i + 1).append(". ").append(opts.get(i)).append("\n");
            }
            return sb.toString().trim();
        }
    }

    public record CompileOutcome(
            boolean success,
            CompiledQueryPlan plan,
            String failureStage,
            String failureReason,
            List<DslGenerationTool.AttemptFeedback> attempts) {

        public static CompileOutcome ok(CompiledQueryPlan plan, List<DslGenerationTool.AttemptFeedback> attempts) {
            return new CompileOutcome(true, plan, null, null, List.copyOf(attempts));
        }

        public static CompileOutcome fail(
                String stage, String reason, List<DslGenerationTool.AttemptFeedback> attempts) {
            return new CompileOutcome(false, null, stage, reason, List.copyOf(attempts));
        }
    }

    public record ExecutionOutcome(
            boolean success,
            List<Map<String, Object>> rows,
            String llmSummaryText,
            String error) {
    }

    /**
     * Stage 1: Deterministic intent classification, semantic metadata retrieval, and ambiguity check.
     */
    public PrepareOutcome prepare(String question, String domainCode, AgentSessionContext session) {
        if (session != null && (session.getQuestion() == null || session.getQuestion().isBlank())) {
            session.setQuestion(question);
        }

        IntentResult intentResult = intentTool.classify(question);
        if (session != null && intentResult != null) {
            session.setIntentResult(intentResult);
            session.setIntent(intentResult.getIntent());
        }

        IntentResult.IntentType intentType = intentResult != null
                ? IntentResult.parseIntentType(intentResult.getIntent())
                : IntentResult.IntentType.METRIC_QUERY;
        if (intentType == IntentResult.IntentType.NON_BUSINESS) {
            return new PrepareOutcome(PrepareStatus.NON_BUSINESS, intentResult, null, null, null);
        }

        DslCandidate candidate = retrievalTool.retrieve(question, domainCode);
        String candidateContext = candidateContextTool.buildCandidateContext(candidate);
        if (session != null) {
            session.setCandidate(candidate);
            session.setCandidateContext(candidateContext);
        }

        if (clarificationService != null) {
            QueryClarificationService.ClarificationResult clarify =
                    clarificationService.analyze(question, candidate);
            if (clarify != null && clarify.needsClarification()) {
                return new PrepareOutcome(
                        PrepareStatus.NEEDS_CLARIFICATION, intentResult, candidate, candidateContext, clarify);
            }
        }

        return new PrepareOutcome(PrepareStatus.READY, intentResult, candidate, candidateContext, null);
    }

    /**
     * Stage 2: Generate SemanticQueryDSL and run deterministic server-side compilation
     * (validate -> enrich -> translate -> AST safety -> PG EXPLAIN -> optional LLM review)
     * with closed-loop error feedback retry.
     */
    public CompileOutcome compileWithRetry(
            String question,
            IntentResult.IntentType intentType,
            DslCandidate candidate,
            String candidateContext,
            AgentSessionContext session) {
        // 0. Zero-LLM fast-path: exact Golden Case match or warm compiled DSL cache
        //    (ALWAYS re-runs full live validate -> enrich(live date & RLS) -> translate -> AST -> EXPLAIN)
        String dslCacheKey = buildDslCacheKey(question, intentType, session);
        SemanticQueryDSL fastDsl = findCachedOrGoldenDsl(question, candidate, dslCacheKey);
        if (fastDsl != null) {
            SingleCompileResult fastResult = compileCandidateDsl(
                    question, intentType, fastDsl, candidate, session, 0);
            if (fastResult.plan() != null) {
                if (dslCacheEnabled && dslCacheKey != null) {
                    dslCache.put(dslCacheKey, new CachedDslEntry(fastResult.dslJson(),
                            System.currentTimeMillis() + DSL_CACHE_TTL_MS));
                }
                log.info("[Pipeline] 0-LLM 命中缓存/GoldenCase planId={}, datasource={}, cost={}, rows={}",
                        fastResult.plan().getPlanId(), fastResult.plan().getDatasourceCode(),
                        fastResult.plan().getExplainTotalCost(), fastResult.plan().getExplainPlanRows());
                return CompileOutcome.ok(fastResult.plan(), List.of());
            }
            if (dslCacheKey != null) {
                dslCache.remove(dslCacheKey);
            }
            if (fastResult.nonRetryable()) {
                return CompileOutcome.fail(fastResult.failureStage(), fastResult.failureReason(), List.of());
            }
            log.info("[Pipeline] 缓存/GoldenCase DSL 预编译未通过({}: {})，回退 LLM 生成",
                    fastResult.failureStage(), fastResult.failureReason());
        }

        int maxAttempts = Math.max(1, maxCompileAttempts);
        List<DslGenerationTool.AttemptFeedback> feedbacks = new ArrayList<>();
        String lastStage = "UNKNOWN";
        String lastReason = "未能编译生成合法 SQL";

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            SemanticQueryDSL dsl;
            try {
                dsl = dslGenerationTool.generateWithFeedback(question, intentType, candidateContext, feedbacks);
            } catch (Exception e) {
                lastStage = "GENERATE_DSL_FAILED";
                lastReason = safeMsg(e);
                log.warn("[Pipeline] attempt {}/{} DSL生成失败: {}", attempt, maxAttempts, lastReason);
                recordBadCase(session, intentType.name(), null, null, lastStage, lastReason);
                feedbacks.add(new DslGenerationTool.AttemptFeedback(null, lastStage, lastReason));
                continue;
            }

            SingleCompileResult res = compileCandidateDsl(
                    question, intentType, dsl, candidate, session, attempt);
            if (res.plan() != null) {
                if (dslCacheEnabled && dslCacheKey != null && res.dslJson() != null) {
                    dslCache.put(dslCacheKey, new CachedDslEntry(res.dslJson(),
                            System.currentTimeMillis() + DSL_CACHE_TTL_MS));
                }
                log.info("[Pipeline] 编译成功 planId={}, attempts={}, datasource={}, explainCost={}, explainRows={}",
                        res.plan().getPlanId(), attempt, res.plan().getDatasourceCode(),
                        res.plan().getExplainTotalCost(), res.plan().getExplainPlanRows());
                return CompileOutcome.ok(res.plan(), feedbacks);
            }

            lastStage = res.failureStage();
            lastReason = res.failureReason();
            log.warn("[Pipeline] attempt {}/{} 编译失败[{}]: {}", attempt, maxAttempts, lastStage, lastReason);
            if (res.recordBadCase()) {
                recordBadCase(session, intentType.name(), res.dslJson(), res.sql(), lastStage, lastReason);
            }
            feedbacks.add(new DslGenerationTool.AttemptFeedback(res.dslJson(), lastStage, lastReason));
            if (res.nonRetryable()) {
                break;
            }
        }

        return CompileOutcome.fail(lastStage, lastReason, feedbacks);
    }

    private record SingleCompileResult(
            CompiledQueryPlan plan,
            String dslJson,
            String sql,
            String failureStage,
            String failureReason,
            boolean recordBadCase,
            boolean nonRetryable) {
    }

    private record CachedDslEntry(String dslJson, long expireAtMs) {
    }

    private SingleCompileResult compileCandidateDsl(
            String question,
            IntentResult.IntentType intentType,
            SemanticQueryDSL dsl,
            DslCandidate candidate,
            AgentSessionContext session,
            int attempt) {
        String dslJson = JSON.toJSONString(dsl);
        if (session != null) {
            session.setDsl(dsl);
            session.setDslJson(dslJson);
        }

        // 1. Deterministic semantic validation
        var validation = validationTool.validate(dsl, intentType);
        if (!validation.valid()) {
            return new SingleCompileResult(null, dslJson, null,
                    "VALIDATE_DSL_FAILED", String.valueOf(validation.errors()), true, false);
        }

        // 2. Deterministic enrichment (physical mapping, BFS JOINs, fan-out protection, SYSTEM & RLS filters)
        EnrichedQueryDSL enriched;
        try {
            Map<String, String> userCtx = session != null && session.getUserContext() != null
                    ? session.getUserContext()
                    : Map.of();
            enriched = enrichmentTool.enrich(dsl, candidate, userCtx);
            if (session != null) {
                session.setDatasourceCode(enriched.getDatasourceCode());
                session.setEnrichedDsl(enriched);
            }
        } catch (Exception e) {
            String reason = safeMsg(e);
            return new SingleCompileResult(null, dslJson, null,
                    "ENRICH_DSL_FAILED", reason, true, isNonRetryableContextError(reason));
        }

        // 3. Deterministic SQL translation
        String sql;
        List<Object> params;
        try {
            var translated = translationTool.translate(enriched);
            sql = translated.sql();
            params = translated.parameters();
            if (session != null) {
                session.setSql(sql);
                session.setParams(params);
            }
        } catch (Exception e) {
            return new SingleCompileResult(null, dslJson, null,
                    "TRANSLATE_SQL_FAILED", safeMsg(e), true, false);
        }

        // 4. AST read-only & table whitelist check + PostgreSQL EXPLAIN dry-run
        String datasourceCode = enriched.getDatasourceCode();
        SqlExecuteTool.ExplainResult explain = sqlExecuteTool.explainSql(datasourceCode, sql, params, enriched);
        if (!explain.passed()) {
            return new SingleCompileResult(null, dslJson, sql,
                    "EXPLAIN_FAILED", explain.detail(), true, false);
        }
        if (session != null) {
            session.setExplainTotalCost(explain.totalCost());
            session.setExplainPlanRows(explain.planRows());
        }

        // 5. Optional LLM semantic review (off by default)
        if (llmReviewEnabled && reviewTool != null) {
            try {
                String schema = translationTool.buildReviewSchema(enriched);
                SqlDialect dialect = dataSourceRouter != null
                        ? dataSourceRouter.resolveDialect(datasourceCode)
                        : SqlDialect.POSTGRESQL;
                ReviewResult review = reviewTool.reviewSql(sql, schema, dialect);
                if (!Boolean.TRUE.equals(review.getResult())) {
                    String reason = review.getReason() != null ? review.getReason() : "SQL语义审查未通过";
                    return new SingleCompileResult(null, dslJson, sql,
                            "REVIEW_FAILED", reason, true, false);
                }
            } catch (Exception e) {
                return new SingleCompileResult(null, dslJson, sql,
                        "REVIEW_FAILED", safeMsg(e), false, false);
            }
        }

        CompiledQueryPlan plan = new CompiledQueryPlan(
                session != null ? session.getSessionId() : null,
                question,
                intentType,
                dsl,
                dslJson,
                enriched,
                datasourceCode,
                sql,
                params,
                explain.totalCost(),
                explain.planRows(),
                attempt);
        return new SingleCompileResult(plan, dslJson, sql, null, null, false, false);
    }

    private String buildDslCacheKey(String question, IntentResult.IntentType intentType, AgentSessionContext session) {
        String normQ = normalizeQuestionKey(question);
        if (normQ.isEmpty()) {
            return null;
        }
        String domain = (session != null && session.getDomainCode() != null && !session.getDomainCode().isBlank())
                ? session.getDomainCode().trim().toLowerCase(Locale.ROOT)
                : "default";
        long metaVersion = metaDataService != null ? metaDataService.getCacheVersion() : 0L;
        return LocalDate.now(SemanticTimeRange.getDefaultZoneId()) + "|" + domain + "|" + intentType.name() + "|" + metaVersion + "|" + normQ;
    }

    private SemanticQueryDSL findCachedOrGoldenDsl(String question, DslCandidate candidate, String cacheKey) {
        if (dslCacheEnabled && cacheKey != null) {
            CachedDslEntry entry = dslCache.get(cacheKey);
            if (entry != null && entry.expireAtMs() > System.currentTimeMillis()) {
                try {
                    SemanticQueryDSL parsed = JSON.parseObject(entry.dslJson(), SemanticQueryDSL.class);
                    if (parsed != null) {
                        return parsed;
                    }
                } catch (Exception ignored) {
                    dslCache.remove(cacheKey);
                }
            }
        }
        if (candidate != null && candidate.getGoldenCases() != null && !candidate.getGoldenCases().isEmpty()) {
            String normQ = normalizeQuestionKey(question);
            for (DslGoldenCase gc : candidate.getGoldenCases()) {
                if (gc == null || gc.getQuestion() == null || gc.getDslJson() == null) {
                    continue;
                }
                if (normQ.equals(normalizeQuestionKey(gc.getQuestion()))) {
                    try {
                        SemanticQueryDSL parsed = JSON.parseObject(gc.getDslJson(), SemanticQueryDSL.class);
                        if (parsed != null) {
                            return parsed;
                        }
                    } catch (Exception ignored) {
                        // Fall through to LLM generation on malformed golden case JSON
                    }
                }
            }
        }
        return null;
    }

    static String normalizeQuestionKey(String question) {
        if (question == null) {
            return "";
        }
        String s = question.trim().replaceAll("\\s+", " ");
        int end = s.length();
        while (end > 0) {
            char c = s.charAt(end - 1);
            if (c == '?' || c == '？' || c == '。' || c == '！' || c == '!' || c == ' ') {
                end--;
            } else {
                break;
            }
        }
        return s.substring(0, end).toLowerCase(Locale.ROOT);
    }

    /**
     * Stage 3: Execute an immutable, single-use {@link CompiledQueryPlan} on the isolated read-only pool.
     */
    public ExecutionOutcome executePlan(CompiledQueryPlan plan, AgentSessionContext session) {
        if (plan == null) {
            return new ExecutionOutcome(false, List.of(), null, "执行计划为空");
        }
        if (!plan.tryConsume()) {
            return new ExecutionOutcome(false, List.of(), null,
                    "执行计划已被消费或重复提交: planId=" + plan.getPlanId());
        }
        try {
            List<Map<String, Object>> rows = sqlExecuteTool.executeSql(
                    plan.getDatasourceCode(),
                    plan.getSql(),
                    plan.getParams(),
                    plan.getEnrichedDsl());
            if (session != null) {
                session.setQueryResult(rows);
            }
            String formatted = formatToolResultForLlm(rows, llmMaxRows, getDbMaxRows());
            return new ExecutionOutcome(true, rows, formatted, null);
        } catch (Exception e) {
            String err = safeMsg(e);
            recordBadCase(session, plan.getIntent().name(), plan.getDslJson(), plan.getSql(), "SQL_EXEC_FAILED", err);
            return new ExecutionOutcome(false, List.of(), null, "SQL执行失败: " + err);
        }
    }

    /**
     * Non-interactive entry point (no SSE HITL channel):
     * runs prepare -> compile -> smart risk check (denies high-risk queries when HITL is required) -> execute.
     */
    public String runNonInteractive(
            String question,
            AgentSessionContext session,
            DataAgentConfirmProperties confirmProperties) {
        AgentSessionContext activeSession = session != null ? session : new AgentSessionContext();
        activeSession.setQuestion(question);

        PrepareOutcome prepared = prepare(question, activeSession.getDomainCode(), activeSession);
        if (prepared.status() == PrepareStatus.NON_BUSINESS) {
            return "该问题属于非业务数据查询，无需查库，请直接用自然语言回复用户。";
        }
        if (prepared.status() == PrepareStatus.NEEDS_CLARIFICATION) {
            return prepared.formatClarificationMessage();
        }

        IntentResult.IntentType intentType = prepared.intentResult() != null
                ? IntentResult.parseIntentType(prepared.intentResult().getIntent())
                : IntentResult.IntentType.METRIC_QUERY;
        CompileOutcome compiled = compileWithRetry(
                question, intentType, prepared.candidate(), prepared.candidateContext(), activeSession);
        if (!compiled.success()) {
            return "查询编译失败（" + compiled.failureStage() + "）: " + compiled.failureReason();
        }

        CompiledQueryPlan plan = compiled.plan();
        if (confirmProperties != null && confirmProperties.isEnabled()) {
            var decision = confirmProperties.evaluate(
                    plan.getEnrichedDsl(), plan.getExplainTotalCost(), plan.getExplainPlanRows());
            if (decision.requireConfirm()) {
                return "该查询需要人工确认后方可执行（" + decision.reason()
                        + "），当前非交互调用模式已拦截。请通过交互式 /api/v1/chat 通道发起查询。";
            }
        }

        ExecutionOutcome exec = executePlan(plan, activeSession);
        return exec.success() ? exec.llmSummaryText() : exec.error();
    }

    /**
     * Bounds the rows serialized back to the LLM to prevent wide-table token explosion
     * while surfacing an explicit truncation warning when hitting the safety row cap.
     */
    public static String formatToolResultForLlm(
            List<Map<String, Object>> result, int llmMaxRows, int dbMaxRows) {
        if (result == null || result.isEmpty()) {
            return "SQL执行完成，返回 0 行数据。\n查询结果: []";
        }
        int safeLlmLimit = llmMaxRows > 0 ? llmMaxRows : 30;
        int safeDbLimit = dbMaxRows > 0 ? dbMaxRows : 500;
        boolean sampleTruncated = result.size() > safeLlmLimit;
        boolean hitSafetyCap = result.size() >= safeDbLimit;

        List<Map<String, Object>> sample = sampleTruncated
                ? result.subList(0, safeLlmLimit)
                : result;

        StringBuilder sb = new StringBuilder();
        sb.append("SQL执行完成，返回 ").append(result.size()).append(" 行数据。");
        if (hitSafetyCap) {
            sb.append("\n【注意】本次查询已触达安全返回行数上限（").append(safeDbLimit)
                    .append(" 行），实际满足条件的数据可能更多。请在回答中明确告知用户结果已截断，并建议缩小时间范围、补充筛选条件或改用聚合统计。");
        }
        if (sampleTruncated) {
            sb.append("\n（为控制上下文开销，仅向模型展示前 ").append(safeLlmLimit)
                    .append(" 行样本；前端已直出完整结果表格并支持一键导出 CSV）");
        }
        sb.append("\n查询结果: ").append(JSON.toJSONString(sample));
        return sb.toString();
    }

    private void recordBadCase(AgentSessionContext session,
                               String intent,
                               String dslJson,
                               String sql,
                               String stage,
                               String reason) {
        if (badCaseService == null || session == null) {
            return;
        }
        badCaseService.recordAsync(
                session.getSessionId(),
                session.getQuestion(),
                intent != null ? intent : session.getIntent(),
                dslJson != null ? dslJson : session.getDslJson(),
                sql != null ? sql : session.getSql(),
                stage,
                reason);
    }

    private static boolean isNonRetryableContextError(String reason) {
        return reason != null && reason.contains("缺少行级权限上下文参数");
    }

    private static String safeMsg(Throwable e) {
        return (e != null && e.getMessage() != null && !e.getMessage().isBlank())
                ? e.getMessage()
                : (e != null ? e.getClass().getSimpleName() : "unknown error");
    }
}
