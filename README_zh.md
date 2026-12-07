# Open Data Agent (`v0.4.0`)

[English](README.md) | **简体中文**

**Open Data Agent** 是一个开源、面向生产环境的**语义化 NL2SQL 与 A2A 多智能体数据查询平台**，基于 **Spring Boot 3.5 + Java 21 + AgentScope 2.0 + PostgreSQL (pgvector) + Redis** 构建。

不同于直接让大语言模型拼接 SQL 字符串、容易产生表名/字段名幻觉的脆弱“原始 Text-to-SQL”提示词方案，Open Data Agent 强制通过**确定性语义层**执行查询：

> **自然语言 → 意图分类 → 混合 RRF 检索（pgvector + 词法/枚举值）→ 结构化 DSL → 服务端闭环编译（校验 → BFS JOIN 补全 → 参数化 SQL 翻译 → JSqlParser AST 白名单 → PG EXPLAIN 预检）→ 不可变执行计划 HITL 审批 → 只读执行**

---

## 系统架构

```mermaid
flowchart TB
    UI["Web UI / REST & SSE (/api/v1/chat)"] --> Host["A2A Host Agent（ReAct + 分层模型路由）"]
    Host -->|call_sql_agent| SQLAgent["SQL Sub-Agent（AgentScope + 权限 HITL）"]
    Host -.->|optional call_external_agent| ExtAgent["可插拔外部 A2A Agent"]

    SQLAgent --> Intent["规则 + LLM 意图分类器"]
    SQLAgent --> Retriever["pgvector 检索器 + 同义词（+ 可选 Rerank）"]
    SQLAgent --> DSL["DSL 生成器与校验器"]
    SQLAgent --> Enricher["语义增强器（BFS 最短 JOIN + 扇出防护）"]
    SQLAgent --> Translator["确定性参数化 SQL 翻译器"]
    SQLAgent --> Executor["隔离的只读业务数据源（EXPLAIN + SELECT）"]

    Host <--> Redis["Redis（滑动 AgentState + 语义快照）"]
    Host --> PG["PostgreSQL (data_agent: dsl_* & memory_*)"]
    Executor --> BizDB["业务 PostgreSQL (demo_factory / 你的数据库，只读)"]
```

---

## 为什么选择语义 DSL 而不是直接 Text-to-SQL？

| 维度 | 原始 Text-to-SQL | Open Data Agent（语义 DSL） |
|---|---|---|
| **SQL 生成** | LLM 直接编写原始 SQL | LLM 输出结构化 JSON DSL；由 `DslTranslator` 确定性生成 SQL |
| **JOIN 正确性** | 多表关联容易出错 | 基于 `dsl_relation` 的 BFS 最短路径计算，并具备 `1:N` 扇出（Fan-out）防护 |
| **SQL 注入** | 字符串拼接风险高 | LLM 仅产出语义 DSL，绝不中转 SQL；JDBC 参数绑定（`?`）+ JSqlParser AST 只读与函数/表名白名单 |
| **执行前检查** | 往往到运行时才报错 | 服务端确定性编译闭环自修复（最多 3 轮）+ PostgreSQL `EXPLAIN (FORMAT JSON)` 预检 |
| **人工介入（HITL）** | 通常缺失 | 绑定不可变服务端 `CompiledQueryPlan`：低风险智能放行，高风险挂起审批且审跑严格一致 |
| **数据库隔离** | 共用读写凭据 | 双数据源隔离：`metaDataSource`（读写）与 `businessDataSource`（只读连接池、`statement_timeout`、`maxRows`） |

---

## 5 分钟快速开始

### 1. 启动 PostgreSQL (pgvector) 和 Redis

```bash
cp .env.example .env
docker compose up -d
```

该步骤会自动初始化：
- `data_agent` schema：三层语义元数据表（核心 4 表 + 路由/治理 6 表 + Golden/Bad Case 飞轮 2 表）+ 3 张长期记忆表（`memory_*`）
- `demo_factory` schema：示例智能制造 MES 数据集（`workshops` 车间、`production_lines` 产线、`equipments` 设备、`work_orders` 生产工单）
- `data_agent_reader` 角色：严格的只读 PostgreSQL 用户，仅对 `demo_factory` 拥有 `SELECT` 权限

### 2. 配置 API Key

导出与 OpenAI 兼容的 LLM 和 Embedding API Key（或将其配置在项目根目录 `config/application-local.yaml` 中，参考 `config/application-local.yaml.example`，绝不打进 JAR）：

```bash
export LLM_API_KEY=sk-your-llm-key
export LLM_BASE_URL=https://api.deepseek.com
export LLM_MODEL_NAME=deepseek-chat

export EMBEDDING_BASE_URL=https://api.siliconflow.cn
export EMBEDDING_API_KEY=sk-your-embedding-key
export EMBEDDING_MODEL=BAAI/bge-m3
```

