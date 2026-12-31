# Changelog

All notable changes to **Open Data Agent** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and Semantic Versioning.

## [0.6.1] - 2026-12-31

### Added
- **Zero-Build Multi-Arch Container Delivery & Release Automation**:
  - Added `.dockerignore`, automated multi-arch (`linux/amd64`, `linux/arm64`) GHCR publish & GitHub Release workflow (`.github/workflows/release.yml` with job-scoped least-privilege permissions and tag-based `prerelease` detection), and a CI Docker build smoke test (`.github/workflows/ci.yml`).
  - Updated `Dockerfile` to use `--platform=$BUILDPLATFORM` for native builder compilation and aligned `docker-compose.yml` & `.env.example` around pre-built GHCR images (`ODA_IMAGE`, `DOCKER_BIZ_DB_URL`, `DSL_TIME_ZONE`).
- **AI Agent One-Shot Deployment Protocol**:
  - Added root `AGENTS.md` covering deterministic 3-step Docker deployment, read-only PostgreSQL onboarding (Cursor / Claude Code / Codex / OpenClaw), and `ArchitectureGuardsTest` engineering guardrails.
- **PostgreSQL View & Materialized View Auto-Modeling**:
  - Upgraded `MetadataBootstrapService` to scan `pg_catalog` base/partitioned tables, `VIEW`, and `MATERIALIZED VIEW` objects (with `includeViews` defaulting to `true`), support keyless views, and prioritize base/partitioned tables over views/materialized views when allocating canonical entity codes.

### Changed
- Replaced `LICENSE` with canonical Apache License 2.0 text, fixed `.gitignore` tracking (`.github`, `AGENTS.md`, `!.env.example`), and synced onboarding/security docs (`README.md`, `README_zh.md`, `CONTRIBUTING.md`, `SECURITY.md`, `docs/quickstart-your-db.md`).

### Fixed
- **MCP Mode Whitelist & Audit Trace Context**: Enforced active mode tool whitelists (`managed` / `semantic` / `full`) inside `McpServerService.handleToolCall` from the same single source of truth as `tools/list`, and added optional `question` on `execute_semantic_dsl` for trace/audit logging (falling back to DSL summary).
- **MOM/YOY & Drill-Across Zero-Filling and Fail-Fast Guards**: Fixed `AbstractDslTranslator` SQL generation for `MOM`/`YOY` + `fillMissingBuckets=true` and `drillAcross` + `fillMissingBuckets=true`, and added explicit fail-fast rejection for unsupported `drillAcross` + `comparison` combinations across `SemanticDslValidator`, `SemanticDslEnricher`, and `AbstractDslTranslator`.
- **Multi-Turn Nested Filter Context**: Updated `QueryContextRewriter` to recursively preserve nested `AND`/`OR` filter groups in `formatFilter` and carry `fillMissingBuckets`, `windowRank`, and `offset` into follow-up prompts.

## [0.6.0] - 2026-12-25

### Added
- **PostgreSQL Persistent Execution Trace (`data_agent.trace_execution_log`)**:
  - Added `docker/initdb/04_schema_trace.sql` and idempotent Section 4 in `docker/migrations/v0.6.0_upgrade.sql` with single-column indexes for durable Chat (`CHAT_FAST_PATH` / `CHAT_REACT`) and `MCP` trace logging.
  - Added `TraceExecutionLog`, `TraceExecutionLogMapper` (+ explicit PG XML SQL), `TracePersistenceService` (async non-blocking upsert + scheduled retention cleanup), and DB fallback/merge/filtering in `HostTraceRecorder` + `GET /api/v1/traces?channel=&status=&domain=&limit=`, plus channel filter pills and DSL preview in the Web UI Trace drawer.
