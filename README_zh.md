# Open Data Agent

[English](README.md) | **简体中文**

**Open Data Agent** 是一个开源、**100% PostgreSQL 原生**的**智能制造语义化 NL2DSL2SQL 数据查询与分析 Agent & 双模式 MCP Server**，基于 **Spring Boot 3.5 + Java 21 + AgentScope 2.0 + PostgreSQL 16 (pgvector)** 构建。支持**最小依赖极简启动（仅需 1 个 PostgreSQL + 1 个 LLM API Key；在零 LLM 语义 MCP 模式下甚至只需 1 个 PostgreSQL，无 Redis、无 Embedding 开箱即用）**，并可按需开启 Redis 集群同步与 pgvector HNSW 混合语义检索。

不同于直接让大语言模型拼接 SQL 字符串、容易产生表名/字段名幻觉的脆弱“原始 Text-to-SQL”提示词方案，Open Data Agent 强制通过**确定性语义层**执行查询：

> **自然语言 → 意图分类 → 零 Embedding 词法/同义词/枚举检索 或 pgvector HNSW 混合 RRF 检索 → 结构化 DSL → 服务端闭环编译（校验 → BFS JOIN 补全 → PostgreSQL 参数化 SQL 翻译 → JSqlParser AST 白名单 → PG EXPLAIN 预检）→ 不可变执行计划 HITL 审批 → 只读执行**

---

## 实机交互演示（Web Studio）

![Open Data Agent 实机演示](docs/assets/demo-studio-walkthrough.gif)
*零构建浅/深双主题 Studio：实时 `[STEP_PROGRESS]` 执行进度流、离线 SVG 图表与指标口径透明卡片、流式业务结论解读、以及统一落库的 Chat/MCP 执行轨迹抽屉。*

---

## 60 秒一键启动（免装 JDK / Maven）

单机体验与中小工厂部署**无需 Redis、无需 Embedding Key**，即可完整运行多轮追问、HITL 审批、异常归因、YAML 建模与双模式 MCP Server。

### 方式一：60 秒零编译 Docker 启动（推荐）

直接拉取官方多架构（`linux/amd64`、`linux/arm64`）预构建镜像 `ghcr.io/leoyangge/open-data-agent:latest` 与 PostgreSQL 16（`pgvector`）：

```bash
git clone https://github.com/leoyangge/open-data-agent.git && cd open-data-agent
cp .env.example .env
# 编辑 .env 填入 LLM_API_KEY（零 LLM 语义 MCP 模式可留空！）
docker compose --profile full up -d
# 本地改源码调试时再追加 --build：
# docker compose --profile full up -d --build
```

检查健康探针 `http://localhost:8080/actuator/health`，然后直接打开 **`http://localhost:8080`** 体验：
- `按车间对比OEE、时间开动率和计划达成率`
- `哪台设备的非计划停机时长最长？`
- `按故障分类统计停机次数和平均修复时间MTTR`
- `按不良分类统计质检不良数及占比`
- `按小时查看最近24小时设备停机时长趋势`
- `最近7天为什么良品率下降了？`
- 多轮追问：`那焊装车间呢？`

> **想直连你自己的 PostgreSQL 库、跳过演示数据？** 按 `docker-compose.yml` 中的注释切换 3 行核心 initdb 挂载，并在 `.env` 中设置 `DOCKER_BIZ_DB_URL` / `BIZ_DB_USERNAME` / `BIZ_DB_PASSWORD`，详见 [《10 分钟接入你自己的 PostgreSQL 业务库》](docs/quickstart-your-db.md)。

### 方式二：用 AI Agent 一句话部署（Claude Code / Cursor / Codex / OpenClaw）

直接把下面这句话发给你的 AI Agent，它会按仓库根目录 [AGENTS.md](AGENTS.md) 确定性完成部署与建连引导：

```text
请克隆 https://github.com/leoyangge/open-data-agent 并严格按 AGENTS.md 使用 Docker Compose 完成部署（填入我的 LLM_API_KEY，零 LLM MCP 模式可留空），确认 /actuator/health 返回 UP 后引导我只读接入我的 PostgreSQL 业务库。
```

