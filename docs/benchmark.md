# Open Data Agent — Reproducible PostgreSQL NL2DSL2SQL Benchmark Guide

Open Data Agent ships with a **deterministic, zero-LLM-cost offline benchmark & regression harness** so contributors and enterprises can measure PostgreSQL compiler accuracy, JSqlParser AST security compliance, and latency on every commit without external API flakiness.

---

## 1. Test Suites Overview

| Suite | Class | Dataset | Scope |
|---|---|---|---|
| **Canonical Smart Manufacturing Compiler Regression** | `BaseCaseRegressionSuiteTest` | `src/test/resources/eval/base_cases_manufacturing.json` | 30 canonical smart-manufacturing PostgreSQL compiler regression cases (OEE / Availability / Plan Achievement, Equipment Downtime & MTTR, Defect Pareto SHARE, `HOUR` + `LAST_24_HOURS` + `GENERATE_SERIES` zero-fill, cross-fact `drillAcross`, 3-hop RLS, 1:N fan-out guard, validation rejections) |
| **Multi-Domain Compiler Benchmark** | `Nl2Dsl2SqlBenchmarkRunnerTest` | `src/test/resources/eval/benchmark_multi_domain.json` | 24 multi-domain (**Smart Manufacturing + E-Commerce Orders**) deterministic compiler cases across 11 analytical categories validated by `SqlSafetyValidator` |
| **Live End-to-End NL2DSL2SQL Eval (Opt-in)** | `ManufacturingLiveE2eEvalTest` | `examples/semantic-model-manufacturing.yaml` + `base_cases_manufacturing.json` | Real LLM end-to-end evaluation (`NL -> Intent -> Retrieval -> Live LLM DSL + Retry -> Validator -> Enricher -> PostgreSqlTranslator -> AST Safety`) measuring intent accuracy, E2E compile pass rate, and live latency |
| **Real PostgreSQL Integration** | `PostgresIntegrationTest` | `docker/initdb/01..03*.sql` + `v0.5.0` & `v0.6.0` upgrades | Testcontainers (`pgvector/pgvector:pg16`) verifying all 9 HNSW indexes, 14-month MES/QMS/EAM dataset (`work_orders`, `downtime_events`, `defect_records`, live OEE), `data_agent_reader` isolation, and real `EXPLAIN (FORMAT JSON)` |

---

## 2. Benchmark Categories (`benchmark_multi_domain.json`)

The multi-domain benchmark spans two distinct business domains — **Smart Manufacturing (`manufacturing`)** and **E-Commerce Orders (`ecommerce`)** — and evaluates every major PostgreSQL analytical query category:

1. **Single Metric Aggregation** (`SINGLE_METRIC`): atomic & ratio KPIs (`total_output`, `gmv`)
2. **Multi-Dimension Comparison** (`MULTI_DIM_COMPARE`): multi-hop BFS JOINs (`work_order -> production_line -> workshop`, `ec_order -> customer -> region`)
3. **Filtered Metric Aggregation** (`FILTERED_METRIC`): metric-level `filter_expression` compiled to PostgreSQL native `FILTER (WHERE ...)`
4. **Time-Series Trends** (`TIME_TREND`): `DAY` / `MONTH` buckets (`DATE_TRUNC`) and `default_time_column` fallback
5. **Period-over-Period Comparisons** (`MOM_YOY`): calendar-interval `MOM` and `YOY` with pre-expanded windows and scalar `FULL OUTER JOIN (IS NOT DISTINCT FROM)`
6. **Composition / Share** (`SHARE`): window-based percentage share (`SUM(...) OVER ()`)
7. **Detail Listing & Pagination** (`DETAIL_PAGINATION`): `DETAIL_QUERY` with `LIKE` filtering, named filter rules, `LIMIT` + `OFFSET`
8. **Nested Logical Filters** (`OR_FILTER`): nested `OR` / `AND` filter groups with ordered JDBC `?` parameter binding
9. **Grouped Top-N Ranking** (`GROUPED_TOP_N`): `windowRank` (`ROW_NUMBER` / `DENSE_RANK` `OVER (PARTITION BY ... ORDER BY ...)`)
10. **Row-Level Security** (`RLS`): fail-closed rejection on missing `:user.<key>` and parameterized `?` binding when context is present
11. **Fan-out & Governance Guards** (`FANOUT_GUARD`): blocking 1:N metric fan-out inflation

---

## 3. Running the Benchmarks

```bash
# Run the multi-domain PostgreSQL benchmark and print the summary report
mvn -B test -Dtest=Nl2Dsl2SqlBenchmarkRunnerTest

# Run the 30-case smart manufacturing compiler regression suite (0 LLM cost)
mvn -B test -Dtest=BaseCaseRegressionSuiteTest

# Run live LLM end-to-end NL2DSL2SQL evaluation (measures Intent + Retrieval + LLM DSL + PG Compile + AST)
RUN_LIVE_E2E_EVAL=true LLM_API_KEY=your-key LLM_BASE_URL=https://api.deepseek.com LLM_MODEL_NAME=deepseek-chat \
  mvn -B test -Dtest=ManufacturingLiveE2eEvalTest

# Run real PostgreSQL + pgvector Testcontainers integration tests (requires Docker)
mvn -B test -Dtest=PostgresIntegrationTest

# Run everything including ArchitectureGuardsTest & StandaloneZeroDepTest
mvn -B clean test
```

---

## 4. Reported Metrics

`Nl2Dsl2SqlBenchmarkRunnerTest` executes every benchmark case through the full deterministic PostgreSQL compiler pipeline:

```text
SemanticQueryDSL -> SemanticDslValidator -> SemanticDslEnricher -> PostgreSqlTranslator -> SqlSafetyValidator (JSqlParser AST)
```

At completion it prints a structured console report containing:
- **Total / Passed Cases & Exact Compilation Pass Rate (%)**
- **PostgreSQL SQL Generation & AST Safety Validation Pass Rate (%)**
- **Per-Domain Breakdown** (`manufacturing`, `ecommerce`)
- **Per-Category Breakdown** (all 11 categories)
- **Average & P95 Deterministic Compile Latency (ms)**

---

## 5. Adding New Benchmark Cases

1. Add a JSON case object to `src/test/resources/eval/benchmark_multi_domain.json` with:
   - `id`, `domain`, `category`, `name`, `question`, `intent`, `expectValid`, `dsl`
   - Optional `enableRls`, `userContext`, `expectEnrichErrorContains`, `expectedValidationErrorContains`
   - `expectedPgContains` and `expectedParams`
2. Re-run `mvn -B test -Dtest=Nl2Dsl2SqlBenchmarkRunnerTest` to verify 100% pass rate and inspect updated latency stats.
