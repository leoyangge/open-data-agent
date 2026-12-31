# Open Data Agent

**English** | [简体中文](README_zh.md)

**Open Data Agent** is an open-source, **PostgreSQL-native Smart Manufacturing Semantic NL2DSL2SQL Data Agent & Dual-Mode MCP Server** built with **Spring Boot 3.5 + Java 21 + AgentScope 2.0 + PostgreSQL 16 (pgvector)** — running out-of-the-box with **just PostgreSQL + 1 LLM API key (or PostgreSQL ONLY in Zero-LLM Semantic MCP mode; zero-Redis & zero-Embedding quickstart)**, with opt-in Redis cluster sync and pgvector HNSW hybrid retrieval.

Unlike fragile "raw Text-to-SQL" prompts that let LLMs hallucinate table/column names and concatenate SQL strings, Open Data Agent enforces a **deterministic semantic layer**:

> **Natural Language → Intent Classification → Zero-Embedding Lexical/Enum or Hybrid pgvector HNSW RRF Retrieval → Structured DSL → Server-Side Compile Loop (Validation → BFS JOIN Enrichment → PostgreSQL Parameterized SQL → JSqlParser AST Whitelist → PG EXPLAIN) → Immutable Plan HITL Approval → Read-Only Execution**

---

## Live Studio Demo

![Open Data Agent Web Studio Walkthrough](docs/assets/demo-studio-walkthrough.gif)
*Minimalist Light/Dark Studio UI: real-time `[STEP_PROGRESS]` stages, zero-CDN SVG charts, metric transparency cards, streaming summary, and persistent PG Trace drawer across Chat & MCP channels.*

---

## 60-Second Quick Start (Zero JDK / Maven Required)

No Redis and no Embedding API key are required for standalone mode — multi-turn follow-ups, HITL approval, root-cause analysis, YAML modeling, and Dual-Mode MCP Server all work out-of-the-box.

### Option 1: One-Command Pre-Built Docker (Recommended — 60s Zero-Build)

Pulls the official multi-arch (`linux/amd64`, `linux/arm64`) image `ghcr.io/leoyangge/open-data-agent:latest` alongside PostgreSQL 16 (`pgvector`):

```bash
git clone https://github.com/leoyangge/open-data-agent.git && cd open-data-agent
cp .env.example .env
# Edit .env and set LLM_API_KEY (or leave blank for Zero-LLM Semantic MCP mode!)
docker compose --profile full up -d
# Developing locally from source? Add --build:
# docker compose --profile full up -d --build
```

Verify readiness at `http://localhost:8080/actuator/health`, then open **`http://localhost:8080`** and try:
- `按车间对比OEE、时间开动率和计划达成率`
- `哪台设备的非计划停机时长最长？`
- `按故障分类统计停机次数和平均修复时间MTTR`
- `按不良分类统计质检不良数及占比`
- `按小时查看最近24小时设备停机时长趋势`
- `最近7天为什么良品率下降了？`
- Follow-up: `那焊装车间呢？`

> **Connecting your own PostgreSQL database?** Skip `demo_factory` sample data via the 3-line initdb toggle in `docker-compose.yml`, set `DOCKER_BIZ_DB_URL` / `BIZ_DB_USERNAME` / `BIZ_DB_PASSWORD` in `.env`, and follow [docs/quickstart-your-db.md](docs/quickstart-your-db.md).

### Option 2: One-Sentence AI Agent Deployment (Claude Code / Cursor / Codex / OpenClaw)

Paste this single sentence into your AI coding agent — it follows the deterministic [AGENTS.md](AGENTS.md) playbook automatically:

```text
Clone https://github.com/leoyangge/open-data-agent and follow AGENTS.md to deploy it with Docker Compose (using my LLM_API_KEY, or leave blank for Zero-LLM MCP mode), verify /actuator/health is UP, and walk me through connecting my read-only PostgreSQL database.
```

---

## Architecture

![Deterministic NL2DSL2SQL Security Pipeline](docs/assets/architecture-nl2dsl2sql.gif)
*Step-by-step deterministic pipeline enforcing the LLM-to-SQL hard boundary, BFS JOIN enrichment, JSqlParser AST whitelist, PG EXPLAIN check, and persistent `trace_execution_log`.*

