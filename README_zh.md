# Open Data Agent (`v0.5.0`)

[English](README.md) | **简体中文**

**Open Data Agent** 是一个开源、面向生产环境的**语义化 NL2DSL2SQL 数据查询与分析平台**，基于 **Spring Boot 3.5 + Java 21 + AgentScope 2.0 + PostgreSQL (pgvector) + Redis** 构建。

不同于直接让大语言模型拼接 SQL 字符串、容易产生表名/字段名幻觉的脆弱“原始 Text-to-SQL”提示词方案，Open Data Agent 强制通过**确定性语义层**执行查询：

> **自然语言 → 意图分类 → 混合 RRF 检索（pgvector HNSW + 词法/枚举值）→ 结构化 DSL → 服务端闭环编译（校验 → BFS JOIN 补全 → PostgreSQL 参数化 SQL 翻译 → JSqlParser AST 白名单 → PG EXPLAIN 预检）→ 不可变执行计划 HITL 审批 → 只读执行**

---

## 系统架构

```mermaid
flowchart TB
    UI["Web UI（零构建 6 标签工作台）/ REST & SSE (POST/GET /api/v1/chat) / MCP Server (POST /mcp)"] --> Auth["ApiKeyAuthFilter + UserContextResolver (header / signed / jwt)"]
    Auth --> Host["Host Agent（ReAct + 分层模型路由）/ Fast-Path"]
    Host -->|call_sql_agent| Pipeline["确定性 SemanticQueryPipeline（NL2DSL2SQL + HITL）"]
    Host -->|analyze_root_cause| RCA["RootCauseAnalysisService（一阶自身变化+结构分解归因）"]

    Pipeline --> Intent["规则 + LLM 意图分类器（中/英双语）"]
    Pipeline --> Retriever["混合 RRF 检索器（pgvector HNSW + 内存缓存词法/枚举 + 同义词）"]
    Pipeline --> DSL["DSL 生成与校验（OR 条件组 / 分组 Top-N / 跨事实表 / Offset）"]
    Pipeline --> Enricher["语义增强器（BFS 最短 JOIN + table_alias + 1:N 扇出防护 + Fail-Closed RLS）"]
    Pipeline --> Translator["PostgreSQL 原生参数化 SQL 翻译器"]
    Pipeline --> Safety["JSqlParser AST 只读与函数/Schema 白名单"]
    Safety --> Executor["隔离只读业务 PostgreSQL 数据源路由器（EXPLAIN + SELECT）"]

    Host <--> Redis["Redis（滑动 AgentState + 3 轮快照 + 跨节点 Pub/Sub 同步）"]
    Host --> PG["PostgreSQL + pgvector HNSW（data_agent: 12 张 dsl_* + 3 张 memory_*）"]
    Executor --> BizDB["只读业务 PostgreSQL 库（demo_factory / 多 PG 库路由）"]
```

---

## 为什么选择语义 DSL 而不是直接 Text-to-SQL？

| 维度 | 原始 Text-to-SQL | Open Data Agent（语义 DSL） |
|---|---|---|
| **SQL 生成** | LLM 直接编写原始 SQL | LLM 输出结构化 JSON `SemanticQueryDSL`；由 `PostgreSqlTranslator` 确定性编译原生 PG SQL |
| **PG 原生分析能力** | 仅限最小公约数 SQL | 原生支持 `FILTER (WHERE ...)`、`DATE_TRUNC`、`INTERVAL` 日历自关联、`FULL OUTER JOIN (IS NOT DISTINCT FROM)`、`GENERATE_SERIES` 补零、`EXPLAIN (FORMAT JSON)` 与 `pgvector` HNSW |
| **JOIN 正确性** | 多表关联容易出错 | 基于 `dsl_relation` 的 BFS 最短路径寻路，支持 `table_alias` 角色扮演与 `1:N` 扇出防护 |
| **SQL 注入与安全** | 字符串拼接风险高 | LLM 绝不中转 SQL；JDBC `?` 参数绑定 + JSqlParser AST 只读函数/表名/Schema 白名单 |
| **人工介入（HITL）** | 通常缺失 | 绑定不可变服务端 `CompiledQueryPlan`：低风险智能放行、高风险审跑一致，支持多节点 Redis Pub/Sub 审批同步 |
| **数据库与租户隔离** | 共用读写凭据 | 双数据源物理隔离（`metaDataSource` 读写 vs `businessDataSource` 只读）+ Fail-Closed `:user.<key>` RLS（支持 `header` / HMAC `signed` / `jwt`） |
| **建模与自进化飞轮** | 靠堆砌 Prompt 调优 | **声明式 YAML 语义模型（Model as Code）**、`information_schema` 自动冷启动建模、6 标签飞轮工作台 UI 与标准 **MCP Server** |