- **Spec-Compliant Dual-Mode MCP Server & Zero-LLM Mode**:
  - Upgraded `McpServerController` and `McpServerService` (`data-agent.mcp.*`) to Streamable HTTP (`2025-03-26` / `2025-06-18` / `2024-11-05`, `Accept: application/json, text/event-stream`, HTTP `202 Accepted` notifications) plus legacy HTTP+SSE compatibility (`GET /mcp/sse` + `POST /mcp/messages`).
  - Added Dual-Mode tool exposure (`auto` | `managed` | `semantic` | `full`): cleanly exposes 4 orthogonal read-only tools in `managed` mode (`query_business_data`, `analyze_root_cause`, `list_metrics`, `list_metadata`) and 4 orthogonal 0-LLM tools in `semantic` mode (`search_semantic_context`, `execute_semantic_dsl`, `list_metrics`, `analyze_root_cause`), plus MCP read-only Resources (`oda://dsl-schema`, `oda://metrics`), `dryRun` previews, MCP cost guardrails, structured evidence chains (`compiledSql`, `metricDefinitions`, `explainCost`, `traceId`), and unified MCP trace persistence.
  - Enabled Zero-LLM graceful startup in `ModelConfig` & `DataAgentModelRouter.isLlmConfigured()` so Open Data Agent boots cleanly without `LLM_API_KEY` in `semantic` MCP mode.
  - Added open-source guides: `docs/mcp-guide.md` and `docs/quickstart-your-db.md`, plus Caffeine L1 caching across metadata, retriever, and in-memory stores.
- **Zero-Redis & Zero-Embedding Minimal Open-Source Stack**:
  - Added `ManagedAgentStateStore`, `InMemoryAgentStateStore`, and `InMemorySessionSnapshotStore` (`data-agent.memory.store=memory` by default), enabling full multi-turn conversations, 3-turn semantic snapshot stacks, and healthy `/actuator/health` with **PostgreSQL + 1 LLM API key only** (Redis remains opt-in via `--profile redis` and `DATA_AGENT_MEMORY_STORE=redis` for multi-node deployments).
  - Added `embedding.enabled=auto|true|false` auto-detection and OpenAI-compatible `embedBatch` in `EmbeddingClient`, plus non-blocking virtual-thread startup seeding in `DslEmbeddingSeedService` (zero startup stall and zero error spam when no embedding key is configured).
- **Smart Manufacturing Phase 1 Reference Model (MES + QMS + EAM)**:
  - Expanded `demo_factory` (`03_demo_manufacturing.sql`, idempotent `docker/migrations/v0.6.0_upgrade.sql`, and `examples/semantic-model-manufacturing.yaml`) from 4 to **6 entities** by adding `downtime_events` (equipment fault events) and `defect_records` (quality defect Pareto records), plus `started_at`, `planned_runtime_minutes`, and `ideal_cycle_seconds` on `work_orders`.
  - Added 9 industrial manufacturing KPIs (`oee`, `availability_rate`, `performance_rate`, `plan_achievement_rate`, `defect_rate`, `equipment_downtime`, `downtime_count`, `mttr_minutes`, `defect_record_qty`), 7 dimensions, 2 named filters (`unplanned_downtime`, `scrap_defect`), 12 synonyms, and 5 Golden Cases.
- **Industrial Hourly Time Analytics**: Added native PostgreSQL `HOUR` granularity (`DATE_TRUNC('hour', ...)` + `GENERATE_SERIES(..., INTERVAL '1 hour')`) and `LAST_24_HOURS` / `LAST_48_HOURS` timestamp-aware presets.
- **Minimalist Dual-Theme Web UI & Live Streaming UX**:
  - Redesigned zero-build `index.html` with pearl-white light (default) & obsidian dark themes, centered Welcome Hero 2x2 prompt cards, minimalist 4-action header (`New Chat` / `Traces` / `Workbench` / Theme toggle), floating capsule composer with live abort (`Stop`), and tucked 7-tab Workbench drawer (including dedicated `Settings` tab for Domain, API Key, and RLS `X-User-Context`).
  - Added real-time `[STEP_PROGRESS]` SSE stage streaming across `SqlHitlRunner` and `DataAgentServiceImpl`, enabled Fast-Path streaming LLM business summaries by default (`DATA_AGENT_FAST_PATH_LLM_SUMMARY=true`, supporting both single-row KPIs and grouped results with deterministic fallback on stream errors), and subscribed `bridgeFlux` before `workFlux` to prevent early progress loss.
