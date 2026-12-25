# Open Data Agent — MCP Server 接入指南

> **协议支持**：Standard **Streamable HTTP (`2025-03-26`)**（`POST /mcp`）+ 兼容 **Legacy HTTP+SSE**（`GET /mcp/sse` + `POST /mcp/messages`）  
> **核心配置**：`data-agent.mcp.mode` / `DATA_AGENT_MCP_MODE`（`auto` | `managed` | `semantic` | `full`）  
> **安全红线**：100% PostgreSQL 只读执行，严禁入参传递原始 SQL；所有查询强制经过确定性语义编译、JSqlParser AST 白名单、Fail-Closed RLS 与 `EXPLAIN` 成本门禁  
> **相关文档**：[DSL 语义层核心表说明](./dsl-schema-reference.md) · [10 分钟接入你自己的 PostgreSQL 业务库](./quickstart-your-db.md)

---

## 一、为什么选择 Open Data Agent MCP Server（vs 裸写 SQL 的 `postgres-mcp`）

市面上大多数数据库 MCP（如 `postgres-mcp`）只是把表结构和只读 `query(sql)` 暴露给外部大模型，让客户端模型临时拼 SQL。这在个人玩具库尚可，但在企业生产数据查询中极易翻车。

Open Data Agent 提供的是 **语义化、确定性、可审计的 PostgreSQL MCP Server**：

| 维度 | 裸写 SQL 类 `postgres-mcp` | Open Data Agent MCP Server |
|---|---|---|
| **指标口径治理** | 每次靠 Prompt 临时写公式，不同客户端/不同员工算出不同结果 | 指标公式（`dsl_metric`）、业务规则（`dsl_filter`）与同义词（`dsl_synonym`）集中建模，全公司口径唯一 |
| **多表 JOIN 与防扇出** | 大模型容易漏跳表或误 JOIN 一对多子表导致 `SUM` 翻倍 | `SemanticDslEnricher` 基于 `dsl_relation` 自动 **BFS 最短路径寻路**，支持 `table_alias` 并硬拦截 **1:N 扇出** |
| **SQL 注入与权限边界** | 客户端可任意写 `SELECT *`、探测 `pg_catalog` 或拼恶意表达式 | 服务端无条件拒绝 `sql` / `raw_sql` 等原始 SQL 入参；**JSqlParser AST 白名单** + **JDBC `?` 参数绑定** + 禁用系统 Schema（`pg_catalog` / `information_schema` / `data_agent` / `pg_toast`） |
| **只读与行级隔离（RLS）** | 常直接给业务库账号，缺少租户/厂区行级过滤 | 双数据源物理隔离（`data_agent_reader` 只读账号 + `TRANSACTION READ ONLY`）+ **Fail-Closed `:user.<key>` RLS**（支持 `header` / HMAC `signed` / HS256 `jwt`） |
| **大查询保护** | 容易一条慢 SQL 打满业务库 CPU | 执行前强制跑 PostgreSQL `EXPLAIN (FORMAT JSON)`，超出成本/行数阈值自动拦截 |
| **可观测与合规审计** | 通常无集中留痕 | 每次调用生成唯一 `traceId`，可选持久化落表至 PostgreSQL `data_agent.trace_execution_log` |

---

## 二、双模式自动切换（`data-agent.mcp.mode`）

![Dual-Mode MCP Server 工作原理](./assets/mcp-dual-mode.gif)

Open Data Agent MCP Server 支持四种运行模式，通过环境变量 `DATA_AGENT_MCP_MODE`（对应配置项 `data-agent.mcp.mode`）控制：

| 模式值 | 触发条件 / 定位 | 暴露工具数 | 适用客户端场景 |
|---|---|---|---|
| **`auto`**（默认） | 配了 `LLM_API_KEY` → 自动进入 `managed`；**未配 `LLM_API_KEY` → 自动进入 `semantic`（零 LLM Key 开箱！）** | 4 个 | 绝大多数用户的默认首选，免手工切换 |
| **`managed`** | 托管自然语言管线（服务端内置 LLM 负责 NL→DSL） | 4 个 | 企业内部 **Dify**、飞书/钉钉/企微 IM 机器人、轻量 Agent 或不擅长构造 JSON 的低配宿主 |
| **`semantic`** | **零后端 LLM** 语义编译器模式（宿主 LLM 负责构造 `SemanticQueryDSL`，服务端负责检索、编译、安全校验与执行） | 4 个 | **Cursor**、**Claude Code**、**Claude Desktop**、**Cherry Studio** 等强推理宿主（0 后端 Token 成本） |
| **`full`** | 显式开启全部托管 + 语义编译工具 | 6 个 | 高级自研多 Agent 编排系统 |