<details>
<summary>View System Topology Diagram (Mermaid)</summary>

```mermaid
flowchart TB
    UI["Web UI (Zero-Build Dual-Theme Studio: Chat + Trace + 7-Tab Workbench) / REST & SSE (POST/GET /api/v1/chat) / MCP Server (POST /mcp)"] --> Auth["ApiKeyAuthFilter + UserContextResolver (header / signed / jwt)"]
    Auth --> Host["Host Agent (ReAct + Tiered Model Router) / Direct Fast-Path (Live Steps + Streaming Summary)"]
    Host -->|call_sql_agent| Pipeline["Deterministic SemanticQueryPipeline (NL2DSL2SQL + HITL)"]
    Host -->|analyze_root_cause| RCA["RootCauseAnalysisService (First-Order Rate + Mix Decomposition)"]

    Pipeline --> Intent["Rule + LLM Intent Classifier (ZH / EN)"]
    Pipeline --> Retriever["Hybrid RRF Retriever (pgvector HNSW + Cached Lexical/Enum + Synonyms)"]
    Pipeline --> DSL["DSL Generator & Validator (OR Groups / WindowRank / Drill-Across / Offset)"]
    Pipeline --> Enricher["Semantic Enricher (BFS Shortest JOIN + table_alias + 1:N Fan-out Guard + Fail-Closed RLS)"]
    Pipeline --> Translator["PostgreSQL-Native Parameterized SQL Translator"]
    Pipeline --> Safety["JSqlParser AST Read-Only Safety Validator"]
    Safety --> Executor["Isolated Read-Only PostgreSQL DataSource Router (EXPLAIN + SELECT)"]

    Host <--> Store["Short-Term Store (Default Zero-Redis In-Memory | Optional Redis + Pub/Sub Sync)"]
    Host --> PG["PostgreSQL 16 + pgvector HNSW (data_agent: 12 dsl_* + 3 memory_* + trace_execution_log)"]
    Executor --> BizDB["Read-Only PostgreSQL Business DBs (demo_factory 6-Table MES/QMS/EAM / Multi-PG)"]
```

</details>

---

## Why Semantic DSL Instead of Raw Text-to-SQL?

| Dimension | Raw Text-to-SQL | Open Data Agent (Semantic DSL) |
|---|---|---|
| **SQL Generation** | LLM writes raw SQL directly | LLM outputs structured JSON `SemanticQueryDSL`; SQL is deterministically generated by `PostgreSqlTranslator` |
| **PostgreSQL-Native Power** | Lowest-common-denominator SQL | Native `FILTER (WHERE ...)`, `DATE_TRUNC`, `INTERVAL` calendar self-joins, `FULL OUTER JOIN (IS NOT DISTINCT FROM)`, `GENERATE_SERIES`, `EXPLAIN (FORMAT JSON)`, and `pgvector` HNSW |
| **JOIN Correctness** | Error-prone multi-table joins | BFS shortest path over `dsl_relation` with `table_alias` role-playing & `1:N` fan-out guard |
| **SQL Injection & Safety** | High risk of string concatenation | LLM never relays SQL; JDBC `?` parameter binding + JSqlParser AST function/schema/table whitelist |
| **Human-in-the-Loop** | Usually absent | Bound to immutable server-side `CompiledQueryPlan` (smart EXPLAIN auto-pass + TOCTOU-free approval + optional Redis Pub/Sub cross-node sync) |
| **DB & Tenant Isolation** | Shares read-write credentials | Dual-datasource isolation (`metaDataSource` vs read-only `businessDataSource`) + fail-closed `:user.<key>` RLS (`header` / HMAC `signed` / `jwt`) |
| **Latency & Streaming UX** | Multiple slow blind ReAct loops | Direct SQL Fast-Path skips redundant Host LLM hops (0-LLM compile on Golden Case / DSL cache hit), streams real-time `[STEP_PROGRESS]` stages + charts + token-by-token summary |
| **Modeling & Flywheel** | Ad-hoc prompt tuning | Declarative **YAML Semantic Model as Code**, `information_schema` auto-bootstrap, minimalist light/dark Web UI (with tucked 7-tab governance workbench), and standard MCP Server |

