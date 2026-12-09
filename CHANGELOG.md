# Changelog

All notable changes to **Open Data Agent** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and Semantic Versioning.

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