---

## 系统架构与安全闭环

![确定性 NL2DSL2SQL 安全闭环讲解](docs/assets/architecture-nl2dsl2sql.gif)
*分步展示 LLM-to-SQL 硬边界、BFS 最短路径 JOIN 与 1:N 防扇出、JSqlParser AST 白名单、PG EXPLAIN 预检与 `trace_execution_log` 持久化落表。*

<details>
<summary>展开完整系统拓扑图（Mermaid）</summary>

```mermaid
flowchart TB
    UI["Web UI（零构建双主题界面：极简对话 + 执行轨迹 + 7 标签工作台）/ REST & SSE (POST/GET /api/v1/chat) / MCP Server (POST /mcp)"] --> Auth["ApiKeyAuthFilter + UserContextResolver (header / signed / jwt)"]
    Auth --> Host["Host Agent（ReAct + 分层模型路由）/ 直通 Fast-Path（实时步骤流 + 流式解读）"]
    Host -->|call_sql_agent| Pipeline["确定性 SemanticQueryPipeline（NL2DSL2SQL + HITL）"]
    Host -->|analyze_root_cause| RCA["RootCauseAnalysisService（一阶自身变化+结构分解归因）"]

    Pipeline --> Intent["规则 + LLM 意图分类器（中/英双语）"]
    Pipeline --> Retriever["混合 RRF 检索器（pgvector HNSW + 内存缓存词法/枚举 + 同义词）"]
    Pipeline --> DSL["DSL 生成与校验（OR 条件组 / 分组 Top-N / 跨事实表 / Offset）"]
    Pipeline --> Enricher["语义增强器（BFS 最短 JOIN + table_alias + 1:N 扇出防护 + Fail-Closed RLS）"]
    Pipeline --> Translator["PostgreSQL 原生参数化 SQL 翻译器"]
    Pipeline --> Safety["JSqlParser AST 只读与函数/Schema 白名单"]
    Safety --> Executor["隔离只读业务 PostgreSQL 数据源路由器（EXPLAIN + SELECT）"]

    Host <--> Store["短期会话存储（默认零 Redis 进程内内存 | 可选 Redis + 跨节点 Pub/Sub）"]
    Host --> PG["PostgreSQL 16 + pgvector HNSW（data_agent: 12 张 dsl_* + 3 张 memory_* + trace_execution_log）"]
    Executor --> BizDB["只读业务 PostgreSQL 库（demo_factory 智能制造 6 表 MES/QMS/EAM / 多 PG 路由）"]
```

</details>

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
| **响应速度与流式体验** | 多轮 ReAct 盲等往返 | 单问直通 Fast-Path（命中 Golden Case / DSL 缓存 0 次 DSL LLM 调用），实时 `[STEP_PROGRESS]` 进度流 + 图表落地 + 逐字流式业务解读 |
| **建模与自进化飞轮** | 靠堆砌 Prompt 调优 | **声明式 YAML 语义模型（Model as Code）**、`information_schema` 自动冷启动建模、极简浅/深双主题 UI（7 标签工作台收纳治理与设置）与标准 **MCP Server** |

---

## 本地开发启动（本地运行应用 + Docker 启动 PostgreSQL）

如果需要在本地调试 Java 源码（零编译容器部署请直接看上方 **60 秒一键启动**）：

1. **启动 PostgreSQL 16 (pgvector)**：

```bash
cp .env.example .env
docker compose up -d
# 如需多节点集群模式再额外拉起 Redis：
# docker compose --profile redis up -d
```

该步骤会自动初始化：
- `data_agent` schema（**核心必需**）：**12 张语义元数据表**（8 张向量表均已内置 pgvector HNSW 余弦索引）+ **3 张长期记忆表**（`memory_*`）+ **1 张执行追踪审计表**（`trace_execution_log`，统一记录 Chat 与 MCP 链路、DSL、SQL、成本与行数）
- `demo_factory` schema（**可选样板间数据集**）：**智能制造 MES/QMS/EAM 6 表参考数据集**（`workshops`、`production_lines`、`equipments`、14 个月动态 `work_orders` + 设备停机故障事件 `downtime_events` + 质量不良原因 `defect_records`），内置 17 个制造核心 KPI（**OEE、时间开动率、性能开动率、计划达成率、良品率、不良率、设备停机时长、MTTR、不良原因柏拉图**）
- `data_agent_reader` 角色：严格的只读 PostgreSQL 用户，仅对 `demo_factory` 拥有 `SELECT` 权限（对 `data_agent.*` 零权限）

