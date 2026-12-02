# Open Data Agent (`v0.1.0`)

[English](README.md) | **简体中文**

**Open Data Agent** 是一个开源、面向生产环境的**语义化 NL2SQL 与 A2A 多智能体数据查询平台**，基于 **Spring Boot 3.5 + Java 21 + AgentScope 2.0 + PostgreSQL (pgvector) + Redis** 构建。

不同于直接让大语言模型拼接 SQL 字符串、容易产生表名/字段名幻觉的脆弱“原始 Text-to-SQL”提示词方案，Open Data Agent 强制通过**确定性语义层**执行查询：

> **自然语言 → 意图分类 → pgvector 语义检索 → 结构化 DSL → 校验 → BFS JOIN 补全 → 参数化 SQL 翻译 → EXPLAIN + LLM 审查 → HITL 审批 → 只读执行**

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
    Executor --> BizDB["业务 PostgreSQL (demo_shop / 你的数据库，只读)"]
```

---

## 为什么选择语义 DSL 而不是直接 Text-to-SQL？

| 维度 | 原始 Text-to-SQL | Open Data Agent（语义 DSL） |
|---|---|---|
| **SQL 生成** | LLM 直接编写原始 SQL | LLM 输出结构化 JSON DSL；由 `DslTranslator` 确定性生成 SQL |
| **JOIN 正确性** | 多表关联容易出错 | 基于 `dsl_relation` 的 BFS 最短路径计算，并具备 `1:N` 扇出（Fan-out）防护 |
| **SQL 注入** | 字符串拼接风险高 | JDBC 参数绑定（`?`）+ `SqlParameterCoercer` + 仅限 `SELECT` 安全闸门 |
| **执行前检查** | 往往到运行时才报错 | 执行前先经过 PostgreSQL `EXPLAIN` 预演 + LLM 审查 |
| **人工介入（HITL）** | 通常缺失 | AgentScope `PermissionBehavior.ASK` 在 `execute_sql` 执行前挂起并等待用户审批 |
| **数据库隔离** | 共用读写凭据 | 双数据源隔离：`metaDataSource`（读写）与 `businessDataSource`（只读连接池、`statement_timeout`、`maxRows`） |

---

## 5 分钟快速开始

### 1. 启动 PostgreSQL (pgvector) 和 Redis

```bash
cp .env.example .env
docker compose up -d
```

该步骤会自动初始化：
- `data_agent` schema：10 张语义元数据表（`dsl_*`）+ 3 张长期记忆表（`memory_*`）
- `demo_shop` schema：示例电商数据集（`customers`、`products`、`orders`、`order_items`）
- `data_agent_reader` 角色：严格的只读 PostgreSQL 用户，仅对 `demo_shop` 拥有 `SELECT` 权限

### 2. 配置 API Key

导出与 OpenAI 兼容的 LLM 和 Embedding API Key（或将其配置在 `src/main/resources/application-local.yaml` 中）：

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

打开 `http://localhost:8080/index.html` 并尝试提问：
- `总成交额是多少？`
- `各地区销售额对比`
- `哪个品类销量最高？`
- `列出VIP客户金额大于1500的订单明细`
- 多轮追问：`那华北地区呢？`

---

## 双数据源只读隔离

Open Data Agent 将控制面元数据与数据面查询执行彻底分离：

- **`metaDataSource`（`@Primary`）**：供 MyBatis-Plus 使用的读写连接池（`data_agent.dsl_*` 与 `data_agent.memory_*`）。
- **`businessDataSource`（`businessJdbcTemplate`）**：专用于注入 `SqlExecuteTool` 的隔离 Hikari 连接池，强制实施以下约束：
  1. 专用只读数据库角色（`data_agent_reader`，对 `data_agent.*` 零访问权限）
  2. `hikari.readOnly = true` 以及 `SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY`
  3. 会话级 `statement_timeout`（默认 `10000ms`）与 JDBC `maxRows`（默认 `500`）

---

## 接入你自己的 PostgreSQL 数据库

1. 将 `BIZ_DB_URL`、`BIZ_DB_USERNAME` 和 `BIZ_DB_PASSWORD` 指向你 PostgreSQL 数据库中的只读账号。
2. 在 `data_agent.dsl_*` 中注册你的实体（entities）、属性（attributes）、关联关系（relations）、指标（metrics）、维度（dimensions）和同义词（synonyms）。
3. 重启应用（或保持 `EMBEDDING_SEED_ON_STARTUP=true`），让 `DslEmbeddingSeedService` 自动填充 pgvector 向量索引。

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
| `/api/v1/memory/session/{sessionId}` | `GET` (JSON) | 查看 Redis 状态计数、快照、PG 对话轮次及摘要 |
| `/api/v1/memory/user/{userId}` | `GET` (JSON) | 查看用户长期画像 |
| `/.well-known/agent-card.json` | `GET` (JSON) | A2A Server AgentCard 描述文件 |

---

## 路线图

- **v0.1.0（当前版本）**：清晰的 A2A Host 架构、双数据源只读隔离、含电商示例的 Docker 快速开始、可选 Rerank / 外部 A2A、统一的 Redis + PG 记忆体系。
- **v0.2.0**：`information_schema` 自动建模 CLI/API、MySQL 方言翻译器、相对时间与 `DATE_TRUNC` 趋势查询、动态 Few-Shot、结构化图表 SSE 事件及评测基准套件。

## 开源协议

Apache License 2.0 — 详见 [LICENSE](LICENSE)。
