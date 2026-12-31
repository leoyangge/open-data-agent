# 10 分钟接入你自己的 PostgreSQL 业务库

> **目标**：跳过内置 `demo_factory` 样板数据，在 10 分钟内把 Open Data Agent 安全接入你自己的 PostgreSQL 业务库，并完成“自动冷启动建模 → YAML 口径精修 → Golden Case 与飞轮迭代”的完整闭环。  
> **相关文档**：[AGENTS.md 一键部署协议](../AGENTS.md) · [DSL 语义层核心表说明](./dsl-schema-reference.md) · [MCP Server 接入指南](./mcp-guide.md) · [参考语义模型 YAML](../examples/semantic-model-manufacturing.yaml)

---

## 一、适用场景与异构旧库接入说明

### 1. 行业无关的通用语义层
虽然仓库内置了 `demo_factory` 智能制造（MES / QMS / EAM）参考套件方便开箱体验，但 Open Data Agent 的 `data_agent.dsl_*` 语义层完全行业无关——只要你的业务数据在 **PostgreSQL** 中，无论是 **电商订单、SaaS 经营分析、ERP/供应链、财务核算、物流仓储还是医疗运营**，都可以直接按本文接入。

### 2. 如果企业存量库是 SQL Server / Oracle / MySQL 怎么办？
Open Data Agent 坚持 **100% PostgreSQL-Native** 架构（深度依赖 PG 原生 `FILTER (WHERE ...)`、`DATE_TRUNC`、`INTERVAL` 日历同环比、`GENERATE_SERIES` 补零、`EXPLAIN (FORMAT JSON)` 与 `pgvector` HNSW）。

针对异构旧库，**推荐在架构上解耦，而不是改造应用方言**：通过只读同步在 PostgreSQL 16 中沉淀一层干净的分析表或分析视图：

| 场景 | 推荐同步方案 | 说明 |
|---|---|---|
| **准实时分析（秒~分钟级）** | Debezium / Flink CDC / SeaTunnel / Airbyte | 将上游 MySQL / SQL Server / Oracle 增量同步到独立的只读分析 PostgreSQL 16 |
| **轻量联邦 / 快速验证** | PostgreSQL FDW（`postgres_fdw` / `mysql_fdw` / `tds_fdw` / `oracle_fdw`）+ `MATERIALIZED VIEW` | 映射外部表并定时 `REFRESH MATERIALIZED VIEW CONCURRENTLY`，避免直击核心交易库 |
| **T+1 经营报表** | 定时 ETL（DataX / dbt / Airflow / DolphinScheduler） | 离线清洗好维表与事实宽表写入 PG 分析 Schema |

---

## 二、Step 1：仅初始化元数据、记忆与 Trace 库，并创建最小权限只读 PG 角色

### 1. 初始化 `data_agent` 平台库（跳过 `03_demo_manufacturing.sql`）

在你的 PostgreSQL 16（需已安装 `pgvector` 扩展）上新建数据库（例如 `open_data_agent`），**只执行以下 3 个初始化脚本**，跳过演示数据 `03_demo_manufacturing.sql`：

```bash
# 1. 创建平台元数据库（如已存在可跳过）
createdb -h localhost -U postgres open_data_agent

# 2. 依次初始化：元数据表(12张 dsl_*) + 长期记忆表(3张 memory_*) + 执行轨迹审计表(trace_execution_log)
psql -h localhost -U postgres -d open_data_agent -f docker/initdb/01_schema_metadata.sql
psql -h localhost -U postgres -d open_data_agent -f docker/initdb/02_schema_memory.sql
psql -h localhost -U postgres -d open_data_agent -f docker/initdb/04_schema_trace.sql
```

> **提示**：如果是 Docker Compose 部署且不想加载样板间数据，在 `docker-compose.yml` 中注释掉 `./docker/initdb:/docker-entrypoint-initdb.d:ro` 目录挂载，取消注释其下方仅包含 `01_schema_metadata.sql`、`02_schema_memory.sql`、`04_schema_trace.sql` 的 3 行单文件挂载即可。