---

## Local Development Quick Start (Local App + Docker PostgreSQL)

For local Java development or custom source changes (see the **60-Second Quick Start** above for zero-build Docker deployment):

1. **Start PostgreSQL 16 (pgvector)**:

```bash
cp .env.example .env
docker compose up -d
# Optional multi-node cluster mode with Redis:
# docker compose --profile redis up -d
```

This automatically initializes:
- `data_agent` schema (**required**): **12 semantic metadata tables** (`dsl_*`, with pgvector HNSW cosine indexes on all 8 vector tables) + **3 long-term memory tables** (`memory_*`) + **1 persistent execution trace table** (`trace_execution_log`, capturing both Chat and MCP queries)
- `demo_factory` schema (**optional sample dataset**): **6-table Smart Manufacturing (MES + QMS + EAM) dataset** (`workshops`, `production_lines`, `equipments`, `work_orders` spanning 14 months + `downtime_events` + `defect_records`) with 17 built-in manufacturing KPIs (**OEE**, **Availability**, **Performance**, **Plan Achievement**, **Yield Rate**, **Defect Rate**, **Equipment Downtime**, **MTTR**, **Defect Pareto**)
- `data_agent_reader` role: strict read-only PostgreSQL user granted `SELECT` only on `demo_factory` (zero access to `data_agent.*`)

> **Using an existing native PostgreSQL 16 (+ `pgvector`) instead of Docker?** Create database `open_data_agent`, then run `docker/initdb/01_schema_metadata.sql`, `02_schema_memory.sql`, and `04_schema_trace.sql` (also run `03_demo_manufacturing.sql` if you want the 6-table sample factory; skip `03` if connecting directly to your own PostgreSQL business database — see [10-Minute Own DB Quickstart](docs/quickstart-your-db.md)).

2. **Configure Your LLM Key** (Embedding is optional and auto-disabled when blank):

Copy `config/application-local.yaml.example` to `./config/application-local.yaml` (project root `config/`, gitignored and never packaged into JARs — **do not** place it under `src/main/resources/`), or export environment variables:

```bash
export LLM_API_KEY=your-llm-key
export LLM_BASE_URL=https://api.deepseek.com
export LLM_MODEL_NAME=deepseek-chat

# Optional: enable pgvector HNSW hybrid retrieval for large metadata catalogs
# export EMBEDDING_BASE_URL=https://api.siliconflow.cn
# export EMBEDDING_API_KEY=your-embedding-key
# export EMBEDDING_MODEL=BAAI/bge-m3

# Optional: disable Fast-Path streaming LLM summary for 0-LLM deterministic summaries (default: true)
# export DATA_AGENT_FAST_PATH_LLM_SUMMARY=false
```

3. **Run Open Data Agent**:

`spring.profiles.default` is set to `local`, so `./config/application-local.yaml` is loaded automatically whether you run via Maven or click **Run / Debug** directly in your IDE (pass `-Dspring.profiles.active=prod` in production to bypass `local`):

```bash
mvn spring-boot:run
```

---

## Semantic Model as Code (YAML) & Multi-PG Routing

1. **Declarative YAML Modeling**: Manage your semantic layer in Git instead of hand-writing SQL inserts. See [examples/semantic-model-manufacturing.yaml](examples/semantic-model-manufacturing.yaml) for a complete template and use:
   - `GET /api/v1/metadata/yaml/export` — export live metadata to YAML
   - `POST /api/v1/metadata/yaml/validate` — safe-parse (`SafeConstructor`) and validate cross-references
   - `POST /api/v1/metadata/yaml/apply` — idempotently upsert into `data_agent.dsl_*` and optionally reindex pgvector
   - Or manage directly inside the Web UI's right-hand **Workbench** drawer (**YAML 模型** / **自动建模** / **案例治理** / **设置** tabs).