---

## 5 分钟快速开始

### 方式一：本地运行应用 + Docker 启动 PostgreSQL 与 Redis（推荐开发模式）

1. **启动 PostgreSQL (pgvector) 和 Redis**：

```bash
cp .env.example .env
docker compose up -d
```

该步骤会自动初始化：
- `data_agent` schema：**12 张语义元数据表**（核心 4 表 + 路由/治理 6 表 + Golden/Bad Case 飞轮 2 表，8 张向量表均已内置 pgvector HNSW 余弦索引）+ **3 张长期记忆表**（`memory_*`）
- `demo_factory` schema：**14 个月动态智能制造 MES 数据集**（基于 `CURRENT_DATE` 确定性生成约 160 条跨去年同期/上季/上月/本月/近 7 天/昨日/今日工单，开箱即支持同比、环比、趋势与双期归因分析）
- `data_agent_reader` 角色：严格的只读 PostgreSQL 用户，仅对 `demo_factory` 拥有 `SELECT` 权限（对 `data_agent.*` 零权限）

2. **配置 API Key**：

导出与 OpenAI 兼容的 LLM 和 Embedding API Key，或复制 `config/application-local.yaml.example` 到项目根目录 `config/application-local.yaml`（已 gitignore 且绝不打进 JAR）：

```bash
export LLM_API_KEY=your-llm-key
export LLM_BASE_URL=https://api.deepseek.com
export LLM_MODEL_NAME=deepseek-chat

export EMBEDDING_BASE_URL=https://api.siliconflow.cn
export EMBEDDING_API_KEY=your-embedding-key
export EMBEDDING_MODEL=BAAI/bge-m3
```

3. **启动 Open Data Agent**：

```bash
mvn spring-boot:run
# 若使用 ./config/application-local.yaml：
# mvn spring-boot:run -Dspring-boot.run.profiles=local
```

### 方式二：Docker Compose 一键全栈容器化部署

在 `.env` 中填入 `LLM_API_KEY` 与 `EMBEDDING_API_KEY`，一条命令构建并拉起 PostgreSQL + Redis + Open Data Agent 全栈服务：

```bash
cp .env.example .env
docker compose --profile full up -d --build
```

检查健康探针 `http://localhost:8080/actuator/health`，然后打开 `http://localhost:8080/index.html` 体验：
- `总产量是多少？`
- `按车间对比总产量和良品率`
- `本月比上月各车间总产量环比增长多少？`
- `最近7天为什么良品率下降了？`
- `列出已延期的生产工单明细`
- 多轮追问：`那焊装车间呢？`

---

## 声明式 YAML 语义建模（Model as Code）与多 PG 业务库路由

1. **YAML 语义模型管理**：支持像管理代码一样通过 Git 版本化管理你的指标、维度、实体、JOIN、RLS 与 Golden Cases，参考完整模板 [examples/semantic-model-manufacturing.yaml](examples/semantic-model-manufacturing.yaml)：
   - `GET /api/v1/metadata/yaml/export`：导出当前元数据为声明式 YAML
   - `POST /api/v1/metadata/yaml/validate`：基于 SnakeYAML `SafeConstructor` 安全解析并校验跨表引用完整性
   - `POST /api/v1/metadata/yaml/apply`：事务内幂等写入 `data_agent.dsl_*` 并可选自动重建 pgvector 向量索引
   - 也可直接在 Web UI 右侧抽屉的 **YAML Model**、**Bootstrap**、**Bad Cases** 标签页中完成全链路可视化治理。
2. **100% PostgreSQL 原生单库 / 多库共存路由**：
   - 控制面元数据（`data_agent.dsl_*`、`memory_*` + `pgvector` HNSW）与数据面只读业务查询均 100% 原生运行在 **PostgreSQL**；
   - 单库 PostgreSQL：保持 `DSL_DIALECT=postgresql`，配置 `BIZ_DB_URL`、`BIZ_DB_USERNAME`、`BIZ_DB_PASSWORD`；
   - 多 PG 库共存：在 `data_agent.dsl_datasource` 注册多个只读 PostgreSQL 业务库（如 MES PG 库 + ERP PG 库，支持 `${ENV_VAR}` 占位符避免明文密码），按实体的 `datasource_code` 自动路由只读连接池。