### 2. 为业务库创建最小权限只读 PG 角色

请务必遵循**双数据源物理/权限隔离**原则：应用主数据源（`DB_USERNAME`）仅读写 `data_agent` 元数据，业务数据源（`BIZ_DB_USERNAME`）使用独立的只读 PG 账号，**仅授予业务分析 Schema 的 `SELECT` 权限，严禁写权限与访问 `data_agent`**。

以下 SQL 以业务分析 Schema 为 `analytics`、只读角色名为 `oda_biz_reader` 为例（请替换为你的强密码与真实 Schema 名）：

```sql
-- 1. 创建独立只读业务账号（生产务必使用高强度随机密码）
CREATE ROLE oda_biz_reader WITH LOGIN PASSWORD 'REPLACE_WITH_STRONG_PASSWORD';

-- 2. 允许连接目标业务库，并仅授予分析 Schema 的只读权限
GRANT CONNECT ON DATABASE your_biz_db TO oda_biz_reader;
GRANT USAGE ON SCHEMA analytics TO oda_biz_reader;
GRANT SELECT ON ALL TABLES IN SCHEMA analytics TO oda_biz_reader; -- 覆盖普通表、视图与物化视图
ALTER DEFAULT PRIVILEGES IN SCHEMA analytics GRANT SELECT ON TABLES TO oda_biz_reader;

-- 3. 若业务库与 data_agent 共用同一 PG 实例，显式吊销其对元数据 Schema 的全部权限
REVOKE ALL ON SCHEMA data_agent FROM PUBLIC;
REVOKE ALL ON SCHEMA data_agent FROM oda_biz_reader;

-- 4. 可选：在数据库角色级再叠加一道只读事务与超时兜底
ALTER ROLE oda_biz_reader SET default_transaction_read_only = on;
ALTER ROLE oda_biz_reader SET statement_timeout = '10s';
```

---

## 三、Step 2：配置业务库连接与 PG 只读分析视图最佳实践

### 1. 配置单业务库连接（`.env` 或 `./config/application-local.yaml`）

在 `.env`（或项目根目录已 gitignore 的 `./config/application-local.yaml`）中指向你的业务 PostgreSQL：

```dotenv
# 平台元数据 & 记忆 & Trace 库（读写 data_agent schema）
DB_URL=jdbc:postgresql://pg-meta-host:5432/open_data_agent?options=-c%20search_path%3Ddata_agent%2Cpublic
DB_USERNAME=oda_meta_app
DB_PASSWORD=REPLACE_WITH_META_PASSWORD

# 隔离只读业务库（通过 search_path 指向你的业务 Schema，例如 analytics）
DSL_DIALECT=postgresql
BIZ_DB_URL=jdbc:postgresql://pg-biz-host:5432/your_biz_db?options=-c%20search_path%3Danalytics%2Cpublic
BIZ_DB_USERNAME=oda_biz_reader
BIZ_DB_PASSWORD=REPLACE_WITH_STRONG_PASSWORD
BIZ_DB_STATEMENT_TIMEOUT_MS=10000
BIZ_DB_MAX_ROWS=500
```

> 若使用 `docker compose --profile full up -d` 容器化运行，请在 `.env` 中设置 `DOCKER_BIZ_DB_URL`（访问宿主机本地 PG 时主机名使用 `host.docker.internal:5432`）以及 `BIZ_DB_USERNAME`、`BIZ_DB_PASSWORD`。

### 2. 多 PostgreSQL 业务库路由（可选：`dsl_datasource`）

若你的业务分散在多个 PostgreSQL 库（如 ERP 库、CRM 库、WMS 库），无需合并库：

