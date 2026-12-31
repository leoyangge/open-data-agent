# AGENTS.md — Open Data Agent

> Instructions for AI coding & deployment agents (**Cursor**, **Claude Code**, **Codex**, **OpenClaw**).
> **Open Data Agent** is a 100% PostgreSQL-native Semantic NL2DSL2SQL Data Agent & Dual-Mode MCP Server (Spring Boot 3.5 + Java 21 + AgentScope 2.0 + PostgreSQL 16 / pgvector).

---

## 1. One-Shot Deploy & Connect-Your-DB Playbook

Use this section when a user asks you to deploy Open Data Agent or connect it to their PostgreSQL database.

### 1.1 3-Step Deterministic Docker Deploy (Zero JDK / Maven)

1. **Pre-flight checks**
   - Run `docker --version` and `docker compose version`. Abort and report if Docker is unavailable.
   - Verify host ports `8080` and `5432` are free (or set custom `SERVER_PORT` / `POSTGRES_PORT` in `.env`).
2. **Create `.env` (minimal config)**
   - Copy `.env.example` to `.env` (`cp .env.example .env`).
   - Ask the user for `LLM_API_KEY` (and optional `LLM_BASE_URL` / `LLM_MODEL_NAME`, default DeepSeek).
   - **Zero-LLM Semantic MCP mode**: If the user only wants Cursor / Claude Code / Cherry Studio to query via MCP with zero backend LLM cost, leave `LLM_API_KEY=` blank (`DATA_AGENT_MCP_MODE=auto` automatically boots `semantic` mode).
   - Never write real secrets or `.env` files into `src/main/resources/`.
3. **Pull pre-built image, launch & verify**
   - Run `docker compose --profile full up -d` (pulls `ghcr.io/leoyangge/open-data-agent:latest`; pass `--build` only when compiling local source changes).
   - Poll `GET http://localhost:8080/actuator/health` (timeout ~60s) until it returns `{"status":"UP"}`.
   - Report ready URLs: Web UI `http://localhost:8080`, MCP endpoint `POST http://localhost:8080/mcp` (legacy SSE: `GET http://localhost:8080/mcp/sse`).

### 1.2 3-Step Connect User's Own PostgreSQL Database