- **Live End-to-End Manufacturing Evaluation**: Added opt-in `ManufacturingLiveE2eEvalTest` (`RUN_LIVE_E2E_EVAL=true`) measuring real LLM end-to-end NL → Intent → Retrieval → DSL → PG SQL → AST accuracy and latency, alongside 7 new manufacturing regression cases (`BC-24..BC-30`) and `StandaloneZeroDepTest`.

### Changed & Removed
- **Removed Legacy A2A/AgentCard Server**: Removed `agentscope-a2a-spring-boot-starter`, `DataAgentServerConfig`, `SqlAgentPrompt`, and `AgentToolRegistry` (guarded by `ArchitectureGuardsTest`), unifying external agent integration on REST/SSE and standard MCP (`POST /mcp`).
- **Thin MCP Controller & Explicit XML Memory Queries**: Extracted `McpServerService` from `McpServerController` (reading app version dynamically from configuration) and migrated remaining `LambdaQueryWrapper` calls in `MemorySummaryJob` and `MemoryProfileJob` to explicit PostgreSQL Mapper XML SQL.
- **PG-Only Cleanup**: Removed dead `SqlDialect.extraForbiddenKeywords()` and duplicate `dsl.translator.dialect` config; reused singleton `PostgreSqlTranslator` across dynamic pools.

### Fixed
- **PG Read-Only & Driver Security Hard-Lock**: `BusinessDataSourceRouter` and `DataSourceConfig` now enforce `readOnly=true` and `org.postgresql.Driver` unconditionally in code, rejecting non-PG driver class names and ignoring `read_only=false`.
- **AST Whitelist Alignment**: Added PostgreSQL native aggregates and statistical functions (`STRING_AGG`, `ARRAY_AGG`, `BOOL_AND`, `BOOL_OR`, `JSON_AGG`, `JSONB_AGG`, `STDDEV*`, `VARIANCE`/`VAR_*`, `PERCENTILE_CONT`, `PERCENTILE_DISC`) to `SqlSafetyValidator`, eliminating false rejections on Enricher-supported expressions.
- **Developer Ergonomics & Data Integrity**:
  - Set `spring.profiles.default=local` and inherited `agentscope.openai.*` into `data-agent.model.tiers.*` so `./config/application-local.yaml` loads automatically when running directly from IDEs without explicit profile flags and works consistently with any OpenAI-compatible provider.
  - Updated Golden Case creation/promotion (`BadCaseService` & `DslGoldenCaseMapper.xml`) to initialize `last_editor`/`last_edited_dt` on insert and default blank `description` to `question`.
  - Handled `NoResourceFoundException` (404) and `HttpRequestMethodNotSupportedException` (405) cleanly in `GlobalExceptionHandler` and embedded an inline SVG favicon in `index.html`.
- **Concurrency Isolation**: Bound unique per-turn `traceId` on `DataAgentChatContext` to prevent same-session concurrent trace cross-contamination, and guarded `SqlConfirmRegistry` Redis session-key deletion with compare-before-delete so completing an older confirmation never wipes a newer concurrent slot.

## [0.5.0] - 2026-12-09