### 3. 启动 Open Data Agent

```bash
mvn spring-boot:run
```

打开 `http://localhost:8080/index.html`（快捷提问会自动从当前 `dsl_*` 元数据动态生成），例如：
- `总产量是多少？`
- `按车间对比总产量和良品率`
- `哪个产线的停机时长最高？`
- `列出已延期的生产工单明细`
- 多轮追问：`那焊装车间呢？`

---

## 双数据源只读隔离

Open Data Agent 将控制面元数据与数据面查询执行彻底分离：

- **`metaDataSource`（`@Primary`）**：供 MyBatis-Plus 使用的读写连接池（`data_agent.dsl_*` 与 `data_agent.memory_*`）。
- **`businessDataSource`（`businessJdbcTemplate`）**：专用于注入 `SqlExecuteTool` 的隔离 Hikari 连接池，强制实施以下约束：
  1. 专用只读数据库角色（`data_agent_reader`，对 `data_agent.*` 零访问权限）
  2. `hikari.readOnly = true` 以及 `SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY`
  3. 会话级 `statement_timeout`（默认 `10000ms`）与 JDBC `maxRows`（默认 `500`）

---

## 接入你自己的业务数据库（PostgreSQL 单库 / 多库共存路由）

1. 元数据（pgvector）与业务只读查询均原生面向 **PostgreSQL**，支持 **单库配置**（`application.yaml`）与 **多 PG 业务库动态路由**（`dsl_datasource` 表，同一实例可同时接入 MES PG 库 + ERP PG 库，按实体的 `datasource_code` 自动切换只读连接池）：
   - 单库 PostgreSQL：保持 `DSL_DIALECT=postgresql`，配置 `BIZ_DB_URL`、`BIZ_DB_USERNAME`、`BIZ_DB_PASSWORD`。
   - 多库共存：在 `data_agent.dsl_datasource` 注册多个只读 PostgreSQL 业务库（支持 `${ENV_VAR}` 环境变量占位符避免明文密码），并在 `dsl_entity.datasource_code` 绑定对应编码；支持 `dsl_entity.domain_code` 业务域隔离与 `dsl_filter(filter_scope='ROW_PERMISSION')` 动态行级权限（`:user.<key>` 通过 `X-User-Context` / `X-User-Tenant` / `X-User-Plant-Area` 请求头绑定）。
2. 在 `data_agent.dsl_*` 中注册你的实体（可配 `default_time_column`）、属性、关联关系（可选 `table_alias`）、指标（支持 `filter_expression` 自动重写为 PG 原生 `FILTER (WHERE ...)` 与 `dependent_entities`）、维度、命名过滤规则（`dsl_filter`）、同义词及 `dsl_golden_case`。
3. 重启应用（或调用 `POST /api/v1/metadata/reindex`）填充 pgvector 向量索引。

---

## 接入外部 A2A Agent（可选）

Open Data Agent 同时也是符合 A2A 规范的 Host 与 Server（`/.well-known/agent-card.json`）。如需与外部 A2A 知识库或工作流 Agent 协作：

```bash
export EXTERNAL_A2A_ENABLED=true
export EXTERNAL_A2A_NAME=knowledge-agent
export EXTERNAL_A2A_DESCRIPTION="Company policies and domain documentation"
export EXTERNAL_A2A_BASE_URL=http://127.0.0.1:9003
```

---

## API 概览