### 各模式暴露的工具清单

- **`managed` 模式（4 工具）**：
  1. `query_business_data` — 输入自然语言问题，走完整 `SemanticQueryPipeline`（意图 → 检索 → 服务端 LLM 生成 DSL → 编译 → EXPLAIN → 只读执行）
  2. `analyze_root_cause` — 确定性多维度一阶分解异常归因（自身变化 Rate + 结构变化 Mix，支持 `MOM`/`YOY` 或快照）
  3. `list_metrics` — 列出已注册的语义指标目录（编码、名称、所属实体、单位、极性、业务描述）
  4. `list_metadata` — 列出已注册的业务实体、分析维度与命名业务规则（`NAMED` filters）

- **`semantic` 模式（4 工具，完全零后端 LLM）**：
  1. `search_semantic_context` — 根据业务问题做混合语义/词法检索，返回候选指标、实体、属性、维度、枚举值、同义词、命名过滤规则、Golden Case 及 DSL 约束
  2. `execute_semantic_dsl` — 接收宿主构造的结构化 `SemanticQueryDSL`，在服务端完成确定性校验、BFS JOIN 富化、PostgreSQL SQL 编译、AST 白名单、EXPLAIN 预检与只读执行（支持 `dryRun=true` 预演）
  3. `list_metrics` — 列出已注册的语义指标目录
  4. `analyze_root_cause` — 确定性多维度一阶分解异常归因（纯服务端统计与数学分解，无需后端 LLM）

- **`full` 模式（6 工具）**：同时暴露上述全部 6 个工具（`query_business_data`、`search_semantic_context`、`execute_semantic_dsl`、`analyze_root_cause`、`list_metrics`、`list_metadata`）。

### 只读资源（MCP Resources）

除工具外，Server 还通过标准 `resources/list` 与 `resources/read` 暴露两个只读语义资源，便于宿主客户端按需挂载上下文：

| Resource URI | MIME Type | 内容说明 |
|---|---|---|
| `oda://dsl-schema` | `application/json` | `SemanticQueryDSL` 完整 JSON Schema 与字段说明（含过滤、时间粒度、同环比、窗口排名、补零等） |
| `oda://metrics` | `application/json` | 当前系统已注册的官方指标清单与口径摘要 |

### 双模式调用流程对比

```mermaid
flowchart LR
    subgraph Semantic["semantic 模式（零后端 LLM，适合 Cursor / Claude / Cherry Studio）"]
        H1["强推理宿主 LLM"] -->|1. search_semantic_context| S1["检索语义上下文<br/>(指标/维度/枚举/范例)"]
        S1 --> H1
        H1 -->|2. 构造 SemanticQueryDSL<br/>调 execute_semantic_dsl| S2["校验 → BFS JOIN → PG SQL<br/>→ AST白名单 → EXPLAIN → 只读执行"]
        S2 -->|结果 + compiledSql + metricDefinitions + traceId| H1
    end

    subgraph Managed["managed 模式（适合 Dify / IM 机器人 / 轻量客户端）"]
        H2["轻量客户端 / 工作流"] -->|1. query_business_data(question)| M1["SemanticQueryPipeline<br/>(检索 → 服务端LLM生成DSL → 编译执行)"]
        M1 -->|结果 + 证据链| H2
    end
```

> **零 LLM Key 快速启动提示**：如果你只想把 Open Data Agent 作为 Cursor / Claude Code 的安全只读语义数仓插件，只需启动 PostgreSQL 并保持 `.env` 中 `LLM_API_KEY=` 为空、`DATA_AGENT_MCP_MODE=auto`，服务即自动以 **`semantic` 模式** 启动，后端零大模型费用。

---

## 三、传输协议与安全配置

Open Data Agent 同时兼容两代标准 HTTP MCP 传输协议，开箱即用：