> **不用 Docker、直接连本地或远端原生 PostgreSQL 16（含 `pgvector`）？** 新建数据库 `open_data_agent` 后依次执行 `docker/initdb/01_schema_metadata.sql`、`02_schema_memory.sql` 与 `04_schema_trace.sql`；想先体验 6 表智能制造样板间再执行 `03_demo_manufacturing.sql`（若直接对接你自己的 PG 业务库，跳过 `03` 即可，详见 [《10 分钟接入你自己的 PostgreSQL 业务库》](docs/quickstart-your-db.md)）。

2. **配置 LLM API Key**（Embedding 默认 `auto` 静默关闭，零报错零阻塞）：

推荐将 `config/application-local.yaml.example` 原地复制为项目根目录的 `./config/application-local.yaml`（已 gitignore 且绝不打进 JAR，**切勿**放进 `src/main/resources/`），或直接导出环境变量：

```bash
export LLM_API_KEY=your-llm-key
export LLM_BASE_URL=https://api.deepseek.com
export LLM_MODEL_NAME=deepseek-chat

# 可选：元数据规模达到数百指标时再开启 pgvector HNSW 向量混合检索
# export EMBEDDING_BASE_URL=https://api.siliconflow.cn
# export EMBEDDING_API_KEY=your-embedding-key
# export EMBEDDING_MODEL=BAAI/bge-m3

# 可选：关闭 Fast-Path 流式结论解读，切为 0-LLM 极速确定性总结（默认 true）
# export DATA_AGENT_FAST_PATH_LLM_SUMMARY=false
```

3. **启动 Open Data Agent**：

项目已设置 `spring.profiles.default: local`，无论是命令行还是在 IDEA / OpenIDEA 中直接点 **Run / Debug**，都会自动加载根目录的 `./config/application-local.yaml`（生产部署显式传 `-Dspring.profiles.active=prod` 即可跳过 `local`）：

```bash
mvn spring-boot:run
```

---

## 声明式 YAML 语义建模（Model as Code）与多 PG 业务库路由

1. **YAML 语义模型管理**：支持像管理代码一样通过 Git 版本化管理你的指标、维度、实体、JOIN、RLS 与 Golden Cases，参考完整模板 [examples/semantic-model-manufacturing.yaml](examples/semantic-model-manufacturing.yaml)：
   - `GET /api/v1/metadata/yaml/export`：导出当前元数据为声明式 YAML
   - `POST /api/v1/metadata/yaml/validate`：基于 SnakeYAML `SafeConstructor` 安全解析并校验跨表引用完整性
   - `POST /api/v1/metadata/yaml/apply`：事务内幂等写入 `data_agent.dsl_*` 并可选自动重建 pgvector 向量索引
   - 也可直接在 Web UI 右上角 **工作台** 抽屉的 **YAML 模型**、**自动建模**、**案例治理**、**设置** 标签页中完成全链路可视化治理。
2. **100% PostgreSQL 原生单库 / 多库共存路由**：
   - **100% PostgreSQL 原生定位**：控制面元数据与数据面只读业务查询均仅支持 **PostgreSQL**（代码级硬锁 `org.postgresql.Driver` 与 `readOnly=true`）。如工厂现有异构 ERP/MES（SQL Server / Oracle / MySQL），建议通过外部 ETL / CDC / `postgres_fdw` 汇聚至只读 PG 分析库接入。
   - 单库 PostgreSQL：保持 `DSL_DIALECT=postgresql`，配置 `BIZ_DB_URL`、`BIZ_DB_USERNAME`、`BIZ_DB_PASSWORD`；
   - 多 PG 库共存：在 `data_agent.dsl_datasource` 注册多个只读 PostgreSQL 业务库（如 MES PG 库 + ERP PG 库，支持 `${ENV_VAR}` 占位符避免明文密码），按实体的 `datasource_code` 自动路由只读连接池。