---

## 双数据源隔离与企业级安全护栏

- **`metaDataSource`（`@Primary`）**：供 MyBatis-Plus 使用的读写连接池（`data_agent.dsl_*` 与 `data_agent.memory_*`）。
- **`businessDataSource`（`businessJdbcTemplate`）**：专用于业务 SQL 执行的隔离只读连接池，强制只读角色、只读事务、超时上限与行数上限。
- **生产安全配置**：
  - 开启 `API_KEY_REQUIRED=true` 与 `DATA_AGENT_API_KEY`，使用常量时间比对保护 `/api/v1/**`、`/mcp/**` 及 RPC 入口。
  - 配置 `DATA_AGENT_USER_CONTEXT_MODE`（`header` | `signed` HMAC-SHA256 | `jwt` HS256 Bearer）与 `DATA_AGENT_USER_CONTEXT_SECRET`，防止客户端伪造 `:user.<key>` 行级权限上下文。
  - `DATA_AGENT_CARD_ENABLED` 默认关闭（`false`），按需开启 `/.well-known/agent-card.json`。

---

## 标准 MCP Server（`POST /mcp`）

Open Data Agent 内置 JSON-RPC 2.0 **Model Context Protocol (MCP)** 服务端点 `POST /mcp`（支持 `initialize`、`ping`、`tools/list`、`tools/call`），对外暴露 4 个只读安全工具，便于 Claude Desktop / Cursor / 企业 Agent 平台直接接入：
- `query_business_data`：走完整 `SemanticQueryPipeline` 确定性编译与只读执行（严格施加 RLS 与 AST 安全校验）
- `analyze_root_cause`：多维确定性异常归因分析
- `list_metrics`：查询已治理指标口径清单
- `list_metadata`：查询业务实体、维度与命名过滤规则

---

## API 概览

| 接口路径 | 方法 | 说明 |
|---|---|---|
| `/api/v1/chat` | `POST` / `GET` (SSE) | 流式查询，直出 `[QUERY_RESULT_JSON]` 与 HITL SQL 审批事件 |
| `/api/v1/chat/confirm` | `POST` (JSON) | 批准或拒绝待确认的 HITL SQL 执行（支持多节点 Redis Pub/Sub 协同） |
| `/mcp` | `POST` (JSON-RPC 2.0) | 标准 MCP Server（`initialize` / `ping` / `tools/list` / `tools/call`） |
| `/api/v1/traces` | `GET` (JSON) | 获取最近的执行链路列表（按 `traceId` 独立保留每轮记录） |
| `/api/v1/traces/{id}` | `GET` (JSON) | 按 `traceId` 精确查询或按 `sessionId` 查询最新执行链路 |
| `/api/v1/memory/session/{sessionId}` | `GET` / `DELETE` | 查看或重置 Redis 状态、3 轮快照栈、PG 对话轮次及摘要 |
| `/api/v1/memory/user/{userId}` | `GET` / `DELETE` | 查看或重置用户长期画像与历史会话摘要 |
| `/api/v1/metadata/overview` | `GET` (JSON) | 查看已加载语义元数据概览及动态推荐问句（支持 `?domain=`） |
| `/api/v1/metadata/datasources` | `GET` / `POST /reload` | 查看只读 PostgreSQL 多业务数据源（密码脱敏）或热重载连接池缓存 |
| `/api/v1/metadata/reindex` | `POST` (JSON) | 增量补全或全量重建 pgvector 元数据向量（`?force=true`） |
| `/api/v1/metadata/yaml/export` | `GET` (`text/yaml`) | 导出声明式 YAML 语义模型（支持 `?domain=`） |
| `/api/v1/metadata/yaml/validate` | `POST` (JSON) | 安全解析并校验声明式 YAML 语法与引用完整性 |
| `/api/v1/metadata/yaml/apply` | `POST` (JSON) | 幂等应用 YAML 语义模型至 `data_agent.dsl_*`（可选 `reindex`） |
| `/api/v1/metadata/golden-cases` | `GET` / `POST` | 查看或新增校验通过的标准 Golden Case（动态 Few-Shot 库） |
| `/api/v1/metadata/bad-cases` | `GET` / `POST /feedback` | 查看待审 Bad Case 或提交用户点踩反馈 |
| `/api/v1/metadata/bad-cases/{id}/promote` | `POST` (JSON) | 人工修正 DSL 并校验通过后晋升为 Golden Case |
| `/api/v1/metadata/bootstrap` | `POST` / `POST /apply` | 扫描业务库结构生成并幂等写入语义元数据草案 |
| `/actuator/health` | `GET` (JSON) | Spring Boot Actuator 容器健康检查端点 |
| `/.well-known/agent-card.json` | `GET` (JSON) | 可选 Agent Card 描述端点（需 `DATA_AGENT_CARD_ENABLED=true`） |

