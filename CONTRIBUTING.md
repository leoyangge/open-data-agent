# Contributing to Open Data Agent

Thank you for your interest in contributing to **Open Data Agent**! We welcome bug reports, documentation improvements, semantic model templates, PostgreSQL compiler optimizations, benchmark cases, and feature pull requests.

## Prerequisites

- **JDK 21** (Eclipse Temurin 21 recommended)
- **Apache Maven 3.9+**
- **Docker & Docker Compose** (for PostgreSQL 16 + pgvector, optional Redis 7 for multi-node mode, and Testcontainers integration tests)

## Local Development Setup

1. Clone the repository and start PostgreSQL 16 (pgvector) — standalone mode runs zero-Redis by default:

```bash
cp .env.example .env
docker compose up -d
# Optional Redis for multi-node cluster testing:
# docker compose --profile redis up -d
```

2. Place local LLM / Embedding credentials in `./config/application-local.yaml` (copied from `config/application-local.yaml.example`, gitignored and never packaged into JARs). `spring.profiles.default=local` auto-loads it on startup; leave `LLM_API_KEY` blank to boot in Zero-LLM Semantic MCP mode:

```bash
cp config/application-local.yaml.example config/application-local.yaml
mvn spring-boot:run
```

> **Never** place `application-local.*`, `.env*`, or literal `sk-...` API keys inside `src/main/resources/`. Maven, CI, and `ArchitectureGuardsTest` enforce this boundary.

## Architectural Guardrails (Enforced Automatically)

All pull requests must pass `mvn -B clean test`, which executes `ArchitectureGuardsTest`:

1. **LLM-to-SQL Hard Boundary**: LLMs must only output structured `SemanticQueryDSL` or natural-language / domain parameters. Never accept raw SQL, `EnrichedQueryDSL`, or `CompiledQueryPlan` in `@Tool` methods, and never inject `SqlExecuteTool` / `JdbcTemplate` / `DataSource` into `@Tool` classes.
2. **Immutable HITL Plan**: `PendingSqlConfirm` must bind directly to `private final CompiledQueryPlan` (TOCTOU-free "execute what was approved").
3. **Dual-Datasource Isolation**: Business query execution (`SqlExecuteTool`, `BusinessDataSourceRouter`, `tools/`) must explicitly qualify `@Qualifier("businessJdbcTemplate")` / `@Qualifier("businessDataSource")` and never fall back to `@Primary` read-write `metaDataSource`.
4. **AST Safety & Parameter Binding**: All business SQL must pass `SqlSafetyValidator` (JSqlParser AST read-only whitelist). User filter values and `:user.<key>` RLS parameters must always use JDBC `?` binding.
5. **Explicit PostgreSQL Mapper XML**: New persistence queries must live in `src/main/resources/mapper/**/*.xml` with explicit column lists (no `SELECT *`, no MySQL/Oracle syntax, `is_deleted = false`).
6. **Idempotent Migrations**: Scripts in `docker/migrations/` must use `CREATE TABLE IF NOT EXISTS`, `ADD COLUMN IF NOT EXISTS`, `CREATE INDEX IF NOT EXISTS`, and must never contain unprotected `DROP TABLE`, `TRUNCATE`, or `DELETE FROM`.
7. **Zero-Build Web UI**: `src/main/resources/static/index.html` must remain a self-contained single-file HTML/CSS/JS frontend with no Node/npm bundler or external HTTP(S) CDN tags.

## Running Tests & Benchmarks

```bash
# Architecture & static guardrails
mvn -B test -Dtest=ArchitectureGuardsTest

# Full unit test suite + offline regression & multi-domain benchmark
mvn -B clean test

# Multi-domain NL2DSL2SQL benchmark report only
mvn -B test -Dtest=Nl2Dsl2SqlBenchmarkRunnerTest

# Real PostgreSQL + pgvector Testcontainers integration test (requires Docker)
mvn -B test -Dtest=PostgresIntegrationTest

# Package verification (ensures no secret leakage into JAR)
mvn -B package -DskipTests
```

## Schema Changes Checklist

If your change modifies any `data_agent.dsl_*`, `data_agent.memory_*`, or `data_agent.trace_execution_log` table, update all 5 places together:

1. `docker/initdb/` initialization SQL
2. `docker/migrations/` idempotent upgrade SQL
3. `src/main/java/io/opendataagent/model/entity/` entity classes
4. `src/main/resources/mapper/**/*.xml` explicit PostgreSQL statements
5. Offline evaluation fixtures (`BaseCaseRegressionSuiteTest` / `Nl2Dsl2SqlBenchmarkRunnerTest`) if semantic metadata fields changed

## Submitting a Pull Request

- Keep PRs focused and minimal in scope.
- Include unit or integration tests covering new behavior and edge cases.
- Ensure `mvn -B clean test` passes before requesting review.
- Fill out `.github/PULL_REQUEST_TEMPLATE.md` clearly with motivation, verification commands, and any configuration or migration notes.