| 接口路径 | 方法 | 说明 |
|---|---|---|
| `/api/v1/chat` | `GET` (SSE) | 流式查询，包含 HITL SQL 确认事件 |
| `/api/v1/chat/confirm` | `POST` (JSON) | 批准或拒绝待确认的 HITL SQL 执行 |
| `/api/v1/traces` | `GET` (JSON) | 获取最近的执行链路列表 |
| `/api/v1/traces/{sessionId}` | `GET` (JSON) | 查看详细执行链路（步骤、SQL、LLM/工具耗时） |
| `/api/v1/memory/session/{sessionId}` | `GET` / `DELETE` | 查看或重置 Redis 状态计数、3 轮快照栈、PG 对话轮次及摘要 |
| `/api/v1/memory/user/{userId}` | `GET` / `DELETE` | 查看或重置用户长期画像与历史会话摘要 |
| `/api/v1/metadata/overview` | `GET` (JSON) | 查看已加载的语义元数据概览及动态推荐问句（支持 `?domain=` 过滤） |
| `/api/v1/metadata/datasources` | `GET` (JSON) | 查看默认及 `dsl_datasource` 中注册的多业务数据源（密码自动脱敏） |
| `/api/v1/metadata/datasources/reload` | `POST` (JSON) | 热重载多业务数据源连接池缓存 |
| `/api/v1/metadata/reindex` | `POST` (JSON) | 增量补全或全量重建 pgvector 元数据向量（`?force=true`） |
| `/api/v1/metadata/golden-cases` | `GET` / `POST` | 查看或新增校验通过的标准 Golden Case（动态 Few-Shot 范例库） |
| `/api/v1/metadata/bad-cases` | `GET` (JSON) | 查看自动捕获或用户点踩的待审 Bad Case 列表 |
| `/api/v1/metadata/bad-cases/{id}/promote` | `POST` (JSON) | 人工修正 DSL 并校验通过后晋升为 Golden Case |
| `/api/v1/metadata/bootstrap` | `POST` (JSON) | 扫描 PG `information_schema` 与外键约束自动生成语义元数据草案 |
| `/api/v1/metadata/bootstrap/apply` | `POST` (JSON) | 幂等写入审阅后的自动建模草案并可选触发向量 `reindex` |
| `/.well-known/agent-card.json` | `GET` (JSON) | A2A Server AgentCard 描述文件 |

---

## 路线图

- **v0.1.0**：行业无关语义引擎、A2A Host 架构、双数据源只读隔离、智能制造示例库、可选 Rerank / HITL 开关 / 外部 A2A、统一的 Redis + PG 记忆体系。
- **v0.2.0**：纯 PostgreSQL 原生语义引擎 + `dsl_datasource` 多 PG 库路由、时间粒度趋势查询（`DATE_TRUNC`）、`dsl_metric_attribute` 退场、指标级 `filter_expression` 原生重写为 PG `FILTER (WHERE ...)`、实体 `default_time_column`、`dsl_filter` 命名业务规则 + `:user.<key>` 参数化行级权限（RLS）、Golden Case 动态 Few-Shot + Bad Case 审核晋升闭环、Redis 3 轮快照栈 + PG 业务域隔离混合记忆、离线 Base Case 回归评测套件。
- **v0.3.0**：确定性相对时间 `timeRange` + PG CTE/窗口函数同环比与占比 `comparison`（`MOM`/`YOY`/`SHARE`）、`information_schema` 元数据冷启动自动建模（`/metadata/bootstrap`）、基于 PG `EXPLAIN (FORMAT JSON)` 的分级智能 HITL + 模糊问数主动澄清、SSE 结构化结果直出与口径透明卡片 / 离线 SVG 自动图表 / 可排序表格 / CSV 导出、以及 `analyze_root_cause` 异常归因多维自动下钻 Host 工具。
- **v0.4.0（当前版本）**：
  - **确定性服务端编译管线（`SemanticQueryPipeline` + 不可变 `CompiledQueryPlan`）**：移除内层 9 步 SQL ReAct 循环，LLM 仅输出 `SemanticQueryDSL`，由服务端闭环完成校验/富化/翻译/AST 白名单/EXPLAIN 与失败自修复，单次问数 LLM 调用从 12–15 次降至 3 次，且 HITL 审批与执行严格绑定同一不可变计划。
  - **JSqlParser AST 只读安全校验（`SqlSafetyValidator`）**：替代关键字黑名单，拦截多行注入、危险 PG 函数、`SELECT ... INTO`、`FOR UPDATE` 与系统/元数据 schema，同时放行合法函数（如 `REPLACE`）；本地配置迁出 `src/main/resources/` 至 `./config/` 并增加 Maven/CI 打包防泄漏门禁。
  - **同比/环比日历间隔自关联与首期窗口预扩**：放弃易受空档和闰年影响的 `LAG()`，改为 `INTERVAL` 日历自关联 + `timeRange` 自动向前预扩一周期再外层裁回 + 标量 `FULL OUTER JOIN`（`IS NOT DISTINCT FROM`），确保停产空档不错位、首期不为空、归零产线不消失。
  - **智能制造归因算法重构（`RootCauseAnalysisService`）**：`dsl_metric` 新增 `polarity`、`numerator_expression`、`denominator_expression`（提供幂等升级脚本 `docker/migrations/v0.4.0_upgrade.sql`）；双期变化归因支持可加指标真实变化贡献度与比率指标精确一阶「自身变化 + 结构变化」分解，单期诊断采用加权拉动消除小样本陷阱。
  - **混合 RRF 检索（`DslRetriever`）**：每次查询固定融合 pgvector 向量召回与字面词法/维度枚举值/同义词/命名过滤规则命中，并修复 `是多少` 误提权计数指标问题。

## 开源协议

Apache License 2.0 — 详见 [LICENSE](LICENSE)。