---

## 评测基准与自动化测试

详见 [docs/benchmark.md](docs/benchmark.md) 与 [docs/dsl-schema-reference.md](docs/dsl-schema-reference.md)：

```bash
# 架构与静态安全守卫
mvn -B test -Dtest=ArchitectureGuardsTest

# 全量单测、基线回归与多领域 Benchmark
mvn -B clean test

# 多领域 PostgreSQL NL2DSL2SQL 评测基准（智能制造 + 电商订单）
mvn -B test -Dtest=Nl2Dsl2SqlBenchmarkRunnerTest

# 真实 PostgreSQL 16 + pgvector Testcontainers 集成测试（无 Docker 时自动跳过）
mvn -B test -Dtest=PostgresIntegrationTest
```

---

## 路线图

- **v0.1.0**：行业无关语义引擎、双数据源只读隔离、智能制造示例库、可选 Rerank / HITL 开关、统一的 Redis + PG 记忆体系。
- **v0.2.0**：PostgreSQL 原生语义引擎 + `dsl_datasource` 多库路由、`DATE_TRUNC` 趋势、指标 `filter_expression`（`FILTER (WHERE ...)`）、`dsl_filter`（`SYSTEM` / `NAMED` / `:user.<key>` RLS）、Golden/Bad Case 飞轮、3 轮快照栈与离线 Base Case 回归套件。
- **v0.3.0**：确定性相对时间 `timeRange` + CTE/窗口函数同环比与占比（`MOM`/`YOY`/`SHARE`）、`information_schema` 自动冷启动建模、PG `EXPLAIN` 智能 HITL + 模糊问数主动澄清、结构化 SSE 卡片与离线 SVG 图表、`analyze_root_cause` 多维归因。
- **v0.4.0**：确定性服务端编译管线（`SemanticQueryPipeline` + 不可变 `CompiledQueryPlan`）、JSqlParser AST 只读白名单（`SqlSafetyValidator`）与 `ArchitectureGuardsTest` 守卫、日历间隔自关联同环比与首期预扩、精确一阶归因分解（`polarity` + 自身/结构变化）与混合 RRF 检索。
- **v0.5.0（当前版本）**：
  - **100% PostgreSQL 原生深度能力与高级语义 DSL**：新增嵌套 `OR`/`AND` 条件组、`offset` 分页、分组 Top-N 窗口排名（`windowRank`）、基于 `GENERATE_SERIES` 的缺失时间桶补零（`fillMissingBuckets`）及跨事实表多实体合并查询（`drillAcross`），修复 `table_alias` 角色扮演与 `MetadataBootstrapService` 非 `public` schema 表名对齐；
  - **声明式 YAML 语义建模（Model as Code）**：支持 YAML 导出、SafeConstructor 校验与幂等入库，提供制造业完整 YAML 模板；
  - **企业级安全与生态**：内置标准 **MCP Server**（`POST /mcp`）、可插拔身份验证（`header` / `signed` / `jwt`）、常量时间 API Key 鉴权、分布式 Redis Pub/Sub 跨节点审批与缓存同步；
  - **开箱即用与可复现评测**：8 张向量表与摘要表内置 pgvector HNSW 索引、14 个月动态 Demo 数据、多阶段非 root `Dockerfile` + `--profile full` 一键全栈部署、6 标签飞轮工作台 UI、Testcontainers 真实 PG 集成测试与多领域可复现 Benchmark。

## 参与贡献与安全反馈

- 参与开发与提 PR 请参考 [CONTRIBUTING.md](CONTRIBUTING.md)。
- 安全漏洞私密上报请参考 [SECURITY.md](SECURITY.md)。
- 完整版本变更记录请参考 [CHANGELOG.md](CHANGELOG.md)。

## 开源协议

Apache License 2.0 — 详见 [LICENSE](LICENSE)。