1. 在 YAML 语义模型的 `datasources:` 节点（或表 `data_agent.dsl_datasource`）中注册多个只读数据源（密码使用 `${ENV_VAR}` 占位符，切勿写明文）：

```yaml
datasources:
  - code: erp_pg_ro
    name: ERP 只读分析库
    dialect: postgresql
    jdbcUrl: jdbc:postgresql://pg-erp:5432/erp_db?options=-c%20search_path%3Danalytics%2Cpublic
    username: oda_erp_reader
    password: ${ERP_DB_PASSWORD}
    readOnly: true
    maxPoolSize: 10
    statementTimeoutMs: 10000
    maxRows: 500
    enabled: true
```

2. 在实体定义中设置 `datasource: erp_pg_ro`，应用生效后调用 `POST /api/v1/metadata/datasources/reload` 热重载连接池（注意：同一次查询跨多个实体时，这些实体必须归属同一 `datasource`）。

### 3. 强烈推荐：在原始表上建一层 PG 只读分析视图

不要把充满脏数据、逻辑删除标志和复杂状态码的原始 OLTP 表直接裸露给语义层。在业务库新建一个 `analytics` Schema，用轻量只读视图做好 4 件事，准确率可立竿见影提升：

1. **统一过滤作废单 / 软删除记录**：避免漏写 `is_deleted = false` 或把 `DRAFT` / `CANCELLED` 订单算进销售额。
2. **归一化时区与跨天业务日**：例如制造夜班（20:00–次日 08:00）或跨时区电商订单，在视图里提前算好标准 `biz_date` 与 `AT TIME ZONE 'Asia/Shanghai'` 时间戳列，再设为实体的 `default_time_column`（配合 `DSL_TIME_ZONE=Asia/Shanghai`），确保 `HOUR`/`DAY` 趋势与 `MOM`/`YOY` 同环比完全对齐业务日历。
3. **列裁剪与敏感字段脱敏**：在视图层直接剔除手机号、身份证号、底价成本等列，再辅以 `dsl_attribute.is_queryable = false` 双重防护。
4. **大表预聚合 / 物化视图**：对千万级明细表使用 `MATERIALIZED VIEW` + 索引 + 定时并发刷新，确保每次问答秒级返回。

示例 PG 只读分析视图：

```sql
CREATE SCHEMA IF NOT EXISTS analytics;

CREATE OR REPLACE VIEW analytics.v_sales_orders AS
SELECT
    o.id,
    o.order_no,
    o.customer_id,
    o.region_code,
    o.channel,
    o.status,
    -- 统一转为业务时区时间，并处理跨天班次/业务日口径（示例：次日 08:00 前归属前一业务日）
    (o.paid_at AT TIME ZONE 'Asia/Shanghai') AS paid_at_local,
    ((o.paid_at AT TIME ZONE 'Asia/Shanghai') - INTERVAL '8 hours')::DATE AS biz_date,
    o.gross_amount,
    o.discount_amount,
    (o.gross_amount - COALESCE(o.discount_amount, 0)) AS net_amount,
    o.item_qty
FROM public.raw_sales_orders o
WHERE o.is_deleted = FALSE
  AND o.status NOT IN ('DRAFT', 'VOID', 'CANCELLED');
```

---

## 四、Step 3：冷启动自动建模 → YAML 精修 → Golden Case 与飞轮迭代

启动 Open Data Agent（`mvn spring-boot:run` 或 `docker compose --profile full up -d`）后，按以下三步完成你的第一个生产可用语义模型：

### 3.1 一键扫描 PostgreSQL 元数据生成草稿（Bootstrap）

调用 `POST /api/v1/metadata/bootstrap`，系统会自动读取 PostgreSQL 的**基表（`BASE TABLE` / 分区表）、普通视图（`VIEW`）以及物化视图（`MATERIALIZED VIEW`）**结构、主键/外键（`pg_constraint`）以及低基数字段的枚举值分布，生成一份可审阅的 `BootstrapDraft`：