| 传输方式 | 协议版本 | 端点路径 | 说明 |
|---|---|---|---|
| **Streamable HTTP**（推荐） | MCP `2025-03-26` | `POST http://localhost:8080/mcp` | 兼容 `Accept: application/json, text/event-stream`；`notifications/initialized` 返回 `202 Accepted`；标准单端点部署，最适合 Nginx/K8s 反代 |
| **Legacy HTTP+SSE**（向后兼容） | MCP `2024-11-05` SSE | `GET http://localhost:8080/mcp/sse`<br/>`POST http://localhost:8080/mcp/messages` | 由 `DATA_AGENT_MCP_SSE_ENABLED=true`（默认开启）控制；供尚未升级 Streamable HTTP 的旧版客户端平滑接入 |

### 关键环境变量

```dotenv
# 双模式开关：auto | managed | semantic | full
DATA_AGENT_MCP_MODE=auto

# 是否开启 Legacy HTTP+SSE 兼容端点（GET /mcp/sse + POST /mcp/messages）
DATA_AGENT_MCP_SSE_ENABLED=true

# MCP 非交互式自动执行 EXPLAIN 成本与预估行数安全上限（超限自动拒绝，保护业务库）
DATA_AGENT_MCP_MAX_AUTO_COST=50000
DATA_AGENT_MCP_MAX_AUTO_PLAN_ROWS=500000

# 生产鉴权（开启后客户端须携带请求头 X-API-KEY）
API_KEY_REQUIRED=true
DATA_AGENT_API_KEY=replace-with-strong-random-key
```

> **行级权限（RLS）透传**：当目标表配置了 `dsl_filter (filter_scope = 'ROW_PERMISSION')`（如 `workshops.plant_area = :user.plantArea`）时，MCP 客户端需在 HTTP Headers 中携带身份上下文（本地联调可用 `X-User-Context`；生产环境务必开启 `DATA_AGENT_USER_CONTEXT_MODE=signed` 或 `jwt`）。身份缺失或验签失败时，服务端将 **Fail-Closed** 拒绝执行。

---

## 四、主流客户端即插即用配置示例

以下示例默认本地服务运行在 `http://localhost:8080`。若已开启 `API_KEY_REQUIRED=true`，请取消注释 `headers` 中的 `X-API-KEY`。

### 1. Cursor

在项目根目录创建 `.cursor/mcp.json`（或在 Cursor Settings → MCP 中新增）：

```json
{
  "mcpServers": {
    "open-data-agent": {
      "url": "http://localhost:8080/mcp",
      "headers": {
        "X-API-KEY": "your-api-key-if-enabled"
      }
    }
  }
}
```

### 2. Claude Code

一行 CLI 命令直接注册（推荐 Streamable HTTP）：

```bash
claude mcp add --transport http open-data-agent http://localhost:8080/mcp \
  --header "X-API-KEY: your-api-key-if-enabled"
```

或在项目根目录放置 `.mcp.json`：

```json
{
  "mcpServers": {
    "open-data-agent": {
      "type": "http",
      "url": "http://localhost:8080/mcp",
      "headers": {
        "X-API-KEY": "your-api-key-if-enabled"
      }
    }
  }
}
```

### 3. Claude Desktop

Claude Desktop 本地配置文件（macOS：`~/Library/Application Support/Claude/claude_desktop_config.json`；Windows：`%APPDATA%\Claude\claude_desktop_config.json`）可通过官方生态的 `mcp-remote` 桥接本地或内网 Streamable HTTP 端点：

```json
{
  "mcpServers": {
    "open-data-agent": {
      "command": "npx",
      "args": [
        "-y",
        "mcp-remote",
        "http://localhost:8080/mcp",
        "--header",
        "X-API-KEY:your-api-key-if-enabled"
      ]
    }
  }
}
```

### 4. Cherry Studio

打开 **设置 → MCP 服务器 → 添加服务器**，填写：

- **名称**：`open-data-agent`
- **类型**：`Streamable HTTP (streamableHttp)`（如使用旧版本 Cherry Studio，可改为 `SSE (sse)` 并将 URL 改为 `http://localhost:8080/mcp/sse`）
- **URL**：`http://localhost:8080/mcp`
- **请求头（Headers，按需）**：

```json
{
  "X-API-KEY": "your-api-key-if-enabled"
}
```