---

## 双数据源隔离与企业级安全护栏

- **`metaDataSource`（`@Primary`）**：供 MyBatis-Plus 使用的读写连接池（`data_agent.dsl_*` 与 `data_agent.memory_*`）。
- **`businessDataSource`（`businessJdbcTemplate`）**：专用于业务 SQL 执行的隔离只读连接池，强制只读角色、只读事务、超时上限与行数上限。
- **生产安全配置**：
  - 开启 `API_KEY_REQUIRED=true` 与 `DATA_AGENT_API_KEY`，使用常量时间比对保护 `/api/v1/**` 与 `/mcp/**`。
  - 配置 `DATA_AGENT_USER_CONTEXT_MODE`（`header` | `signed` HMAC-SHA256 | `jwt` HS256 Bearer）与 `DATA_AGENT_USER_CONTEXT_SECRET`，防止客户端伪造 `:user.<key>` 行级权限上下文。
  - 动态多 PG 业务库（`dsl_datasource`）在代码层硬锁 `readOnly=true` 与 `org.postgresql.Driver`，彻底杜绝写权限绕过。

---

## 标准双模式 MCP Server（`POST /mcp` & 兼容 SSE `GET /mcp/sse`）

![双模式 MCP Server 工作原理讲解](docs/assets/mcp-dual-mode.gif)
*`data-agent.mcp.mode=auto` 按需精准暴露 4 个正交只读工具：有 `LLM_API_KEY` 走 `managed` 托管模式（适合企业 Dify / IM 机器人）；无 `LLM_API_KEY` 自动切 `semantic` 零 LLM 语义层模式（适合 Cursor / Claude Code / Cherry Studio）。*

Open Data Agent 内置遵循规范的 JSON-RPC 2.0 **Model Context Protocol (MCP)** 服务端，同时支持 **Streamable HTTP (`2025-03-26` / `2025-06-18` / `2024-11-05`)** 与 **Legacy HTTP+SSE（`GET /mcp/sse` + `POST /mcp/messages`）**、只读 **MCP Resources**（`oda://dsl-schema`、`oda://metrics`）、`dryRun` 仅编译预演、结构化证据链输出（`compiledSql`、`metricDefinitions`、`explainCost`、`traceId`）以及 **PG 持久化 Trace 落表**（`data_agent.trace_execution_log`）。

为避免大模型面对过多重叠工具产生选错问题，`data-agent.mcp.mode`（默认 `auto`）在任意单模式下仅精准暴露 **4 个正交只读工具**（严禁原始 SQL）：
- **`managed` 托管模式**（配置 `LLM_API_KEY` 时自动启用，适合公司内部 Dify / IM 机器人 / 业务 Agent）：`query_business_data`、`analyze_root_cause`、`list_metrics`、`list_metadata`
- **`semantic` 零 LLM 语义层模式**（未配 `LLM_API_KEY` 时自动启用，适合 Cursor / Claude Code / Claude Desktop / Cherry Studio 强宿主）：`search_semantic_context`、`execute_semantic_dsl`、`list_metrics`、`analyze_root_cause` — **不填任何 LLM API Key 即可启动接入！**
- **`full` 全量模式**（按需显式开启）：暴露全部 6 个只读工具。

完整接入配置（Cursor / Claude Code / Claude Desktop / Cherry Studio / Dify / `curl` 冒烟）与 Trace 审计查询见 [docs/mcp-guide.md](docs/mcp-guide.md)；接入自有业务库步骤见 [docs/quickstart-your-db.md](docs/quickstart-your-db.md)。

---

## API 概览