### Added
- **Semantic Model as Code (YAML)**: Added declarative YAML semantic model import, export, and validation (`SemanticModelYamlService`, `GET /api/v1/metadata/yaml/export`, `POST /api/v1/metadata/yaml/validate`, `POST /api/v1/metadata/yaml/apply`) using SnakeYAML `SafeConstructor`, plus reference model `examples/semantic-model-manufacturing.yaml`.
- **Standard MCP Server (`POST /mcp`)**: Added JSON-RPC 2.0 Model Context Protocol server (`McpServerController`) supporting `initialize`, `ping`, `tools/list`, and `tools/call` with 4 read-only semantic tools (`query_business_data`, `analyze_root_cause`, `list_metrics`, `list_metadata`).
- **Advanced PostgreSQL-Native Semantic DSL Capabilities**:
  - Nested `AND`/`OR` filter groups (`SemanticFilter.logic` + `children`)
  - Pagination `offset` (`LIMIT x OFFSET y`)
  - Grouped Top-N window ranking (`SemanticWindowRank`: `ROW_NUMBER` / `RANK` / `DENSE_RANK`)
  - Missing time-bucket zero-filling (`fillMissingBuckets` via PostgreSQL `GENERATE_SERIES` calendar spine)
  - Cross-fact-table multi-entity queries (`drillAcrossBranches` via multi-CTE `FULL OUTER JOIN`)
- **Pluggable Identity Context & Production Security**:
  - `UserContextResolver` / `DefaultUserContextResolver` supporting `header`, `signed` (HMAC-SHA256), and `jwt` (HS256 Bearer) modes with fail-closed validation.
  - Constant-time `X-API-KEY` verification covering `/api/v1/**`, `/mcp/**`, and RPC endpoints.
  - `GlobalExceptionHandler` returning structured JSON errors (`400` / `422` / `500`).
  - `POST /api/v1/chat` SSE endpoint (retaining `GET /api/v1/chat` compatibility).
  - Default `DATA_AGENT_CARD_ENABLED=false` to prevent unauthenticated AgentCard exposure.
- **Distributed Multi-Node Redis Pub/Sub Sync**: Added optional Redis Pub/Sub synchronization for HITL confirmation decisions (`SqlConfirmRegistry`) and metadata/DSL cache invalidation (`DslMetaDataServiceImpl` + `SemanticQueryPipeline`) with graceful standalone fallback.
- **pgvector HNSW Indexes & Dynamic 14-Month Demo Dataset**:
  - Idempotent HNSW cosine indexes on all 8 `dsl_*` vector tables and `memory_session_summary` (`01_schema_metadata.sql`, `02_schema_memory.sql`, `docker/migrations/v0.5.0_upgrade.sql`), plus SQL templates for 768/1024/1536 embedding dimensions.
  - Rebuilt `03_demo_manufacturing.sql` with ~160 deterministic `CURRENT_DATE`-anchored work orders spanning 14 months for out-of-the-box YoY, MoM, trend, and root-cause analysis.
- **Containerization & Health Checks**: Added multi-stage non-root `Dockerfile` with Spring Boot Actuator `/actuator/health` healthcheck and full-stack `docker-compose.yml` (`--profile full`).
- **Full Flywheel & Semantic Modeling Web UI**: Upgraded zero-build `index.html` with Domain & User Context controls, `Save Golden` / `Report Issue` actions on result cards, and a 6-tab management drawer (`Metadata`, `Bad Cases`, `Bootstrap`, `YAML Model`, `Traces`, `Memory`).
- **Real PostgreSQL Integration Tests & Multi-Domain Benchmark**: Added Testcontainers-based `PostgresIntegrationTest`, `Nl2Dsl2SqlBenchmarkRunnerTest`, `benchmark_multi_domain.json` (manufacturing + e-commerce), and `docs/benchmark.md`.
- **Open-Source Governance**: Added `CONTRIBUTING.md`, `SECURITY.md`, `CHANGELOG.md`, and GitHub Issue / PR templates.