### 5. Dify

在 Dify 工作流 / Agent 中接入时，推荐服务端配置 `LLM_API_KEY` 并运行在 `DATA_AGENT_MCP_MODE=managed`（或 `auto`），让 Dify 直接调用 `query_business_data` / `analyze_root_cause`：

1. 进入 Dify **工具 → MCP → 添加 MCP 服务器（HTTP / Streamable HTTP）**
2. 填入端点地址：`http://<your-open-data-agent-host>:8080/mcp`（若使用仅支持旧版 SSE 的 Dify 版本，填入 `http://<your-open-data-agent-host>:8080/mcp/sse`）
3. 在 **Headers** 中添加 `X-API-KEY: <your-api-key>`（生产必配）
4. 保存并同步工具列表后，即可在 Agent / Chatflow 节点中直接勾选 `query_business_data` 与 `analyze_root_cause`

### 6. `curl` 冒烟验证命令

服务启动后，可直接用 `curl` 验证握手、通知、工具发现与调用全链路：

```bash
# 1) initialize 握手（Streamable HTTP 2025-03-26）
curl -sS -X POST http://localhost:8080/mcp \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "initialize",
    "params": {
      "protocolVersion": "2025-03-26",
      "capabilities": {},
      "clientInfo": {"name": "curl-smoke", "version": "1.0.0"}
    }
  }'

# 2) notifications/initialized（应返回 HTTP 202 Accepted）
curl -i -sS -X POST http://localhost:8080/mcp \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "method": "notifications/initialized"}'

# 3) tools/list 查看当前模式下暴露的工具清单
curl -sS -X POST http://localhost:8080/mcp \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}}'

# 4a) [semantic / full 模式] 调用 execute_semantic_dsl（带 dryRun=true 预演，不实际查库）
curl -sS -X POST http://localhost:8080/mcp \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{
    "jsonrpc": "2.0",
    "id": 3,
    "method": "tools/call",
    "params": {
      "name": "execute_semantic_dsl",
      "arguments": {
        "dryRun": true,
        "domain": "manufacturing",
        "dsl": {
          "metrics": ["oee", "yield_rate"],
          "entity": "work_order",
          "dimensions": ["workshop_name"],
          "orderBy": [{"field": "oee", "direction": "DESC"}]
        }
      }
    }
  }'

# 4b) [managed / full 模式] 调用 query_business_data 自然语言查数
curl -sS -X POST http://localhost:8080/mcp \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{
    "jsonrpc": "2.0",
    "id": 4,
    "method": "tools/call",
    "params": {
      "name": "query_business_data",
      "arguments": {
        "question": "按车间对比OEE、时间开动率和良品率",
        "domain": "manufacturing"
      }
    }
  }'

# 5) 查看只读 MCP Resources（oda://dsl-schema 与 oda://metrics）
curl -sS -X POST http://localhost:8080/mcp \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 5, "method": "resources/list", "params": {}}'
```

> 若开启了 `API_KEY_REQUIRED=true`，在每条命令中追加 `-H "X-API-KEY: your-api-key"` 即可。

---

## 五、工具参数与返回证据链说明

### 1. 工具参数速查

| 工具名 | 可用模式 | 必填参数 | 可选参数 |
|---|---|---|---|
| `search_semantic_context` | `semantic`, `full` | `question`（业务问题） | `domain`（业务域过滤） |
| `execute_semantic_dsl` | `semantic`, `full` | `dsl`（`SemanticQueryDSL` JSON 对象或字符串） | `domain`、`dryRun`（默认 `false`）、`maxRows`（默认 `100`）、`question`（用于 Trace 审计标注） |
| `query_business_data` | `managed`, `full` | `question`（自然语言问题） | `domain`（业务域过滤） |
| `analyze_root_cause` | 全模式 | `metric`（指标编码或名称，如 `oee`、`yield_rate`） | `direction`（`DROP`/`SPIKE`）、`timeRangePreset`（`LAST_24_HOURS`/`YESTERDAY`/`LAST_7_DAYS`/`LAST_30_DAYS`/`THIS_MONTH`/`LAST_MONTH`）、`compareMode`（`MOM`/`YOY`）、`filterDimension`、`filterValue`、`domain` |
| `list_metrics` | 全模式 | 无 | `domain`（业务域过滤） |
| `list_metadata` | `managed`, `full` | 无 | `domain`（业务域过滤） |