| 接口路径 | 方法 | 说明 |
|---|---|---|
| `/api/v1/chat` | `POST` / `GET` (SSE) | 流式查询，实时推送 `[STEP_PROGRESS]` 步骤进度、`[QUERY_RESULT_JSON]` 卡片、HITL 审批与流式业务解读 |
| `/api/v1/chat/confirm` | `POST` (JSON) | 批准或拒绝待确认的 HITL SQL 执行（支持多节点 Redis Pub/Sub 协同） |
| `/mcp` | `POST` (Streamable HTTP) | 标准双模式 MCP Server（`2025-03-26`：`initialize` / `ping` / `tools/*` / `resources/*` / `202` 通知） |
| `/mcp/sse` & `/mcp/messages` | `GET` (SSE) / `POST` | 兼容 Legacy HTTP+SSE 传输协议（适配旧版 Dify / LangChain / Cherry Studio 客户端） |
| `/api/v1/traces` | `GET` (JSON) | 获取统一执行链路列表（内存 + PG `trace_execution_log` 合并，支持 `?channel=&status=&domain=&limit=`） |
| `/api/v1/traces/{id}` | `GET` (JSON) | 按 `traceId` 精确查询或按 `sessionId` 查询最新链路（支持重启/淘汰后从 PG 自动回查） |
| `/api/v1/memory/session/{sessionId}` | `GET` / `DELETE` | 查看或重置短期会话状态（默认进程内内存 / 可选 Redis）、3 轮快照栈、PG 对话轮次及摘要 |
| `/api/v1/memory/user/{userId}` | `GET` / `DELETE` | 查看或重置用户长期画像与历史会话摘要 |
| `/api/v1/metadata/overview` | `GET` (JSON) | 查看已加载语义元数据概览及动态推荐问句（支持 `?domain=`） |
| `/api/v1/metadata/datasources` | `GET` / `POST /reload` | 查看只读 PostgreSQL 多业务数据源（密码脱敏）或热重载连接池缓存 |
| `/api/v1/metadata/reindex` | `POST` (JSON) | 增量补全或全量重建 pgvector 元数据向量（`?force=true`） |
| `/api/v1/metadata/yaml/export` | `GET` (`text/yaml`) | 导出声明式 YAML 语义模型（支持 `?domain=`） |
| `/api/v1/metadata/yaml/validate` | `POST` (JSON) | 安全解析并校验声明式 YAML 语法与引用完整性 |
| `/api/v1/metadata/yaml/apply` | `POST` (JSON) | 幂等应用 YAML 语义模型至 `data_agent.dsl_*`（可选 `reindex`） |
| `/api/v1/metadata/golden-cases` | `GET` / `POST` | 查看或新增校验通过的标准 Golden Case（未填描述时默认使用问题字段，自动初始化审计字段） |
| `/api/v1/metadata/bad-cases` | `GET` / `POST /feedback` | 查看待审 Bad Case 或提交用户反馈 |
| `/api/v1/metadata/bad-cases/{id}/promote` | `POST` (JSON) | 人工修正 DSL 并校验通过后晋升为 Golden Case（`POST /dismiss` 可忽略关闭） |
| `/api/v1/metadata/bootstrap` | `POST` / `POST /apply` | 扫描 PG 基表、视图与物化视图结构，生成并幂等写入语义元数据草案 |
| `/actuator/health` | `GET` (JSON) | Spring Boot Actuator 容器健康检查端点 |

---

## 评测基准与自动化测试

详见 [docs/benchmark.md](docs/benchmark.md) 与 [docs/dsl-schema-reference.md](docs/dsl-schema-reference.md)：

```bash
# 架构与静态安全守卫
mvn -B test -Dtest=ArchitectureGuardsTest

# 全量单测、30 条智能制造编译器回归与多领域 Benchmark
mvn -B clean test

# 可选：真实 LLM 端到端智能制造 NL2DSL2SQL 评测（需配置 LLM_API_KEY）
RUN_LIVE_E2E_EVAL=true LLM_API_KEY=your-key mvn -B test -Dtest=ManufacturingLiveE2eEvalTest

# 真实 PostgreSQL 16 + pgvector Testcontainers 集成测试（无 Docker 时自动跳过）
mvn -B test -Dtest=PostgresIntegrationTest
```

---

## 路线图