### Fixed
- Fixed `SemanticDslEnricher` `table_alias` qualification for role-playing joins, overly broad `isTautologyFilter` dropping valid `IS NOT NULL` system filters, and `LIKE` escaping for values containing `_` (e.g. `PRD_S01`).
- Fixed `MetadataBootstrapService` table qualification mismatch on non-`public` schemas.
- Fixed timezone alignment (`SemanticTimeRange.getDefaultZoneId()`) in `DslGenerationTool` and `SemanticQueryPipeline`.
- Fixed `HostTraceRecorder` multi-turn trace overwrite by indexing with unique `traceId`, and fixed `SqlHitlRunner.runDetailed` ignoring explicit `timeoutMs`.
- Fixed frontend Trace duration displaying `0ms`, multiline SSE chunk parsing with `fetch` / API Key, and XSS vulnerabilities in `index.html` (`escapeHtml` + DOM event listeners).
- Removed domain-specific manufacturing hardcoding from `QueryClarificationService` and `RuleIntentClassifier`, adding full English intent/follow-up coverage.
- Migrated `MemoryController` queries into `MemoryManagementService` with explicit PostgreSQL Mapper XML files.
- Optimized `DslRetriever` lexical/enum recall using `cacheVersion`-indexed in-memory caches.

## [0.4.0] - 2026-03-10

### Added
- Deterministic server-side `SemanticQueryPipeline` + immutable `CompiledQueryPlan`, retiring the inner 9-step SQL ReAct loop (reducing typical queries from 12–15 LLM calls to 3 while sealing the LLM-to-SQL boundary).
- JSqlParser AST read-only function & table whitelist (`SqlSafetyValidator`) and `ArchitectureGuardsTest` static guardrails.
- Calendar-interval `MOM` / `YOY` self-joins with pre-expanded first-period windows and `FULL OUTER JOIN (IS NOT DISTINCT FROM)` scalar comparisons.
- Statistically exact `RootCauseAnalysisService` with metadata `polarity`, `numerator_expression`, `denominator_expression` (`docker/migrations/v0.4.0_upgrade.sql`), and first-order Rate + Mix decomposition.
- Hybrid RRF retrieval (`DslRetriever`) combining pgvector semantic search with lexical, enum value, synonym, and named filter matching.
- Local secret isolation under gitignored `./config/application-local.yaml` with Maven and CI anti-leak checks.

## [0.3.0] - 2026-02-15

### Added
- Deterministic relative `timeRange` presets and CTE/Window `comparison` (`MOM` / `YOY` / `SHARE`).
- `information_schema` auto-modeling bootstrap (`POST /api/v1/metadata/bootstrap`, `/bootstrap/apply`).
- PostgreSQL `EXPLAIN (FORMAT JSON)` smart HITL risk grading and low-confidence query clarification.
- Structured SSE `[QUERY_RESULT_JSON]` payload with metric transparency cards, zero-CDN SVG auto-charts, sortable tables, and CSV export.
- Multi-dimension `analyze_root_cause` Host tool.

## [0.2.0] - 2026-01-20

### Added
- PostgreSQL-native semantic engine with `dsl_datasource` multi-PG routing and `DATE_TRUNC` time-bucket trends.
- Metric-level `filter_expression` compiled to PostgreSQL `FILTER (WHERE ...)`, entity `default_time_column`, and retired `dsl_metric_attribute`.
- `dsl_filter` (`SYSTEM`, `NAMED`, `ROW_PERMISSION`) with parameterized `:user.<key>` fail-closed RLS.
- Golden Case dynamic Few-Shot library + Bad Case review & promotion flywheel.
- 3-turn Redis semantic snapshot stack + domain-isolated PostgreSQL hybrid long-term memory.
- Offline Base Case regression evaluation suite (`BaseCaseRegressionSuiteTest`).

## [0.1.0] - 2025-12-20

### Added
- Initial open-source release: domain-agnostic NL2DSL2SQL semantic engine, dual-datasource read-only isolation, smart manufacturing MES demo dataset, Redis + PostgreSQL memory system, and zero-build Web UI.