> **硬性安全拒绝**：任何工具调用若包含 `sql`、`raw_sql`、`sql_query`、`sql_text`、`jdbc_params` 等键，均会被服务端以 JSON-RPC `-32602` 直接拒绝。

### 2. `dryRun=true` 预演模式与返回证据链

在 `semantic` / `full` 模式下调用 `execute_semantic_dsl` 时：

- **设置 `dryRun: true`**：服务端完整执行 **DSL 校验 → BFS JOIN 富化 → PostgreSQL 参数化 SQL 编译 → JSqlParser AST 白名单校验 → PG `EXPLAIN (FORMAT JSON)` 成本评估**，但**跳过业务库真实数据查询**。非常适合宿主模型在执行大表/复杂多表分析前先自检 SQL 口径与执行成本。
- **结构化证据链字段**：每次编译或执行结果均附带完整可验证证据，防止宿主大模型“编数”或“曲解口径”：
  - `compiledSql`：服务端确定性翻译出的只读 PostgreSQL SQL（含 `?` 参数绑定说明）
  - `metricDefinitions`：涉及指标的官方口径定义（指标编码、名称、表达式、单位、极性）
  - `traceId`：本次调用的全局唯一 Trace ID，可直接通过 `GET /api/v1/traces/{traceId}` 或落表 SQL 精确回溯
  - `explain` / 成本与预估行数（超 `DATA_AGENT_MCP_MAX_AUTO_COST` / `DATA_AGENT_MCP_MAX_AUTO_PLAN_ROWS` 时自动阻断并返回明确原因）
  - `rows` / `rowCount`：真实查询返回的数据行（`dryRun=true` 时不执行真实查库）

### 3. Trace 持久化审计查询示例（`data_agent.trace_execution_log`）

当开启 `DATA_AGENT_TRACE_DB_ENABLED=true`（默认开启，按 `DATA_AGENT_TRACE_DB_RETENTION_DAYS=30` 自动清理过期记录）时，Web UI 与 MCP 的执行轨迹都会异步持久化至 PostgreSQL 表 `data_agent.trace_execution_log`（完整表结构见 `docker/initdb/04_schema_trace.sql`）。

运维与安全审计人员可直接使用只读 SQL 排查调用记录：

```sql
-- 1. 按 traceId 精确追溯某次 MCP 调用的编译 SQL、EXPLAIN 成本与执行结果
SELECT
    trace_id,
    channel,
    tool_name,
    domain_code,
    status,
    compiled_sql,
    explain_cost,
    explain_plan_rows,
    row_count,
    duration_ms,
    created_at
FROM data_agent.trace_execution_log
WHERE trace_id = '替换为具体traceId';

-- 2. 排查最近 24 小时内 MCP 失败或慢查询（> 3000ms），用于补充同义词 / 索引 / Golden Case
SELECT
    trace_id,
    tool_name,
    domain_code,
    question,
    status,
    failure_stage,
    error_message,
    explain_cost,
    duration_ms,
    created_at
FROM data_agent.trace_execution_log
WHERE channel = 'MCP'
  AND created_at >= now() - INTERVAL '24 hours'
  AND (status <> 'COMPLETED' OR duration_ms >= 3000)
ORDER BY created_at DESC
LIMIT 50;

-- 3. 统计近 7 天各通道/MCP 工具的调用量、成功率与平均耗时
SELECT
    DATE_TRUNC('day', created_at)::DATE AS stat_date,
    channel,
    COALESCE(tool_name, '-') AS tool_name,
    COUNT(*) AS total_calls,
    COUNT(*) FILTER (WHERE status = 'COMPLETED') AS success_calls,
    ROUND(
        COUNT(*) FILTER (WHERE status = 'COMPLETED') * 100.0 / NULLIF(COUNT(*), 0),
        2
    ) AS success_rate_pct,
    ROUND(AVG(duration_ms)::NUMERIC, 1) AS avg_duration_ms
FROM data_agent.trace_execution_log
WHERE created_at >= now() - INTERVAL '7 days'
GROUP BY 1, 2, 3
ORDER BY 1 DESC, total_calls DESC;
```