1. **Create a least-privilege read-only PG role** (run on the user's PostgreSQL DB; replace `<biz_db>`, `<schema>`, and password):

```sql
CREATE ROLE oda_biz_reader WITH LOGIN PASSWORD 'REPLACE_WITH_STRONG_PASSWORD';
GRANT CONNECT ON DATABASE <biz_db> TO oda_biz_reader;
GRANT USAGE ON SCHEMA <schema> TO oda_biz_reader;
GRANT SELECT ON ALL TABLES IN SCHEMA <schema> TO oda_biz_reader; -- covers tables, views, materialized views
ALTER DEFAULT PRIVILEGES IN SCHEMA <schema> GRANT SELECT ON TABLES TO oda_biz_reader;
REVOKE ALL ON SCHEMA data_agent FROM PUBLIC; -- only if sharing the same PG database as data_agent
REVOKE ALL ON SCHEMA data_agent FROM oda_biz_reader; -- only if sharing the same PG database as data_agent
ALTER ROLE oda_biz_reader SET default_transaction_read_only = on;
ALTER ROLE oda_biz_reader SET statement_timeout = '10s';
```

2. **Point `.env` to the user's DB & restart `app`**
   - For Docker Compose, set in `.env` (use `host.docker.internal:5432` when PostgreSQL runs on the Docker host):
     ```dotenv
     DOCKER_BIZ_DB_URL=jdbc:postgresql://host.docker.internal:5432/<biz_db>?options=-c%20search_path%3D<schema>%2Cpublic
     BIZ_DB_USERNAME=oda_biz_reader
     BIZ_DB_PASSWORD=REPLACE_WITH_STRONG_PASSWORD
     ```
   - For local Maven runs (`mvn spring-boot:run`), set `BIZ_DB_URL` instead of `DOCKER_BIZ_DB_URL`.
   - Optional (skip `demo_factory` sample data on fresh DB init): in `docker-compose.yml`, comment out `./docker/initdb:/docker-entrypoint-initdb.d:ro` and uncomment the three core script mounts (`01_schema_metadata.sql`, `02_schema_memory.sql`, `04_schema_trace.sql`).
   - Apply config: `docker compose --profile full up -d --force-recreate app` and wait for `/actuator/health` = `UP`.
3. **Auto-model & verify first query**
   - Generate a semantic draft (scans PG base tables, views, and materialized views + FKs + low-cardinality enums; optional `"includeViews": true` by default, set `false` for base tables only):
     ```bash
     curl -sS -X POST http://localhost:8080/api/v1/metadata/bootstrap \
       -H "Content-Type: application/json" \
       -d '{"datasourceCode":"default","schemaName":"<schema>","domainCode":"<domain>","includeViews":true,"sampleEnumValues":true,"enrichWithLlm":false}' \
       > bootstrap-draft.json
     ```
   - Review `bootstrap-draft.json` (for views/materialized views, verify `primaryKey`, `defaultTimeColumn`, and cross-view relations), then apply idempotently:
     ```bash
     curl -sS -X POST http://localhost:8080/api/v1/metadata/bootstrap/apply \
       -H "Content-Type: application/json" \
       -d "{\"draft\": $(cat bootstrap-draft.json), \"reindex\": true}"
     ```
   - Verify first query via `POST http://localhost:8080/api/v1/chat` (`{"sessionId":"smoke","domain":"<domain>","question":"<sample question>"}`) or MCP `POST http://localhost:8080/mcp` (`tools/list` then `tools/call`).

### 1.3 Troubleshooting (3-Line Cheat Sheet)

- **Port conflict (`8080` / `5432`)**: override `SERVER_PORT` or `POSTGRES_PORT` in `.env`, then re-run `docker compose --profile full up -d`.
- **Slow GHCR pull / China network**: set `ODA_IMAGE` to an accessible mirror registry in `.env`, or build locally via `docker compose --profile full up -d --build`.
- **Zero-LLM MCP mode**: keep `LLM_API_KEY=` blank with `DATA_AGENT_MCP_MODE=auto`; connect Cursor / Claude Code / Cherry Studio directly to `http://localhost:8080/mcp`.

---

## 2. Engineering Guardrails (For Code-Editing Agents)

All changes MUST satisfy `ArchitectureGuardsTest` (`src/test/java/io/opendataagent/arch/ArchitectureGuardsTest.java`).

1. **LLM-to-SQL Hard Boundary**: LLMs emit structured `SemanticQueryDSL` only. `@Tool` classes must never inject `SqlExecuteTool`, `JdbcTemplate`, or `DataSource`; `@Tool` methods must never accept raw SQL, `sql_params`, `EnrichedQueryDSL`, or `CompiledQueryPlan`.
2. **Immutable HITL Execution Plan**: Keep `CompiledQueryPlan` `final` with all-final fields and unmodifiable params. `PendingSqlConfirm` must bind directly to `private final CompiledQueryPlan` (no parallel SQL string field).
3. **Dual-Datasource Isolation & AST Safety**:
   - Business SQL paths (`SqlExecuteTool`, `BusinessDataSourceRouter`, `io.opendataagent.tools.*`) must explicitly qualify `@Qualifier("businessJdbcTemplate")` / `@Qualifier("businessDataSource")` — never unqualified or `metaDataSource`.
   - Dynamic multi-PG pools hard-lock `readOnly=true` and `org.postgresql.Driver` in code.
   - Every business SQL statement passes `SqlSafetyValidator` (JSqlParser AST whitelist) and JDBC `?` parameter binding; RLS `:user.<key>` stays fail-closed.
4. **PostgreSQL-Native Explicit SQL**: Mapper XML (`src/main/resources/mapper/**/*.xml`) must list explicit columns (no `SELECT *`, no `IFNULL` / `NVL` / `ROWNUM` / backticks; keep `is_deleted = false`).
5. **Idempotent Non-Destructive Migrations**: Scripts in `docker/migrations/*.sql` must use `CREATE TABLE IF NOT EXISTS` / `ADD COLUMN IF NOT EXISTS` and must never contain unprotected `DROP TABLE`, `TRUNCATE`, or `DELETE FROM`.
6. **Secret Hygiene, Zero-CDN UI & No Legacy A2A**:
   - Never place `.env*`, `application-local.*`, or literal `sk-...` API keys under `src/main/resources/`.
   - Keep `src/main/resources/static/index.html` a self-contained single file with zero Node/npm manifests (`package.json`, etc.) and zero external HTTP(S) `<script>` / `<link>` CDN tags.
   - Do not reintroduce `a2a`/`A2A` naming, `agentscope-a2a-spring-boot-starter`, or outbound remote-agent calls.
7. **Schema Change Sync**: When modifying any `data_agent.dsl_*`, `memory_*`, or `trace_execution_log` table, update `docker/initdb/`, `docker/migrations/`, Java entities, Mapper XML, and offline eval fixtures together.
8. **Mandatory Verification Commands**:
   - Fast guardrail check: `mvn -B test -Dtest=ArchitectureGuardsTest`
   - Full unit & regression suite: `mvn -B clean test`
   - Packaging anti-leak check: `mvn -B package -DskipTests`