```bash
curl -sS -X POST http://localhost:8080/api/v1/metadata/bootstrap \
  -H "Content-Type: application/json" \
  -d '{
    "datasourceCode": "default",
    "schemaName": "analytics",
    "domainCode": "sales",
    "includeTables": ["v_sales_orders", "dim_customers", "dim_regions"],
    "includeViews": true,
    "sampleEnumValues": true,
    "maxEnumCardinality": 20,
    "enrichWithLlm": false
  }' > bootstrap-draft.json
```

> 可选参数 `"includeViews"` 默认为 `true`（同时扫描基表、普通视图与物化视图）；若只需扫描基表，可显式设为 `false`。  
> 若希望由大模型自动补全中文业务名称与描述，可将 `"enrichWithLlm": true`。  
> **视图 / 物化视图提示**：PostgreSQL 视图与物化视图不会声明主键与外键约束（`pg_constraint`），因此自动建模后请在下一步导出 YAML 时重点核对 `primaryKey`、`defaultTimeColumn` 以及跨视图/维表的 `relations` 关联条件。

检查 `bootstrap-draft.json` 中的 `entities`、`attributes`、`relations`、`dimensions`、`metrics` 与 `warnings` 确认无误后，一键幂等入库并触发向量重建（如有 Embedding）：

```bash
# 将 draft 包装为 {"draft": <bootstrap-draft.json>, "reindex": true} 提交
curl -sS -X POST http://localhost:8080/api/v1/metadata/bootstrap/apply \
  -H "Content-Type: application/json" \
  -d "{\"draft\": $(cat bootstrap-draft.json), \"reindex\": true}"
```

### 3.2 导出声明式 YAML 精修口径并版本化生效（Semantic Model as Code）

将刚生成的元数据导出为声明式 YAML，纳入 Git 仓库由数据团队评审维护：

```bash
curl -sS "http://localhost:8080/api/v1/metadata/yaml/export?domain=sales" \
  -o semantic-model-sales.yaml
```

打开 `semantic-model-sales.yaml`，重点精修以下 5 处（完整字段规范可参考 [examples/semantic-model-manufacturing.yaml](../examples/semantic-model-manufacturing.yaml)）：

1. **补齐 `defaultTimeColumn`**：给核心事实实体指定默认日期/时间列（如 `biz_date` 或 `paid_at_local`），保证“按月看趋势 / 最近 7 天”自动定位时间字段。
2. **核对 `relations` 的 `relationType`**：明确标注 `MANY_TO_ONE` / `ONE_TO_ONE` / `ONE_TO_MANY`，让编译器精准执行 BFS JOIN 并拦截 `1:N` 聚合扇出。
3. **定义业务核心 `metrics`**：
   - 使用 PostgreSQL 原生 `NULLIF(..., 0)` 防止除零；
   - **比例/率类指标务必填写 `numeratorExpression`、`denominatorExpression` 与 `polarity`（`POSITIVE`/`NEGATIVE`）**，系统才能自动解锁确定性一阶分解异常归因（`analyze_root_cause`）。
4. **补充 `synonyms`（业务黑话）**：把业务口语（如“GMV”、“客单价”、“退货率”）映射到标准 `metric_code` / `dimension_code`。
5. **配置 `filters`**：沉淀常用口径过滤（`scope: NAMED`，如“有效成交单”）与行级数据权限（`scope: ROW_PERMISSION`，如 `v_sales_orders.region_code = :user.regionCode`）。

精简 YAML 片段示例：

