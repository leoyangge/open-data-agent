package io.opendataagent.semantic.pipeline;

import com.alibaba.fastjson2.JSON;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.BusinessDataSourceProperties;
import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.enums.SqlDialect;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.dto.dsl.DslCandidate;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.QueryResultPayload;
import io.opendataagent.model.dto.dsl.SemanticComparison;
import io.opendataagent.model.dto.dsl.SemanticFilter;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
import io.opendataagent.model.dto.dsl.SemanticWindowRank;
import io.opendataagent.model.entity.ReviewResult;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslRelation;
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

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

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

    private final Cache<String, String> dslCache = Caffeine.newBuilder()
            .maximumSize(DSL_CACHE_MAX_SIZE)
            .expireAfterWrite(Duration.ofMillis(DSL_CACHE_TTL_MS))
            .recordStats()
            .build();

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
        dslCache.invalidateAll();
    }

    public int getDslCacheSize() {
        dslCache.cleanUp();
        return (int) dslCache.estimatedSize();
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
     * Structured evidence-chain report returned by detailed pipeline entry points
     * (used by MCP dual-mode tools and programmatic callers).
     * {@code status}: {@code OK} | {@code DRY_RUN_OK} | {@code NEEDS_CLARIFICATION} |
     * {@code NON_BUSINESS} | {@code BLOCKED} | {@code ERROR}.
     */
    public record PipelineExecutionReport(
            String status,
            String message,
            String intent,
            SemanticQueryDSL dsl,
            String dslJson,
            String compiledSql,
            Double explainCost,
            Long explainPlanRows,
            String datasourceCode,
            List<Map<String, Object>> rows,
            int rowCount,
            boolean truncated,
            List<QueryResultPayload.MetricFormulaCard> metricDefinitions,
            List<String> clarificationQuestions,
            String failureStage,
            String failureReason) {
    }

    /**
     * Structured semantic metadata context returned by 0-LLM hybrid retrieval
     * for external LLM hosts constructing {@link SemanticQueryDSL}.
     */
    public record SemanticContextReport(
            String domain,
            String formattedContext,
            List<Map<String, Object>> metrics,
            List<Map<String, Object>> dimensions,
            List<Map<String, Object>> entities,
            List<Map<String, Object>> namedFilters,
            List<Map<String, Object>> goldenCases,
            Map<String, Object> dslSchemaHint) {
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
                if (dslCacheEnabled && dslCacheKey != null && fastResult.dslJson() != null) {
                    dslCache.put(dslCacheKey, fastResult.dslJson());
                }
                log.info("[Pipeline] 0-LLM 命中缓存/GoldenCase planId={}, datasource={}, cost={}, rows={}",
                        fastResult.plan().getPlanId(), fastResult.plan().getDatasourceCode(),
                        fastResult.plan().getExplainTotalCost(), fastResult.plan().getExplainPlanRows());
                return CompileOutcome.ok(fastResult.plan(), List.of());
            }
            if (dslCacheKey != null) {
                dslCache.invalidate(dslCacheKey);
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
                if (isNonRetryableLlmUnavailable(lastReason)) {
                    break;
                }
                continue;
            }

            SingleCompileResult res = compileCandidateDsl(
                    question, intentType, dsl, candidate, session, attempt);
            if (res.plan() != null) {
                if (dslCacheEnabled && dslCacheKey != null && res.dslJson() != null) {
                    dslCache.put(dslCacheKey, res.dslJson());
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
            String cachedJson = dslCache.getIfPresent(cacheKey);
            if (cachedJson != null) {
                try {
                    SemanticQueryDSL parsed = JSON.parseObject(cachedJson, SemanticQueryDSL.class);
                    if (parsed != null) {
                        return parsed;
                    }
                } catch (Exception ignored) {
                    dslCache.invalidate(cacheKey);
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
     * 0-LLM semantic metadata recall for external LLM hosts (MCP semantic mode).
     * Combines pgvector HNSW (when enabled) and lexical/synonym/enum retrieval via {@link RetrievalTool}.
     */
    public SemanticContextReport searchSemanticContext(String question, String domainCode) {
        String normalizedDomain = (domainCode == null || domainCode.isBlank()) ? null : domainCode.trim();
        DslCandidate candidate = retrievalTool.retrieve(question, normalizedDomain);
        if (candidate == null) {
            candidate = new DslCandidate();
        }
        String formatted = candidateContextTool.buildCandidateContext(candidate);

        Map<String, List<Map<String, Object>>> enumByDim = new LinkedHashMap<>();
        if (candidate.getDimensionValues() != null) {
            for (DslDimensionValue dv : candidate.getDimensionValues()) {
                if (dv == null || dv.getDimensionCode() == null) {
                    continue;
                }
                Map<String, Object> vMap = new LinkedHashMap<>();
                vMap.put("valueCode", dv.getValueCode());
                vMap.put("valueName", dv.getValueName());
                vMap.put("physicalValue", dv.getPhysicalValue());
                enumByDim.computeIfAbsent(dv.getDimensionCode(), k -> new ArrayList<>()).add(vMap);
            }
        }

        Map<String, List<Map<String, Object>>> attrsByEntity = new LinkedHashMap<>();
        if (candidate.getAttributes() != null) {
            for (DslAttribute a : candidate.getAttributes()) {
                if (a == null || a.getEntityCode() == null || Boolean.FALSE.equals(a.getIsQueryable())) {
                    continue;
                }
                Map<String, Object> aMap = new LinkedHashMap<>();
                aMap.put("attributeCode", a.getAttributeCode());
                aMap.put("attributeName", a.getAttributeName());
                aMap.put("dataType", a.getDataType());
                attrsByEntity.computeIfAbsent(a.getEntityCode(), k -> new ArrayList<>()).add(aMap);
            }
        }

        List<Map<String, Object>> metricViews = new ArrayList<>();
        if (candidate.getMetrics() != null) {
            for (DslMetric m : candidate.getMetrics()) {
                if (m == null) {
                    continue;
                }
                Map<String, Object> mv = new LinkedHashMap<>();
                mv.put("metricCode", m.getMetricCode());
                mv.put("metricName", m.getMetricName());
                mv.put("entityCode", m.getEntityCode());
                mv.put("metricType", m.getMetricType());
                mv.put("unit", m.getUnit());
                mv.put("polarity", m.resolvedPolarity());
                mv.put("description", m.getDescription());
                metricViews.add(mv);
            }
        }

        List<Map<String, Object>> dimViews = new ArrayList<>();
        if (candidate.getDimensions() != null) {
            for (DslDimension d : candidate.getDimensions()) {
                if (d == null) {
                    continue;
                }
                Map<String, Object> dv = new LinkedHashMap<>();
                dv.put("dimensionCode", d.getDimensionCode());
                dv.put("dimensionName", d.getDimensionName());
                dv.put("entityCode", d.getEntityCode());
                dv.put("dimensionType", d.getDimensionType());
                dv.put("description", d.getDescription());
                dv.put("enumValues", enumByDim.getOrDefault(d.getDimensionCode(), List.of()));
                dimViews.add(dv);
            }
        }

        List<Map<String, Object>> entityViews = new ArrayList<>();
        if (candidate.getEntities() != null) {
            for (DslEntity e : candidate.getEntities()) {
                if (e == null) {
                    continue;
                }
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("entityCode", e.getEntityCode());
                ev.put("entityName", e.getEntityName());
                ev.put("domainCode", e.resolvedDomainCode());
                ev.put("datasourceCode", e.resolvedDatasourceCode());
                ev.put("defaultTimeColumn", e.getDefaultTimeColumn());
                ev.put("description", e.getDescription());
                ev.put("attributes", attrsByEntity.getOrDefault(e.getEntityCode(), List.of()));
                entityViews.add(ev);
            }
        }

        List<Map<String, Object>> namedFilterViews = new ArrayList<>();
        if (candidate.getNamedFilters() != null) {
            for (DslFilter f : candidate.getNamedFilters()) {
                if (f == null) {
                    continue;
                }
                Map<String, Object> fv = new LinkedHashMap<>();
                fv.put("filterCode", f.getFilterCode());
                fv.put("filterName", f.getFilterName());
                fv.put("entityCode", f.getEntityCode());
                fv.put("description", f.getDescription());
                namedFilterViews.add(fv);
            }
        }

        List<Map<String, Object>> goldenViews = new ArrayList<>();
        if (candidate.getGoldenCases() != null) {
            for (DslGoldenCase gc : candidate.getGoldenCases()) {
                if (gc == null) {
                    continue;
                }
                Map<String, Object> gv = new LinkedHashMap<>();
                gv.put("question", gc.getQuestion());
                gv.put("intent", gc.getIntent());
                gv.put("dslJson", gc.getDslJson());
                goldenViews.add(gv);
            }
        }

        return new SemanticContextReport(
                normalizedDomain,
                formatted,
                metricViews,
                dimViews,
                entityViews,
                namedFilterViews,
                goldenViews,
                buildDslSchemaHint());
    }

    /**
     * Full natural-language execution returning a structured evidence chain, with optional
     * {@code dryRun} (compile + EXPLAIN only) and cost/rows guardrails.
     */
    public PipelineExecutionReport runNaturalLanguageDetailed(
            String question,
            AgentSessionContext session,
            boolean dryRun,
            Integer maxRows,
            double maxAutoCost,
            long maxAutoPlanRows) {
        AgentSessionContext activeSession = session != null ? session : new AgentSessionContext();
        activeSession.setQuestion(question);

        PrepareOutcome prepared;
        try {
            prepared = prepare(question, activeSession.getDomainCode(), activeSession);
        } catch (Exception e) {
            String reason = safeMsg(e);
            return new PipelineExecutionReport(
                    "ERROR",
                    "查询准备失败: " + reason,
                    activeSession.getIntent(),
                    null, null, null, null, null, null,
                    List.of(), 0, false, List.of(), List.of(),
                    "PREPARE_FAILED", reason);
        }

        if (prepared.status() == PrepareStatus.NON_BUSINESS) {
            return new PipelineExecutionReport(
                    "NON_BUSINESS",
                    "该问题属于非业务数据查询，无需查库，请直接用自然语言回复用户。",
                    IntentResult.IntentType.NON_BUSINESS.name(),
                    null, null, null, null, null, null,
                    List.of(), 0, false, List.of(), List.of(),
                    null, null);
        }
        if (prepared.status() == PrepareStatus.NEEDS_CLARIFICATION) {
            String intentName = prepared.intentResult() != null ? prepared.intentResult().getIntent() : null;
            List<String> questions = (prepared.clarification() != null
                    && prepared.clarification().suggestedQuestions() != null)
                    ? List.copyOf(prepared.clarification().suggestedQuestions())
                    : List.of();
            return new PipelineExecutionReport(
                    "NEEDS_CLARIFICATION",
                    prepared.formatClarificationMessage(),
                    intentName,
                    null, null, null, null, null, null,
                    List.of(), 0, false, List.of(), questions,
                    null, null);
        }

        IntentResult.IntentType intentType = prepared.intentResult() != null
                ? IntentResult.parseIntentType(prepared.intentResult().getIntent())
                : IntentResult.IntentType.METRIC_QUERY;
        CompileOutcome compiled = compileWithRetry(
                question, intentType, prepared.candidate(), prepared.candidateContext(), activeSession);
        if (!compiled.success()) {
            return new PipelineExecutionReport(
                    "ERROR",
                    "查询编译失败（" + compiled.failureStage() + "）: " + compiled.failureReason(),
                    intentType.name(),
                    activeSession.getDsl(),
                    activeSession.getDslJson(),
                    activeSession.getSql(),
                    null,
                    null,
                    activeSession.getDatasourceCode(),
                    List.of(),
                    0,
                    false,
                    buildMetricCards(activeSession.getDsl(), prepared.candidate()),
                    List.of(),
                    compiled.failureStage(),
                    compiled.failureReason());
        }

        return finalizeCompiledPlan(
                compiled.plan(), activeSession, prepared.candidate(),
                dryRun, maxRows, maxAutoCost, maxAutoPlanRows);
    }

    /**
     * 0-LLM deterministic compilation and execution for a caller-supplied {@link SemanticQueryDSL}.
     * Runs the exact same server-side boundary:
     * {@code domain check -> validate -> enrich (BFS JOIN + fan-out + SYSTEM & fail-closed RLS) -> translate -> AST safety -> PG EXPLAIN -> read-only execute}.
     */
    public PipelineExecutionReport runSemanticDslDetailed(
            SemanticQueryDSL dsl,
            AgentSessionContext session,
            boolean dryRun,
            Integer maxRows,
            double maxAutoCost,
            long maxAutoPlanRows) {
        if (dsl == null) {
            return new PipelineExecutionReport(
                    "ERROR",
                    "DSL 不能为空",
                    null,
                    null, null, null, null, null, null,
                    List.of(), 0, false, List.of(), List.of(),
                    "VALIDATE_DSL_FAILED", "DSL为空");
        }

        AgentSessionContext activeSession = session != null ? session : new AgentSessionContext();
        List<String> metricCodes = dsl.resolveMetrics();
        IntentResult.IntentType intentType = inferIntentFromDsl(dsl, metricCodes);
        activeSession.setIntent(intentType.name());
        String questionLabel = (activeSession.getQuestion() != null && !activeSession.getQuestion().isBlank())
                ? activeSession.getQuestion()
                : ("semantic-dsl:" + intentType.name());
        activeSession.setQuestion(questionLabel);

        String domainCode = (activeSession.getDomainCode() != null && !activeSession.getDomainCode().isBlank())
                ? activeSession.getDomainCode().trim()
                : null;

        DslCandidate candidate;
        if (metaDataService != null) {
            if (domainCode != null) {
                String domainViolation = validateDomainScope(dsl, metricCodes, domainCode);
                if (domainViolation != null) {
                    return new PipelineExecutionReport(
                            "BLOCKED",
                            domainViolation,
                            intentType.name(),
                            dsl,
                            JSON.toJSONString(dsl),
                            null,
                            null,
                            null,
                            null,
                            List.of(),
                            0,
                            false,
                            List.of(),
                            List.of(),
                            "DOMAIN_ACCESS_DENIED",
                            domainViolation);
                }
            }
            candidate = buildDomainScopedCandidate(domainCode);
        } else {
            candidate = activeSession.getCandidate() != null ? activeSession.getCandidate() : new DslCandidate();
        }
        activeSession.setCandidate(candidate);

        SingleCompileResult compiled = compileCandidateDsl(
                questionLabel, intentType, dsl, candidate, activeSession, 0);
        if (compiled.plan() == null) {
            if (compiled.recordBadCase()) {
                recordBadCase(activeSession, intentType.name(), compiled.dslJson(), compiled.sql(),
                        compiled.failureStage(), compiled.failureReason());
            }
            return new PipelineExecutionReport(
                    "ERROR",
                    "DSL编译失败（" + compiled.failureStage() + "）: " + compiled.failureReason(),
                    intentType.name(),
                    dsl,
                    compiled.dslJson(),
                    compiled.sql(),
                    null,
                    null,
                    activeSession.getDatasourceCode(),
                    List.of(),
                    0,
                    false,
                    buildMetricCards(dsl, candidate),
                    List.of(),
                    compiled.failureStage(),
                    compiled.failureReason());
        }

        return finalizeCompiledPlan(
                compiled.plan(), activeSession, candidate,
                dryRun, maxRows, maxAutoCost, maxAutoPlanRows);
    }

    /**
     * Concise machine-readable schema reference for {@link SemanticQueryDSL},
     * shared by {@code search_semantic_context} and MCP resource {@code oda://dsl-schema}.
     */
    public static Map<String, Object> buildDslSchemaHint() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("metric", "Single metric_code (string); mutually optional with metrics[]");
        fields.put("metrics", "Array of metric_code strings (supports multi-metric & cross-fact drill-across when sharing dimensions or timeDimension)");
        fields.put("entity", "Primary entity_code (required for detail queries; inferred from metric if omitted)");
        fields.put("dimensions", "Array of dimension_code strings for GROUP BY / display");
        fields.put("timeDimension", "{ field (optional, falls back to entity defaultTimeColumn), granularity, alias (default time_bucket) }");
        fields.put("timeRange", "{ field (optional), preset, startDate (YYYY-MM-DD for CUSTOM), endDate (YYYY-MM-DD for CUSTOM) }");
        fields.put("comparison", "{ type: MOM|YOY|SHARE, targetMetric (optional) }");
        fields.put("attributes", "Array of attribute_code (or entity.attribute_code) for detail queries");
        fields.put("filters", "Array of { dimension|attribute, operator, value|values } or composite { logic: AND|OR, children: [...] }");
        fields.put("presetFilters", "Array of NAMED filter_code from dsl_filter (ROW_PERMISSION/SYSTEM filters are auto-injected by server)");
        fields.put("having", "Array of { metric, operator: EQ|NE|GT|GTE|LT|LTE, value }");
        fields.put("orderBy", "Array of { field, direction: ASC|DESC }");
        fields.put("windowRank", "{ partitionBy: [...], orderBy: [...], topN, rankFunction, rankAlias }");
        fields.put("fillMissingBuckets", "Boolean; fills missing timeDimension buckets with 0 via PostgreSQL GENERATE_SERIES");
        fields.put("limit", "Integer row limit (capped by server safety maxRows)");
        fields.put("offset", "Integer pagination offset");

        Map<String, Object> hint = new LinkedHashMap<>();
        hint.put("fields", fields);
        hint.put("timeRangePresets", SemanticTimeRange.SUPPORTED_PRESETS.stream().sorted().toList());
        hint.put("timeGranularities", List.of("HOUR", "DAY", "WEEK", "MONTH", "QUARTER", "YEAR"));
        hint.put("comparisonTypes", SemanticComparison.SUPPORTED_TYPES.stream().sorted().toList());
        hint.put("filterOperators", SemanticFilter.VALID_OPERATORS.stream().sorted().toList());
        hint.put("filterLogics", List.of("AND", "OR"));
        hint.put("havingOperators", List.of("EQ", "NE", "GT", "GTE", "LT", "LTE"));
        hint.put("rankFunctions", SemanticWindowRank.SUPPORTED_RANK_FUNCTIONS.stream().sorted().toList());

        Map<String, Object> examples = new LinkedHashMap<>();
        examples.put("metricByDimension", Map.of(
                "metric", "<metric_code>",
                "entity", "<entity_code>",
                "dimensions", List.of("<dimension_code>"),
                "timeRange", Map.of("preset", "LAST_7_DAYS"),
                "orderBy", List.of(Map.of("field", "<metric_code>", "direction", "DESC")),
                "limit", 10));
        examples.put("trendWithComparison", Map.of(
                "metric", "<metric_code>",
                "timeDimension", Map.of("granularity", "DAY"),
                "timeRange", Map.of("preset", "LAST_30_DAYS"),
                "comparison", Map.of("type", "MOM"),
                "fillMissingBuckets", true));
        examples.put("detailQuery", Map.of(
                "entity", "<entity_code>",
                "attributes", List.of("<attr1>", "<attr2>"),
                "filters", List.of(Map.of("dimension", "<dimension_code>", "operator", "EQ", "value", "<value_code>")),
                "limit", 50));
        hint.put("examples", examples);
        return hint;
    }

    private PipelineExecutionReport finalizeCompiledPlan(
            CompiledQueryPlan plan,
            AgentSessionContext activeSession,
            DslCandidate candidate,
            boolean dryRun,
            Integer maxRows,
            double maxAutoCost,
            long maxAutoPlanRows) {
        List<QueryResultPayload.MetricFormulaCard> metricCards = buildMetricCards(plan.getSemanticDsl(), candidate);

        if (dryRun) {
            return new PipelineExecutionReport(
                    "DRY_RUN_OK",
                    "Dry-run 编译与 EXPLAIN 校验通过（未执行查询）。",
                    plan.getIntent().name(),
                    plan.getSemanticDsl(),
                    plan.getDslJson(),
                    plan.getSql(),
                    plan.getExplainTotalCost(),
                    plan.getExplainPlanRows(),
                    plan.getDatasourceCode(),
                    List.of(),
                    0,
                    false,
                    metricCards,
                    List.of(),
                    null,
                    null);
        }

        boolean costExceeded = maxAutoCost > 0 && plan.getExplainTotalCost() > maxAutoCost;
        boolean rowsExceeded = maxAutoPlanRows > 0 && plan.getExplainPlanRows() > maxAutoPlanRows;
        if (costExceeded || rowsExceeded) {
            String reason = String.format(Locale.ROOT,
                    "查询预估代价过高已被自动保护拦截（EXPLAIN cost=%.1f, 阈值=%.1f; planRows=%d, 阈值=%d）。"
                            + "请缩小 timeRange、增加过滤条件，或先使用 dryRun=true 检查编译后的 SQL 与执行计划。",
                    plan.getExplainTotalCost(), maxAutoCost,
                    plan.getExplainPlanRows(), maxAutoPlanRows);
            return new PipelineExecutionReport(
                    "BLOCKED",
                    reason,
                    plan.getIntent().name(),
                    plan.getSemanticDsl(),
                    plan.getDslJson(),
                    plan.getSql(),
                    plan.getExplainTotalCost(),
                    plan.getExplainPlanRows(),
                    plan.getDatasourceCode(),
                    List.of(),
                    0,
                    false,
                    metricCards,
                    List.of(),
                    "COST_GUARDRAIL_BLOCKED",
                    reason);
        }

        ExecutionOutcome exec = executePlan(plan, activeSession);
        if (!exec.success()) {
            return new PipelineExecutionReport(
                    "ERROR",
                    exec.error(),
                    plan.getIntent().name(),
                    plan.getSemanticDsl(),
                    plan.getDslJson(),
                    plan.getSql(),
                    plan.getExplainTotalCost(),
                    plan.getExplainPlanRows(),
                    plan.getDatasourceCode(),
                    List.of(),
                    0,
                    false,
                    metricCards,
                    List.of(),
                    "SQL_EXEC_FAILED",
                    exec.error());
        }

        List<Map<String, Object>> allRows = exec.rows() != null ? exec.rows() : List.of();
        int dbCap = getDbMaxRows();
        int effectiveMaxRows = (maxRows != null && maxRows > 0)
                ? Math.min(maxRows, dbCap)
                : dbCap;
        boolean truncatedByCap = allRows.size() > effectiveMaxRows;
        boolean hitDbSafetyCap = allRows.size() >= dbCap;
        boolean truncated = truncatedByCap || hitDbSafetyCap;
        List<Map<String, Object>> returnedRows = truncatedByCap
                ? new ArrayList<>(allRows.subList(0, effectiveMaxRows))
                : allRows;

        String msg = truncated
                ? "查询成功，返回 " + returnedRows.size() + " 行数据（结果已截断，上限 " + effectiveMaxRows + " 行）"
                : "查询成功，返回 " + returnedRows.size() + " 行数据";

        return new PipelineExecutionReport(
                "OK",
                msg,
                plan.getIntent().name(),
                plan.getSemanticDsl(),
                plan.getDslJson(),
                plan.getSql(),
                plan.getExplainTotalCost(),
                plan.getExplainPlanRows(),
                plan.getDatasourceCode(),
                returnedRows,
                returnedRows.size(),
                truncated,
                metricCards,
                List.of(),
                null,
                null);
    }

    private IntentResult.IntentType inferIntentFromDsl(SemanticQueryDSL dsl, List<String> metricCodes) {
        if (metricCodes == null || metricCodes.isEmpty()) {
            return IntentResult.IntentType.DETAIL_QUERY;
        }
        boolean hasDims = dsl.getDimensions() != null && !dsl.getDimensions().isEmpty();
        boolean hasTimeDim = dsl.getTimeDimension() != null;
        return (hasDims || hasTimeDim)
                ? IntentResult.IntentType.DIMENSION_ANALYSIS
                : IntentResult.IntentType.METRIC_QUERY;
    }

    private String validateDomainScope(SemanticQueryDSL dsl, List<String> metricCodes, String domainCode) {
        List<DslEntity> allEntities = safeList(metaDataService.getAllEntities());
        Set<String> allowedEntities = allEntities.stream()
                .filter(e -> e != null && domainCode.equalsIgnoreCase(e.resolvedDomainCode()))
                .map(DslEntity::getEntityCode)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (allowedEntities.isEmpty()) {
            return "业务域[" + domainCode + "]未配置任何可用实体，已拒绝查询";
        }
        if (dsl.getEntity() != null && !dsl.getEntity().isBlank()
                && !allowedEntities.contains(dsl.getEntity().trim())) {
            return "实体[" + dsl.getEntity().trim() + "]不属于当前业务域[" + domainCode + "]，已拒绝查询";
        }
        for (String code : metricCodes) {
            DslMetric m = metaDataService.getMetricByCode(code);
            if (m != null && m.getEntityCode() != null && !m.getEntityCode().isBlank()
                    && !allowedEntities.contains(m.getEntityCode().trim())) {
                return "指标[" + code + "]所属实体[" + m.getEntityCode() + "]不属于当前业务域[" + domainCode + "]，已拒绝查询";
            }
        }
        if (dsl.getDimensions() != null) {
            for (String dimCode : dsl.getDimensions()) {
                if (dimCode == null || dimCode.isBlank()) {
                    continue;
                }
                DslDimension d = metaDataService.getDimensionByCode(dimCode.trim());
                if (d != null && d.getEntityCode() != null && !d.getEntityCode().isBlank()
                        && !allowedEntities.contains(d.getEntityCode().trim())) {
                    return "维度[" + dimCode.trim() + "]所属实体[" + d.getEntityCode() + "]不属于当前业务域[" + domainCode + "]，已拒绝查询";
                }
            }
        }
        if (dsl.getPresetFilters() != null) {
            for (String filterCode : dsl.getPresetFilters()) {
                if (filterCode == null || filterCode.isBlank()) {
                    continue;
                }
                DslFilter f = metaDataService.getFilterByCode(filterCode.trim());
                if (f != null && f.getEntityCode() != null && !f.getEntityCode().isBlank()
                        && !allowedEntities.contains(f.getEntityCode().trim())) {
                    return "命名过滤规则[" + filterCode.trim() + "]所属实体[" + f.getEntityCode() + "]不属于当前业务域[" + domainCode + "]，已拒绝查询";
                }
            }
        }
        if (dsl.getAttributes() != null) {
            for (String attr : dsl.getAttributes()) {
                String prefix = extractEntityPrefix(attr);
                if (prefix != null && !allowedEntities.contains(prefix)) {
                    return "属性[" + attr + "]所属实体[" + prefix + "]不属于当前业务域[" + domainCode + "]，已拒绝查询";
                }
            }
        }
        if (dsl.getTimeDimension() != null && dsl.getTimeDimension().getField() != null) {
            String err = checkFieldDomain(dsl.getTimeDimension().getField(), domainCode, allowedEntities);
            if (err != null) {
                return err;
            }
        }
        if (dsl.getTimeRange() != null && dsl.getTimeRange().getField() != null) {
            String err = checkFieldDomain(dsl.getTimeRange().getField(), domainCode, allowedEntities);
            if (err != null) {
                return err;
            }
        }
        return checkFiltersDomain(dsl.getFilters(), domainCode, allowedEntities, 0);
    }

    private String checkFieldDomain(String field, String domainCode, Set<String> allowedEntities) {
        if (field == null || field.isBlank()) {
            return null;
        }
        String trimmed = field.trim();
        String prefix = extractEntityPrefix(trimmed);
        if (prefix != null && !allowedEntities.contains(prefix)) {
            return "字段[" + trimmed + "]所属实体[" + prefix + "]不属于当前业务域[" + domainCode + "]，已拒绝查询";
        }
        DslDimension dim = metaDataService.getDimensionByCode(trimmed);
        if (dim != null && dim.getEntityCode() != null && !dim.getEntityCode().isBlank()
                && !allowedEntities.contains(dim.getEntityCode().trim())) {
            return "维度[" + trimmed + "]所属实体[" + dim.getEntityCode() + "]不属于当前业务域[" + domainCode + "]，已拒绝查询";
        }
        return null;
    }

    private String checkFiltersDomain(
            List<SemanticFilter> filters, String domainCode, Set<String> allowedEntities, int depth) {
        if (filters == null || depth > 8) {
            return null;
        }
        for (SemanticFilter f : filters) {
            if (f == null) {
                continue;
            }
            if (f.isGroup()) {
                String nested = checkFiltersDomain(f.getChildren(), domainCode, allowedEntities, depth + 1);
                if (nested != null) {
                    return nested;
                }
                continue;
            }
            String target = f.resolveTargetCode();
            if (target == null || target.isBlank()) {
                continue;
            }
            String err = checkFieldDomain(target, domainCode, allowedEntities);
            if (err != null) {
                return err;
            }
        }
        return null;
    }

    private DslCandidate buildDomainScopedCandidate(String domainCode) {
        List<DslEntity> allEntities = safeList(metaDataService.getAllEntities());
        List<DslEntity> entities;
        Set<String> allowedEntityCodes;
        if (domainCode != null) {
            entities = allEntities.stream()
                    .filter(e -> e != null && domainCode.equalsIgnoreCase(e.resolvedDomainCode()))
                    .toList();
            allowedEntityCodes = entities.stream()
                    .map(DslEntity::getEntityCode)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        } else {
            entities = allEntities;
            allowedEntityCodes = null;
        }

        List<DslMetric> metrics = safeList(metaDataService.getAllMetrics()).stream()
                .filter(m -> m != null && (allowedEntityCodes == null
                        || (m.getEntityCode() != null && allowedEntityCodes.contains(m.getEntityCode()))))
                .toList();
        List<DslDimension> dimensions = safeList(metaDataService.getAllDimensions()).stream()
                .filter(d -> d != null && (allowedEntityCodes == null
                        || (d.getEntityCode() != null && allowedEntityCodes.contains(d.getEntityCode()))))
                .toList();
        List<DslFilter> namedFilters = safeList(metaDataService.getAllNamedFilters()).stream()
                .filter(f -> f != null && (allowedEntityCodes == null
                        || f.getEntityCode() == null || f.getEntityCode().isBlank()
                        || allowedEntityCodes.contains(f.getEntityCode())))
                .toList();
        List<DslRelation> relations = safeList(metaDataService.getAllRelations()).stream()
                .filter(r -> r != null && (allowedEntityCodes == null
                        || (allowedEntityCodes.contains(r.getSourceEntity())
                        && allowedEntityCodes.contains(r.getTargetEntity()))))
                .toList();

        List<DslAttribute> attributes = entities.stream()
                .filter(e -> e != null && e.getEntityCode() != null)
                .flatMap(e -> safeList(metaDataService.getAttributesByEntityCode(e.getEntityCode())).stream())
                .toList();
        List<DslFilter> systemFilters = entities.stream()
                .filter(e -> e != null && e.getEntityCode() != null)
                .flatMap(e -> safeList(metaDataService.getSystemFilters(e.getEntityCode())).stream())
                .toList();
        List<DslFilter> rowPermissionFilters = entities.stream()
                .filter(e -> e != null && e.getEntityCode() != null)
                .flatMap(e -> safeList(metaDataService.getRowPermissionFilters(e.getEntityCode())).stream())
                .toList();
        List<String> dimCodes = dimensions.stream()
                .map(DslDimension::getDimensionCode)
                .filter(Objects::nonNull)
                .toList();
        List<DslDimensionValue> dimensionValues = dimCodes.isEmpty()
                ? List.of()
                : safeList(metaDataService.getDimensionValuesByCodes(dimCodes));

        DslCandidate candidate = new DslCandidate();
        candidate.setEntities(entities);
        candidate.setMetrics(metrics);
        candidate.setDimensions(dimensions);
        candidate.setDimensionValues(dimensionValues);
        candidate.setNamedFilters(namedFilters);
        candidate.setRelations(relations);
        candidate.setAttributes(attributes);
        candidate.setSystemFilters(systemFilters);
        candidate.setRowPermissionFilters(rowPermissionFilters);
        candidate.setSynonyms(List.of());
        candidate.setGoldenCases(List.of());
        return candidate;
    }

    private List<QueryResultPayload.MetricFormulaCard> buildMetricCards(
            SemanticQueryDSL dsl, DslCandidate candidate) {
        if (dsl == null) {
            return List.of();
        }
        List<String> selected = dsl.resolveMetrics();
        if (selected.isEmpty()) {
            return List.of();
        }
        List<QueryResultPayload.MetricFormulaCard> cards = new ArrayList<>();
        for (String code : selected) {
            DslMetric metric = null;
            if (candidate != null && candidate.getMetrics() != null) {
                for (DslMetric m : candidate.getMetrics()) {
                    if (m != null && code.equals(m.getMetricCode())) {
                        metric = m;
                        break;
                    }
                }
            }
            if (metric == null && metaDataService != null) {
                metric = metaDataService.getMetricByCode(code);
            }
            if (metric != null) {
                QueryResultPayload.MetricFormulaCard card = new QueryResultPayload.MetricFormulaCard();
                card.setMetricCode(metric.getMetricCode());
                card.setMetricName(metric.getMetricName());
                card.setExpression(metric.getExpression());
                card.setFilterExpression(metric.getFilterExpression());
                card.setUnit(metric.getUnit());
                card.setDescription(metric.getDescription());
                cards.add(card);
            }
        }
        return cards;
    }

    private static String extractEntityPrefix(String code) {
        if (code == null) {
            return null;
        }
        int dot = code.indexOf('.');
        return (dot > 0 && dot < code.length() - 1) ? code.substring(0, dot).trim() : null;
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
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

    private static boolean isNonRetryableLlmUnavailable(String reason) {
        return reason != null && reason.contains("LLM_API_KEY 未配置");
    }

    private static String safeMsg(Throwable e) {
        return (e != null && e.getMessage() != null && !e.getMessage().isBlank())
                ? e.getMessage()
                : (e != null ? e.getClass().getSimpleName() : "unknown error");
    }
}