2. **100% PostgreSQL-Native Single-DB & Multi-PG Routing**:
   - **100% PostgreSQL-Native Policy**: Metadata and read-only business queries run exclusively on **PostgreSQL** (`org.postgresql.Driver` & `readOnly=true` hard-locked in code). For heterogeneous legacy MES/ERP databases (SQL Server / Oracle / MySQL), sync read-only tables into PostgreSQL via external ETL, CDC, or `postgres_fdw`.
   - Single business DB: keep `DSL_DIALECT=postgresql` and configure `BIZ_DB_URL`, `BIZ_DB_USERNAME`, `BIZ_DB_PASSWORD`.
   - Multi-PG coexistence: register additional read-only PostgreSQL databases in `data_agent.dsl_datasource` (supporting `${ENV_VAR}` placeholders for credentials) and bind `dsl_entity.datasource_code`.

---

## Dual-Datasource Isolation & Enterprise Security

- **`metaDataSource` (`@Primary`)**: Read-write pool for MyBatis-Plus (`data_agent.dsl_*` and `data_agent.memory_*`).
- **`businessDataSource` (`businessJdbcTemplate`)**: Isolated read-only pool injected exclusively into `SqlExecuteTool` / `BusinessDataSourceRouter`, enforced with dedicated read-only role, `readOnly=true`, session timeout, and `maxRows`.
- **Production Security Controls**:
  - `API_KEY_REQUIRED=true` + `DATA_AGENT_API_KEY` protects `/api/v1/**` and `/mcp/**` using constant-time comparison.
  - `DATA_AGENT_USER_CONTEXT_MODE` (`header` | `signed` | `jwt`) + `DATA_AGENT_USER_CONTEXT_SECRET` verifies identity claims for fail-closed `:user.<key>` RLS.
  - Dynamic multi-PG pools (`dsl_datasource`) hard-lock `readOnly=true` and `org.postgresql.Driver` in code.

---

## Dual-Mode MCP Server (`POST /mcp` & Legacy SSE `GET /mcp/sse`)

![Dual-Mode MCP Server Explainer](docs/assets/mcp-dual-mode.gif)
*`data-agent.mcp.mode=auto` exposes 4 orthogonal read-only tools per mode: `managed` for enterprise Dify/IM bots, or `semantic` (Zero-LLM Key!) for Cursor / Claude Code / Cherry Studio.*

Open Data Agent ships a spec-compliant JSON-RPC 2.0 **Model Context Protocol (MCP)** server supporting **Streamable HTTP (`2025-03-26` / `2025-06-18` / `2024-11-05`)**, legacy HTTP+SSE (`GET /mcp/sse` + `POST /mcp/messages`), MCP read-only **Resources** (`oda://dsl-schema`, `oda://metrics`), `dryRun` EXPLAIN previews, structured evidence chains (`compiledSql`, `metricDefinitions`, `explainCost`, `traceId`), and **persistent PG Trace logging** (`data_agent.trace_execution_log`).

To avoid LLM tool-selection ambiguity, `data-agent.mcp.mode` (default `auto`) exposes **4 orthogonal read-only tools** per mode (raw SQL is strictly forbidden):
- **`managed` mode** (auto-selected when `LLM_API_KEY` is configured — ideal for Dify, IM bots & enterprise agents): `query_business_data`, `analyze_root_cause`, `list_metrics`, `list_metadata`
- **`semantic` mode (0-LLM!)** (auto-selected when `LLM_API_KEY` is blank — ideal for Cursor, Claude Code, Claude Desktop & Cherry Studio): `search_semantic_context`, `execute_semantic_dsl`, `list_metrics`, `analyze_root_cause` — boots cleanly with **PostgreSQL only (zero LLM API key)**!
- **`full` mode** (explicit opt-in): exposes all 6 read-only tools.

See [docs/mcp-guide.md](docs/mcp-guide.md) for copy-paste client configs (Cursor / Claude Code / Claude Desktop / Cherry Studio / Dify) and [docs/quickstart-your-db.md](docs/quickstart-your-db.md) for connecting your own PostgreSQL database.

---

## API Overview