```yaml
version: "1.0"
domain: sales

entities:
  - code: sales_order
    name: 销售订单
    datasource: default
    physicalTable: v_sales_orders
    primaryKey: id
    defaultTimeColumn: biz_date
    description: 已剔除作废与草稿状态的有效销售订单事实视图

metrics:
  - code: net_gmv
    name: 净成交额
    entityCode: sales_order
    aggregationType: SUM
    expression: "SUM(v_sales_orders.net_amount)"
    unit: 元
    precisionValue: 2
    polarity: POSITIVE
    description: 扣除折扣后的净成交金额

  - code: avg_order_value
    name: 客单价
    entityCode: sales_order
    aggregationType: RATIO
    expression: "ROUND(SUM(v_sales_orders.net_amount) * 1.0 / NULLIF(COUNT(v_sales_orders.id), 0), 2)"
    numeratorExpression: "SUM(v_sales_orders.net_amount)"
    denominatorExpression: "COUNT(v_sales_orders.id)"
    unit: 元
    precisionValue: 2
    polarity: POSITIVE
    description: 单笔订单平均净成交额 = 净成交额 / 订单数

synonyms:
  - synonymText: GMV
    objectType: METRIC
    objectCode: net_gmv
    standardName: 净成交额
```

先做零写入 dry-run 校验，通过后再幂等 UPSERT 生效：

```bash
# 1) 校验 YAML（不写库）
jq -Rs '{yaml: .}' semantic-model-sales.yaml \
  | curl -sS -X POST http://localhost:8080/api/v1/metadata/yaml/validate \
      -H "Content-Type: application/json" -d @-

# 2) 校验通过后幂等应用到 data_agent.dsl_* 并按需重建索引
jq -Rs '{yaml: ., reindex: true}' semantic-model-sales.yaml \
  | curl -sS -X POST http://localhost:8080/api/v1/metadata/yaml/apply \
      -H "Content-Type: application/json" -d @-
```

> 也可直接在内置 Web UI（`http://localhost:8080`）的建模工作台面板中完成 Bootstrap、YAML 校验/导入导出与元数据概览查看。

### 3.3 录入 5~10 条高频 Golden Case，并启动 Trace + Bad Case 飞轮

上线前先为业务最常问的 **5~10 个高频问题**录入 Golden Case（可直接写在 YAML 的 `goldenCases:` 中，或调用 `POST /api/v1/metadata/golden-cases`）。建议优先覆盖：

1. 全盘单指标汇总（如“总净成交额是多少？”）
2. 核心主维度多指标对比（如“按大区对比净成交额和客单价”）
3. 按天 / 按小时时间趋势（含 `fillMissingBuckets: true` 补零）
4. Top-N 排名与 `HAVING` 阈值筛选
5. 同环比对比（`MOM` / `YOY`）
6. 带命名过滤规则（`presetFilters`）或枚举过滤的明细查询

录入示例：

```bash
curl -sS -X POST http://localhost:8080/api/v1/metadata/golden-cases \
  -H "Content-Type: application/json" \
  -d '{
    "caseCode": "gc_sales_region_compare",
    "question": "按大区对比净成交额和客单价",
    "intent": "DIMENSION_ANALYSIS",
    "dslJson": "{\"metrics\":[\"net_gmv\",\"avg_order_value\"],\"entity\":\"sales_order\",\"dimensions\":[\"region_code\"],\"orderBy\":[{\"field\":\"net_gmv\",\"direction\":\"DESC\"}]}",
    "description": "核心大区业绩对比",
    "creator": "data-team"
  }'
```

**日常上线后的准确率自进化飞轮**：

1. **一键沉淀**：在 Web UI 中对准确回答点击 **`★ Save Golden`** 晋升为 Golden Case（后续相同或等价问法可走 **0-LLM 直通**）；对口径或理解偏差点击 **`👎 Report Issue`**（对应 `POST /api/v1/metadata/bad-cases/feedback`）写入 `dsl_bad_case`。
2. **Trace 定期巡检**：定期查询 `data_agent.trace_execution_log`（或 `GET /api/v1/traces`）中状态非 `COMPLETED` 或高耗时记录，定位缺少的同义词、枚举值或关联关系。
3. **审核晋升闭环**：数据建模人员通过 `GET /api/v1/metadata/bad-cases?status=PENDING` 审阅待处理 Bad Case，修正 `correctedDsl` 后调用 `POST /api/v1/metadata/bad-cases/{id}/promote` 直接晋升为新的 Golden Case，让系统越用越准。