- **v0.1.0**：行业无关语义引擎、双数据源只读隔离、智能制造示例库、可选 Rerank / HITL 开关、统一的 Redis + PG 记忆体系。
- **v0.2.0**：PostgreSQL 原生语义引擎 + `dsl_datasource` 多库路由、`DATE_TRUNC` 趋势、指标 `filter_expression`（`FILTER (WHERE ...)`）、`dsl_filter`（`SYSTEM` / `NAMED` / `:user.<key>` RLS）、Golden/Bad Case 飞轮、3 轮快照栈与离线 Base Case 回归套件。
- **v0.3.0**：确定性相对时间 `timeRange` + CTE/窗口函数同环比与占比（`MOM`/`YOY`/`SHARE`）、`information_schema` 自动冷启动建模、PG `EXPLAIN` 智能 HITL + 模糊问数主动澄清、结构化 SSE 卡片与离线 SVG 图表、`analyze_root_cause` 多维归因。
- **v0.4.0**：确定性服务端编译管线（`SemanticQueryPipeline` + 不可变 `CompiledQueryPlan`）、JSqlParser AST 只读白名单（`SqlSafetyValidator`）与 `ArchitectureGuardsTest` 守卫、日历间隔自关联同环比与首期预扩、精确一阶归因分解（`polarity` + 自身/结构变化）与混合 RRF 检索。
- **v0.5.0**：100% PG 原生语义引擎升级（YAML 语义建模、标准 MCP Server、`OR` 条件组 / `windowRank` / `offset` / `GENERATE_SERIES` 补零 / 跨事实表 `drillAcross`、`header/signed/jwt` 身份验签、Redis Pub/Sub、pgvector HNSW 索引、6 标签 UI 与 Testcontainers 集成测试）。
- **v0.6.0（第一阶段智能制造开源收口、Trace 落表与双模式 MCP 版）**：
  - **极简零门槛开箱（PG + 1 个 LLM Key；零 LLM MCP 模式仅需 PG）**：零 Redis 进程内短期状态/3 轮快照存储、零 Embedding 自动静默关闭 + 异步批量向量初始化、Caffeine L1 缓存、`/actuator/health` 无 Redis 恒绿，默认 `spring.profiles.default=local` 支持 IDE 零参直启；
  - **PG 持久化 Trace 落表与双模式 MCP Server**：新增 `data_agent.trace_execution_log` 统一记录 Chat 与 MCP 链路；MCP 支持 Streamable HTTP (`2025-03-26`) 与 Legacy SSE（`/mcp/sse`），提供 `auto` / `managed` / `semantic`（零 LLM Key）/ `full`、`dryRun` 预演、证据链与只读 Resources；
  - **智能制造 MES/QMS/EAM 标杆套件与极简双主题 UI**：升级为 6 表参考模型（17 个 KPI + 小时级趋势）、零构建浅/深双主题 UI 与实时 `[STEP_PROGRESS]` 流式解读，移除遗留 A2A 代码并锁死 PG-Only 只读与 AST 白名单。
- **v0.6.1（60 秒零编译交付与 Agent 一键部署版）**：补齐 `.dockerignore` 与修复 `.gitignore`、GHCR 多架构（`linux/amd64`、`linux/arm64`）预构建镜像与 GitHub Release 自动发版流水线、根目录 `AGENTS.md` AI Agent 一句话部署协议、PostgreSQL 视图与物化视图自动建模（`bootstrap`）、编译器/MCP 稳定性收敛及标准 `Apache-2.0` 许可证与文档收口。
- **v0.7.0（规划中）**：多租户工作空间与细粒度 RBAC 权限治理、定时指标异常告警与报表订阅、可视化语义关系图谱编辑器，以及更多行业开箱模板（电商 / SaaS / 供应链）。

## 参与贡献与安全反馈

- 参与开发与提 PR 请参考 [CONTRIBUTING.md](CONTRIBUTING.md)。
- 安全漏洞私密上报请参考 [SECURITY.md](SECURITY.md)。
- 完整版本变更记录请参考 [CHANGELOG.md](CHANGELOG.md)。

## 开源协议

Apache License 2.0 — 详见 [LICENSE](LICENSE)。