| Endpoint | Method | Description |
|---|---|---|
| `/api/v1/chat` | `POST` / `GET` (SSE) | Streaming query with live `[STEP_PROGRESS]` stages, `[QUERY_RESULT_JSON]` cards, HITL confirmation & streaming summary |
| `/api/v1/chat/confirm` | `POST` (JSON) | Approve or reject a pending HITL SQL execution (supports multi-node Redis Pub/Sub sync) |
| `/mcp` | `POST` (Streamable HTTP) | Standard Dual-Mode MCP Server (`2025-03-26`: `initialize` / `ping` / `tools/*` / `resources/*` / `202` notifications) |
| `/mcp/sse` & `/mcp/messages` | `GET` (SSE) / `POST` | Legacy MCP HTTP+SSE transport compatibility (for older Dify / LangChain / Cherry Studio clients) |
| `/api/v1/traces` | `GET` (JSON) | List recent unified Chat & MCP traces from in-memory + PG `trace_execution_log` (`?channel=&status=&domain=&limit=`) |
| `/api/v1/traces/{id}` | `GET` (JSON) | Detailed trace by `traceId` or latest by `sessionId` (automatic PG fallback after restart/eviction) |
| `/api/v1/memory/session/{sessionId}` | `GET` / `DELETE` | Inspect or reset short-term state (in-memory or Redis), 3-turn snapshot stack, PG turns & summary |
| `/api/v1/memory/user/{userId}` | `GET` / `DELETE` | Inspect or reset long-term user profile & domain summaries |
| `/api/v1/metadata/overview` | `GET` (JSON) | Inspect loaded DSL metadata & dynamic suggested questions (`?domain=`) |
| `/api/v1/metadata/datasources` | `GET` / `POST /reload` | List registered read-only PostgreSQL business DBs (passwords masked) or hot-reload pools |
| `/api/v1/metadata/reindex` | `POST` (JSON) | Seed missing or rebuild (`?force=true`) pgvector embeddings |
| `/api/v1/metadata/yaml/export` | `GET` (`text/yaml`) | Export semantic model as declarative YAML (`?domain=`) |
| `/api/v1/metadata/yaml/validate` | `POST` (JSON) | Validate declarative YAML syntax and cross-object integrity |
| `/api/v1/metadata/yaml/apply` | `POST` (JSON) | Idempotently apply declarative YAML to `data_agent.dsl_*` (+ optional `reindex`) |
| `/api/v1/metadata/golden-cases` | `GET` / `POST` | List or create validated Golden Cases (auto-defaults blank description to `question` & initializes audit fields) |
| `/api/v1/metadata/bad-cases` | `GET` / `POST /feedback` | List or report Bad Cases pending review |
| `/api/v1/metadata/bad-cases/{id}/promote` | `POST` (JSON) | Validate human-corrected DSL and promote into Golden Cases (`POST /dismiss` to ignore) |
| `/api/v1/metadata/bootstrap` | `POST` / `POST /apply` | Scan PG tables, views, and materialized views to generate and idempotently apply a semantic model draft |
| `/actuator/health` | `GET` (JSON) | Spring Boot Actuator readiness/liveness probe |

---

## Evaluation, Benchmarks & Testing

See [docs/benchmark.md](docs/benchmark.md) and [docs/dsl-schema-reference.md](docs/dsl-schema-reference.md) for full details:

```bash
# Architecture & static guardrails
mvn -B test -Dtest=ArchitectureGuardsTest

# Full unit test suite + 30-case manufacturing compiler regression + multi-domain benchmark
mvn -B clean test

# Opt-in live LLM end-to-end Smart Manufacturing NL2DSL2SQL eval (requires LLM_API_KEY)
RUN_LIVE_E2E_EVAL=true LLM_API_KEY=your-key mvn -B test -Dtest=ManufacturingLiveE2eEvalTest

# Real PostgreSQL 16 + pgvector Testcontainers integration tests (auto-skipped if Docker unavailable)
mvn -B test -Dtest=PostgresIntegrationTest
```

---

## Roadmap