---

## 五、附录：内网 / 生产部署安全与运维核对清单

上线至企业内网或生产环境前，请逐项核对以下清单：

| 类别 | 核对项 | 推荐配置 / 操作 |
|---|---|---|
| **密码与密钥安全** | 修改全部默认密码 | 务必替换默认 `postgres` 与 `data_agent_reader` 密码；严禁将 `application-local.yaml`、`.env` 或任何真实 Key 提交到 Git 或打入 `src/main/resources/`；生产启动使用 `-Dspring.profiles.active=prod` 并通过环境变量或 KMS/Vault 注入凭据 |
| **API 鉴权与管理面隔离** | 开启 API Key + 网关分面控制 | 设置 `API_KEY_REQUIRED=true` 与高强度随机 `DATA_AGENT_API_KEY`；在 Nginx / API Gateway 层将**写元数据与建模管理接口**（`POST /api/v1/metadata/**`，包括 `/bootstrap/**`、`/yaml/apply`、`/datasources/reload`、`/reindex`、`/golden-cases`、`/bad-cases/*/promote`）限制仅内网建模人员或 CI/CD 流水线 IP/角色访问，普通用户与客户端仅放行 `/api/v1/chat`、`/api/v1/chat/confirm` 与 `/mcp` |
| **身份上下文与 RLS** | 禁止生产使用无签名 `header` 模式 | 启用行级权限（`ROW_PERMISSION`）时，将 `DATA_AGENT_USER_CONTEXT_MODE` 切换为 **`signed`**（HMAC-SHA256 签名请求头）或 **`jwt`**（HS256 Bearer Token），并配置至少 32 字节强随机 `DATA_AGENT_USER_CONTEXT_SECRET` |
| **数据库只读与防拖库** | 角色权限 + 超时 + 成本门禁 | 确认 `BIZ_DB_USERNAME` 在 PG 侧仅为只读账号且对 `data_agent` 零权限；根据业务库负载调优 `BIZ_DB_STATEMENT_TIMEOUT_MS`（建议 `10000`）、`BIZ_DB_MAX_ROWS`（建议 `500`）、HITL 智能审批阈值与 MCP 成本上限（`DATA_AGENT_MCP_MAX_AUTO_COST`、`DATA_AGENT_MCP_MAX_AUTO_PLAN_ROWS`） |
| **大 Schema 扩展策略** | 开启 Embedding + 按业务域分治 | 当总指标/维度规模超过约 **50–100 个** 时，配置 `EMBEDDING_BASE_URL` + `EMBEDDING_API_KEY`（如 `BAAI/bge-m3` 或内网 Ollama，设置 `EMBEDDING_ENABLED=true`）开启 pgvector HNSW 混合 RRF 检索，并按业务线拆分 `domain_code`（如 `sales`、`supply_chain`、`finance`）缩小单次召回范围 |
| **高可用与可观测** | 多节点 Redis 同步 + Trace 审计 | 单机部署保持默认 `DATA_AGENT_MEMORY_STORE=memory` 零 Redis 运行；多实例集群部署时启动 Redis 并设置 `DATA_AGENT_MEMORY_STORE=redis`、`DATA_AGENT_REDIS_SYNC_ENABLED=true`、`DATA_AGENT_REDIS_HEALTH_ENABLED=true`；保持 `DATA_AGENT_TRACE_DB_ENABLED=true` 并结合合规周期设置 `DATA_AGENT_TRACE_DB_RETENTION_DAYS`（默认 `30`），通过 `/actuator/health` 接入探活告警 |