- **v0.1.0**: Domain-agnostic semantic engine, dual-datasource read-only isolation, smart manufacturing demo, optional Rerank/HITL toggle, unified Redis+PG memory.
- **v0.2.0**: PostgreSQL-native semantic engine with `dsl_datasource` multi-DB routing, `DATE_TRUNC` trends, metric `filter_expression` (`FILTER (WHERE ...)`), `dsl_filter` (`SYSTEM` / `NAMED` / `:user.<key>` RLS), Golden/Bad Case flywheel, 3-turn Redis snapshot stack, and offline Base Case regression suite.
- **v0.3.0**: Deterministic `timeRange` presets + CTE/Window `comparison` (`MOM` / `YOY` / `SHARE`), `information_schema` auto-modeling bootstrap, PG `EXPLAIN` smart HITL + clarification, structured SSE `[QUERY_RESULT_JSON]` with zero-CDN SVG charts, and `analyze_root_cause`.
- **v0.4.0**: Deterministic server-side `SemanticQueryPipeline` + immutable `CompiledQueryPlan`, JSqlParser AST read-only whitelist (`SqlSafetyValidator`) + `ArchitectureGuardsTest`, gap-safe calendar-interval YoY/MoM self-joins, statistically exact `RootCauseAnalysisService` (`polarity` + Rate/Mix decomposition), and hybrid pgvector + lexical/enum RRF retrieval.
- **v0.5.0**: 100% **PostgreSQL-native** semantic engine upgrade with Declarative **YAML Semantic Model as Code**, standard **MCP Server** (`POST /mcp`), advanced DSL (**OR groups / grouped Top-N `windowRank` / `offset` / `GENERATE_SERIES` `fillMissingBuckets` / cross-fact `drillAcross`**), pluggable identity verification (`header` / `signed` / `jwt`) & distributed Redis Pub/Sub sync, pgvector HNSW indexes & 14-month dynamic demo data, multi-stage Docker full-stack deployment, 6-tab flywheel Web UI, Testcontainers PG integration tests, and reproducible multi-domain benchmark.
- **v0.6.0**: **Smart Manufacturing Phase 1, Persistent PG Trace & Dual-Mode Open-Source MCP Release** — minimal quickstart with **PostgreSQL + 1 LLM Key (or PostgreSQL ONLY in Zero-LLM Semantic MCP mode)** (clean zero-Redis `InMemory` stores, zero-Embedding auto-disable + async batch vector seeding, Caffeine L1 caches, and `spring.profiles.default=local` zero-flag IDE launch), **persistent PostgreSQL Trace table** (`data_agent.trace_execution_log` unifying Chat & MCP traces with retention cleanup & UI channel filtering), **Dual-Mode MCP Server** (`auto` / `managed` / `semantic` 0-LLM / `full` with Streamable HTTP `2025-03-26`, Legacy SSE `/mcp/sse`, `search_semantic_context`, `execute_semantic_dsl`, `dryRun`, structured evidence chains & read-only MCP Resources), 6-table **MES/QMS/EAM** reference model (`downtime_events`, `defect_records`, 17 KPIs including OEE / Availability / Performance / Plan Achievement / MTTR / Defect Pareto), native PG **`HOUR`** granularity & `LAST_24_HOURS`/`LAST_48_HOURS` presets, minimalist **Light/Dark Web UI** with live `[STEP_PROGRESS]` pipeline streaming + Fast-Path streaming summary + tucked 7-tab Workbench, PG-only security hard-locks & legacy A2A removal, aligned PG aggregate/percentile AST whitelist, zero `LambdaQueryWrapper`, and opt-in Live LLM E2E Manufacturing Eval.
- **v0.6.1**: **60-Second Zero-Build Distribution & Agent Onboarding** — pre-built multi-arch (`linux/amd64`, `linux/arm64`) GHCR Docker images & automated GitHub Release workflow, root `AGENTS.md` one-sentence AI Agent deployment playbook, PostgreSQL **view & materialized view** auto-modeling (`bootstrap`), compiler/MCP reliability refinements, and canonical `Apache-2.0` license & docs alignment.
- **v0.7.0 (Planned)**: Multi-tenant workspace & fine-grained RBAC governance, scheduled metric anomaly alerts & report subscriptions, visual semantic graph / relation editor, and additional industry starter packs (e-commerce / SaaS / supply-chain).

## Contributing & Security

- Contributions are welcome — see [CONTRIBUTING.md](CONTRIBUTING.md).
- Security disclosures — see [SECURITY.md](SECURITY.md).
- Release history — see [CHANGELOG.md](CHANGELOG.md).

## License

Apache License 2.0 — see [LICENSE](LICENSE).
