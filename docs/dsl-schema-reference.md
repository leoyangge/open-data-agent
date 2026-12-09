# Open Data Agent v0.5.0 — DSL 语义层核心表说明文档

> 对应 DDL 文件：[docker/initdb/01_schema_metadata.sql](../docker/initdb/01_schema_metadata.sql)  
> 对应幂等升级脚本：[docker/migrations/v0.4.0_upgrade.sql](../docker/migrations/v0.4.0_upgrade.sql)、[docker/migrations/v0.5.0_upgrade.sql](../docker/migrations/v0.5.0_upgrade.sql)  
> 对应智能制造示例数据：[docker/initdb/03_demo_manufacturing.sql](../docker/initdb/03_demo_manufacturing.sql)（及等价 YAML 模板 [examples/semantic-model-manufacturing.yaml](../examples/semantic-model-manufacturing.yaml)）  
> 默认元数据 Schema：`data_agent`（PostgreSQL 16 + `pgvector`，默认向量维度 `vector(1024)`，对应 `BAAI/bge-m3`，已内置 HNSW 余弦索引）

---

## 一、总体分层与全景架构

Open Data Agent 采用 **100% 确定性语义 DSL 驱动（LLM 只生成 `SemanticQueryDSL`，绝不直接拼写 SQL）** 架构。元数据层共 **12 张 `dsl_*` 核心表**，按接入成本与演进阶段划分为三个层级：

| 层级 | 包含表 | 定位 | 最小接入要求 |
|---|---|---|---|
| **Tier 1：核心语义建模**（4 张） | `dsl_entity`、`dsl_attribute`、`dsl_relation`、`dsl_metric` | 描述物理表、字段、JOIN 拓扑、聚合指标口径 | **必填**（最小可用闭环） |
| **Tier 2：精度、路由与企业治理**（6 张） | `dsl_datasource`、`dsl_dimension`、`dsl_dimension_value`、`dsl_metric_dimension`、`dsl_filter`、`dsl_synonym` | 多库共存路由、维度枚举映射、指标-维度约束、行级权限/命名业务规则、业务同义词 | **按需配置**（单库可不填 `dsl_datasource`） |
| **Tier 3：准确率自进化飞轮**（2 张） | `dsl_golden_case`、`dsl_bad_case` | 动态 Few-Shot 范例库 + 失败案例沉淀与人工审核晋升 | **持续积累**（越用越准） |

> **v0.2.0 架构精简说明**：旧版 `dsl_metric_attribute` 关联表已正式退场，其“指标依赖哪些实体”的能力合并进 `dsl_metric.dependent_entities` + `SemanticDslEnricher` 自动表名扫描，显著降低元数据维护成本。

### 12 张表在 NL2DSL2SQL 链路中的参与位置

```mermaid
flowchart LR
    Q["用户自然语言问题"] --> R["1. 语义检索 (DslRetriever)"]
    R --> G["2. DSL 生成 (LLM)"]
    G --> V["3. 确定性校验 (Validator)"]
    V --> E["4. 确定性富化 (Enricher)"]
    E --> T["5. PostgreSQL 翻译"]
    T --> X["6. 审查 & 路由执行 (Review / Router)"]
    X --> F["7. 反馈闭环 (BadCaseService)"]

    R -. "向量/关键词召回" .-> T_R["dsl_entity / dsl_attribute<br/>dsl_metric / dsl_dimension<br/>dsl_dimension_value / dsl_synonym<br/>dsl_filter(NAMED) / dsl_golden_case"]
    V -. "实体/属性/维度/白名单护栏" .-> T_V["dsl_entity / dsl_attribute<br/>dsl_metric / dsl_dimension<br/>dsl_metric_dimension / dsl_filter"]
    E -. "JOIN规划 / FILTER WHERE / RLS" .-> T_E["dsl_entity / dsl_relation<br/>dsl_metric / dsl_filter(SYSTEM/NAMED/RLS)"]
    X -. "按 datasource_code 路由" .-> T_X["dsl_datasource"]
    F -. "失败/拒绝入库 & 审核晋升" .-> T_F["dsl_bad_case → dsl_golden_case"]
```

---

## 二、通用系统字段说明

除 `dsl_bad_case` 外，其余 11 张表均包含统一的软删除与审计字段，下文不再逐表重复赘述：

| 字段名 | 类型 / 默认值 | 说明 |
|---|---|---|
| `id` | `SERIAL PRIMARY KEY` | 自增物理主键 |
| `is_deleted` | `BOOLEAN DEFAULT FALSE` | 软删除标记；所有查询默认过滤 `is_deleted = FALSE` |
| `creator` | `VARCHAR(64)` | 创建人 |
| `created_dt` | `BIGINT` | 创建时间戳（毫秒） |
| `last_editor` | `VARCHAR(64)` | 最后修改人 |
| `last_edited_dt` | `BIGINT` | 最后修改时间戳（毫秒） |

> **关于 `embedding vector(1024)`**：带 `embedding` 字段的表在应用启动时（或调用 `POST /api/v1/metadata/reindex`）会由 `DslEmbeddingSeedService` 自动回填向量；未部署本地 Embedding 服务时，检索层会自动降级为关键词匹配，无需手工填写。

---

## 三、Tier 1：核心语义建模表（必填）

### 1. `dsl_entity`（业务实体表）

- **定位与功能**：将底层物理表抽象为面向业务的“实体”（如车间 `workshop`、生产工单 `work_order`），同时承担 **多数据源归属**、**多业务域隔离** 与 **默认时间字段兜底** 三项核心职责。
- **参与环节**：检索召回、DSL 校验、富化主表解析、跨数据源 JOIN 拦截、时间趋势默认字段解析。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `entity_code` | `VARCHAR(64)` | `NOT NULL`, `UNIQUE` | 实体唯一语义编码（如 `work_order`），LLM 在 DSL `entity` 字段中直接引用 |
| `entity_name` | `VARCHAR(128)` | `NOT NULL` | 实体中文/业务展示名（如 `生产工单`） |
| `entity_type` | `VARCHAR(32)` | 默认 `'ENTITY'` | 实体分类标记（如 `ENTITY`、`FACT`、`DIM`），用于元数据管理与扩展 |
| `datasource_code` | `VARCHAR(64)` | 默认 `'default'` | **v0.2.0 新增**：所属业务数据源编码，关联 `dsl_datasource.datasource_code`；`'default'` 指向 `application.yaml` 默认业务库。同一查询涉及多个实体时，富化阶段会强制校验必须属于同一数据源 |
| `domain_code` | `VARCHAR(64)` | 默认 `'default'`, 索引 | **v0.2.0 新增**：所属业务域（如 `manufacturing`、`erp`、`finance`）。配合请求参数 `domain` 隔离检索范围，避免多业务域同名实体串扰 |
| `physical_table` | `VARCHAR(128)` | `NOT NULL` | 对应业务库物理表名（如 `work_orders`，支持带 schema 如 `mes.work_orders`） |
| `primary_key` | `VARCHAR(64)` | 可空 | 物理表主键列名（如 `id`），用于主表标识与关联辅助 |
| `default_time_column` | `VARCHAR(128)` | 可空 | **v0.2.0 新增**：实体的默认日期/时间物理列（如 `order_date`）。当用户问“按月看产量趋势”且 DSL `timeDimension.field` 未显式指定字段时，富化器自动兜底使用该列 |
| `description` | `VARCHAR(500)` | 可空 | 业务含义说明，直接参与 Embedding 向量生成与 Prompt 提示 |
| `embedding` | `vector(1024)` | 可空 | 由 `entity_code + entity_name + description` 自动生成的语义向量 |

---

### 2. `dsl_attribute`（实体属性表）

- **定位与功能**：描述每个实体下可被查询、过滤、排序或明细展示的业务属性，建立“语义属性名 ↔ 物理列名”的确定性映射，杜绝 LLM 幻觉造列名。
- **参与环节**：检索召回、明细列/过滤列/排序列校验、富化物理列替换。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `entity_code` | `VARCHAR(64)` | `NOT NULL`, 联合唯一索引 | 所属实体编码，关联 `dsl_entity.entity_code` |
| `attribute_code` | `VARCHAR(64)` | `NOT NULL`, 联合唯一索引 | 属性语义编码（如 `order_no`、`actual_qty`）；跨实体同名时 DSL 中需用 `entity.attribute` 限定，否则校验器会硬拦截歧义 |
| `attribute_name` | `VARCHAR(128)` | `NOT NULL` | 属性业务名称（如 `工单号`、`实际产量`） |
| `physical_column` | `VARCHAR(128)` | `NOT NULL` | 对应物理列名（如 `order_no`、`status`），富化阶段直接拼装为 `physical_table.physical_column` |
| `data_type` | `VARCHAR(32)` | 可空 | 数据类型标识（如 `varchar`、`int`、`decimal`、`date`、`timestamp`），辅助 Prompt 提示 LLM 构造正确类型的值 |
| `attribute_type` | `VARCHAR(32)` | 默认 `'ATTRIBUTE'` | 属性分类（如 `ATTRIBUTE`、`TIME`、`KEY`） |
| `description` | `VARCHAR(500)` | 可空 | 属性口径与业务解释，用于向量检索与 LLM 理解 |
| `embedding` | `vector(1024)` | 可空 | 属性语义向量 |
| `is_queryable` | `BOOLEAN` | 默认 `TRUE` | 是否允许被用户查询/检索；设为 `FALSE` 可屏蔽敏感字段或纯技术字段 |
| `is_aggregatable` | `BOOLEAN` | 默认 `FALSE` | 标记该数值字段是否适合做聚合计算（元数据治理标记） |

---

### 3. `dsl_relation`（实体关联图 / JOIN 拓扑表）

- **定位与功能**：定义实体之间的有向关联边与确定性 `ON` 条件。当查询同时涉及主实体和关联实体（例如按 `workshop` 查 `work_order` 指标）时，`SemanticDslEnricher` 基于该表执行 **BFS 最短路径寻路** 自动生成多跳 JOIN，LLM 完全无需写 JOIN。
- **参与环节**：DSL 富化阶段自动 JOIN 路径规划与 SQL 翻译。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `relation_code` | `VARCHAR(64)` | `NOT NULL`, `UNIQUE` | 关联关系唯一编码（如 `work_order_to_line`） |
| `source_entity` | `VARCHAR(64)` | `NOT NULL`, 索引 | 起点实体编码（如 `work_order`） |
| `target_entity` | `VARCHAR(64)` | `NOT NULL`, 索引 | 目标实体编码（如 `production_line`） |
| `relation_type` | `VARCHAR(32)` | `NOT NULL` | 关系基数类型：`MANY_TO_ONE`、`ONE_TO_MANY`、`ONE_TO_ONE`、`MANY_TO_MANY` |
| `join_type` | `VARCHAR(32)` | 默认 `'LEFT JOIN'` | SQL 连接方式（如 `LEFT JOIN`、`INNER JOIN`） |
| `join_condition` | `VARCHAR(500)` | `NOT NULL` | 确定性 SQL `ON` 条件表达式（如 `work_orders.line_id = production_lines.id`） |
| `table_alias` | `VARCHAR(64)` | 可空 | **v0.2.0 新增**：目标表可选 SQL 别名（用于自关联或角色扮演维度表场景，留空时默认直接使用目标物理表名） |
| `priority` | `INT` | 默认 `0` | 存在多条可达路径时的优先级权重（值越大越优先，或按实现排序优先选取） |
| `description` | `VARCHAR(500)` | 可空 | 关联业务说明 |

---

### 4. `dsl_metric`（语义指标表）

- **定位与功能**：沉淀企业标准化聚合口径（如“总产量”、“良品率”、“已完工产量”）。LLM 只需输出 `metric_code`，富化器将其替换为经过校验的标准聚合表达式，彻底杜绝口径漂移与分母除零问题。
- **参与环节**：检索召回、DSL 校验、富化表达式重写（含 PG 原生 `FILTER (WHERE ...)` 条件聚合重写）、自动依赖实体 JOIN 推导。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `metric_code` | `VARCHAR(64)` | `NOT NULL`, `UNIQUE` | 指标唯一编码（如 `total_output`、`yield_rate`、`completed_output`），同时作为 SQL `SELECT ... AS` 列别名 |
| `metric_name` | `VARCHAR(128)` | `NOT NULL` | 指标中文业务名（如 `总产量`、`良品率`） |
| `metric_type` | `VARCHAR(32)` | 默认 `'STATISTICS'` | 指标类型：`STATISTICS`（原子统计指标）、`DERIVED`（复合/比率衍生指标） |
| `entity_code` | `VARCHAR(64)` | `NOT NULL`, 索引 | 指标主归属实体（如 `work_order`） |
| `aggregation_type` | `VARCHAR(32)` | 可空 | 聚合类型标识：`SUM`、`COUNT`、`AVG`、`MAX`、`MIN`、`RATIO`、`CUSTOM` |
| `expression` | `VARCHAR(1000)` | `NOT NULL` | 标准 SQL 聚合表达式，建议使用 `表名.列名` 限定，如 `SUM(work_orders.actual_qty)` 或 `ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)` |
| `filter_expression` | `VARCHAR(1000)` | 可空 | **v0.2.0 新增（高价值）**：指标级专属前置过滤条件（如 `work_orders.status = 'COMPLETED'`）。富化器会自动将聚合函数（含 `SUM`、`COUNT(*)`、`COUNT(DISTINCT ...)`、`AVG`、`MAX`、`MIN` 及复合比率表达式）重写为 PostgreSQL 原生 `agg(...) FILTER (WHERE <filter>)`，使**带条件指标与无条件指标可以在同一条 SQL 中并排对比**（例如同时查“总产量”和“已完工产量”）而不污染全局 `WHERE` |
| `dependent_entities` | `VARCHAR(500)` | 可空 | **v0.2.0 新增（替代 `dsl_metric_attribute`）**：逗号分隔的额外依赖实体列表（如 `workshop,production_line`）。当指标表达式跨表引用其他实体字段时声明，富化器会将其与表达式自动扫描出的物理表合并，自动补齐所需 JOIN |
| `unit` | `VARCHAR(32)` | 可空 | 指标展示单位（如 `件`、`%`、`分钟`、`单`） |
| `precision_value` | `INT` | 可空 | 小数保留位数建议（如 `0`、`2`） |
| `result_type` | `VARCHAR(32)` | 默认 `'NUMBER'` | 结果值类型：`NUMBER`、`INTEGER`、`PERCENTAGE`、`CURRENCY`、`DURATION` |
| `polarity` | `VARCHAR(16)` | 默认 `'POSITIVE'` | **v0.4.0 新增**：指标极性方向，用于异常归因与自动诊断判断好坏：`POSITIVE`（越大越好，如总产量、良品率）、`NEGATIVE`（越小越好，如不良数、停机时长）、`NEUTRAL`（中性规模指标，如工单数、设备数） |
| `numerator_expression` | `VARCHAR(500)` | 可空 | **v0.4.0 新增**：比率类指标（`aggregation_type = 'RATIO'`）的分子聚合表达式（如 `SUM(work_orders.good_qty)`），供 `RootCauseAnalysisService` 执行精确一阶「自身变化（Rate）+ 结构变化（Mix）」归因分解 |
| `denominator_expression` | `VARCHAR(500)` | 可空 | **v0.4.0 新增**：比率类指标的分母聚合表达式（如 `SUM(work_orders.actual_qty)`），配合 `numerator_expression` 消除比率直接求平均造成的小样本偏差 |
| `description` | `VARCHAR(500)` | 可空 | 业务口径说明（强烈建议写清分子/分母与业务边界，用于向量召回与 LLM 精准选指标） |
| `embedding` | `vector(1024)` | 可空, HNSW 索引 | 指标语义向量 |

---

## 四、Tier 2：精度、路由与企业治理表（按需配置）

### 5. `dsl_datasource`（PostgreSQL 多业务数据源注册表，v0.2.0 新增）

- **定位与功能**：支持单个 Open Data Agent 实例同时对接多个只读 **PostgreSQL** 业务库（如 MES PG 库 + ERP PG 库），由 `BusinessDataSourceRouter` 动态创建只读 HikariCP 连接池，统一使用 `PostgreSqlTranslator` 翻译。
- **参与环节**：`BusinessDataSourceRouter` 初始化与热重载（`POST /api/v1/metadata/datasources/reload`）、多 PG 库路由、执行限流与超时护栏。
- **最小接入提示**：如果只有 1 个业务库，本表可以保持为空，所有 `datasource_code = 'default'` 的实体自动走 `application.yaml` 中的默认 PostgreSQL 业务数据源。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `datasource_code` | `VARCHAR(64)` | `NOT NULL`, `UNIQUE` | 数据源唯一标识（如 `mes_pg`、`erp_pg`），与 `dsl_entity.datasource_code` 对应 |
| `datasource_name` | `VARCHAR(128)` | `NOT NULL` | 数据源展示名称（如 `MES生产执行库(PG)`、`ERP订单库(PG)`） |
| `dialect` | `VARCHAR(32)` | `NOT NULL`, 默认 `'postgresql'` | SQL 方言，本项目 100% PostgreSQL 原生，仅支持 `postgresql`（兼容别名 `postgres` / `pg`） |
| `jdbc_url` | `VARCHAR(512)` | `NOT NULL` | PostgreSQL JDBC 连接串，**支持 `${ENV_VAR}` 环境变量占位符**（如 `jdbc:postgresql://${ERP_DB_HOST}:5432/erp_db`） |
| `username` | `VARCHAR(128)` | 可空 | 数据库用户名，支持 `${ENV_VAR}` 占位符（强烈建议使用只读账号） |
| `password` | `VARCHAR(256)` | 可空 | 数据库密码，**强烈建议使用 `${ENV_VAR}` 占位符避免明文入库** |
| `driver_class_name` | `VARCHAR(128)` | 可空 | JDBC 驱动类名；留空时默认使用 `org.postgresql.Driver` |
| `read_only` | `BOOLEAN` | 默认 `TRUE` | 连接池只读模式标记（强安全护栏，默认开启） |
| `max_pool_size` | `INT` | 默认 `10` | 该数据源 HikariCP 最大连接数 |
| `statement_timeout_ms` | `INT` | 默认 `10000` | 单条 SQL 执行超时时间（毫秒），防止慢查询拖垮业务库 |
| `max_rows` | `INT` | 默认 `500` | 单次查询最大返回行数上限，防止大结果集 OOM |
| `description` | `VARCHAR(500)` | 可空 | 数据源备注说明 |
| `is_enabled` | `BOOLEAN` | 默认 `TRUE` | 启停开关；设为 `FALSE` 后热重载会立即下线该连接池 |

---

### 6. `dsl_dimension`（语义维度表）

- **定位与功能**：定义可用于 `GROUP BY` 分组分析与下钻对比的业务维度（如 `workshop_name` 车间、`line_name` 产线、`shift` 班次），与 `dsl_attribute` 解耦，可独立控制哪些字段允许参与分组分析。
- **参与环节**：检索召回、维度合法性校验、富化 `SELECT` / `GROUP BY` 展开与自动跨表 JOIN。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `dimension_code` | `VARCHAR(64)` | `NOT NULL`, `UNIQUE` | 维度唯一编码（如 `workshop_name`、`shift`），LLM 在 DSL `dimensions` 中引用 |
| `dimension_name` | `VARCHAR(128)` | `NOT NULL` | 维度中文名称（如 `车间`、`班次`） |
| `entity_code` | `VARCHAR(64)` | `NOT NULL`, 索引 | 维度归属实体（如 `workshop`、`work_order`），用于自动推导与主表之间的 JOIN 路径 |
| `attribute_code` | `VARCHAR(64)` | 可空 | 关联的 `dsl_attribute.attribute_code`（元数据血缘追踪） |
| `dimension_type` | `VARCHAR(32)` | 默认 `'ATTRIBUTE'` | 维度类型：`ATTRIBUTE`（常规属性维度）、`TIME`（时间维度）、`GEO`（地理维度）等 |
| `physical_column` | `VARCHAR(128)` | `NOT NULL` | 对应物理列名（如 `workshop_name`、`status`），富化阶段展开为 `物理表.物理列` |
| `description` | `VARCHAR(500)` | 可空 | 维度说明（可列出主要取值含义以提升召回率） |
| `embedding` | `vector(1024)` | 可空 | 维度语义向量 |
| `is_queryable` | `BOOLEAN` | 默认 `TRUE` | 是否允许被检索和分组查询 |

---

### 7. `dsl_dimension_value`（维度枚举值字典表）

- **定位与功能**：解决**“用户口语值 ↔ 数据库存储编码”不一致**的问题（如用户说“白班”/“已完工”/“故障”，数据库存的是 `'DAY'`/`'COMPLETED'`/`'FAULT'`），大幅减少 `WHERE` 条件值写错导致的查空结果。
- **参与环节**：检索召回（作为枚举值提示注入 Prompt），辅助 LLM 直接填写标准 `physical_value`。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `dimension_code` | `VARCHAR(64)` | `NOT NULL`, 联合唯一索引 | 所属维度编码，关联 `dsl_dimension.dimension_code` |
| `value_code` | `VARCHAR(64)` | `NOT NULL`, 联合唯一索引 | 枚举值逻辑编码（通常与 `physical_value` 一致，如 `COMPLETED`） |
| `value_name` | `VARCHAR(128)` | `NOT NULL` | 业务展示名称/口语称呼（如 `已完工`、`白班`、`东厂区`） |
| `physical_value` | `VARCHAR(128)` | `NOT NULL` | 数据库表中实际存储的字面值（如 `COMPLETED`、`DAY`、`EAST_PLANT`） |
| `description` | `VARCHAR(500)` | 可空 | 枚举含义补充说明 |
| `embedding` | `vector(1024)` | 可空 | 枚举值语义向量（支持通过“已延期”反查到 `order_status.DELAYED`） |

---

### 8. `dsl_metric_dimension`（指标-维度兼容性约束表）

- **定位与功能**：治理型元数据表，定义某个指标允许按哪些维度拆分（白名单）以及哪些维度是必填项，防止无意义的跨粒度组合（例如把设备级静态属性与不可拆分的汇总指标强行组合）。
- **参与环节**：`SemanticDslValidator` 校验阶段：
  - `is_required = TRUE`：任何时候缺少必填维度都会**强制拦截**；
  - 维度白名单：通过配置 `dsl.validator.strict-metric-dimension` 控制（默认 `false` 宽松模式，设为 `true` 时开启严格白名单拦截）。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `metric_code` | `VARCHAR(64)` | `NOT NULL`, 联合唯一索引 | 指标编码，关联 `dsl_metric.metric_code` |
| `dimension_code` | `VARCHAR(64)` | `NOT NULL`, 联合唯一索引 | 维度编码，关联 `dsl_dimension.dimension_code` |
| `relation_type` | `VARCHAR(32)` | 默认 `'GROUP'` | 允许的组合方式：`GROUP`（可分组）、`FILTER`（仅可过滤） |
| `description` | `VARCHAR(500)` | 可空 | 业务约束原因说明 |
| `is_required` | `BOOLEAN` | 默认 `FALSE` | 是否为该指标的**必填维度**（如多币种财务指标必须带上 `currency` 维度） |

---

### 9. `dsl_filter`（系统过滤 / 命名业务规则 / 行级权限表，v0.2.0 全面激活）

- **定位与功能**：通过 `filter_scope` 一表承担三种企业级确定性过滤能力，确保复杂业务口径和权限控制**永远由代码确定性注入，不依赖 LLM 记忆**：
  1. **`SYSTEM`（系统级强制过滤）**：查询涉及对应实体时自动无条件追加到 `WHERE`（例如 `work_orders.is_deleted = FALSE` 或排除测试数据）。
  2. **`NAMED`（命名业务规则）**：把高频复杂业务条件固化成命名规则（如 `abnormal_work_order` = “延期或停机 ≥ 60 分钟”），通过向量/关键词召回给 LLM，LLM 只需在 DSL `presetFilters` 中引用 `filter_code`，富化器自动展开确定性表达式。
  3. **`ROW_PERMISSION`（行级数据权限 RLS）**：支持 `:user.<key>` 参数化占位符（如 `workshops.plant_area = :user.plantArea`），由 HTTP 请求头（`X-User-Context` / `X-User-Tenant` / `X-User-Plant-Area` / `X-User-Department`）传入，富化器编译为 **JDBC `?` 参数绑定**（防 SQL 注入），且当上下文缺失对应 key 时执行 **fail-closed 强制阻断**。
- **参与环节**：`NAMED` 参与检索与校验；`SYSTEM` / `NAMED` / `ROW_PERMISSION` 全部在 `SemanticDslEnricher` 中确定性注入 `WHERE` 与绑定参数。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `filter_code` | `VARCHAR(64)` | `NOT NULL`, `UNIQUE` | 过滤规则唯一编码（如 `abnormal_work_order`、`rls_plant_area`） |
| `filter_name` | `VARCHAR(128)` | 可空 | 业务规则名称（如 `异常工单`、`厂区行级权限`） |
| `entity_code` | `VARCHAR(64)` | `NOT NULL`, 索引 | 规则绑定的目标实体；`SYSTEM` 和 `ROW_PERMISSION` 在查询触及该实体时自动生效 |
| `attribute_code` | `VARCHAR(64)` | 可空 | 主要关联属性编码（元数据说明用） |
| `operator_type` | `VARCHAR(32)` | 可空 | 操作符分类标记（如 `EQ`、`IN`、`EXPR`） |
| `filter_scope` | `VARCHAR(32)` | 默认 `'NAMED'`, 索引 | **v0.2.0 新增核心字段**：规则作用域，取值为 `SYSTEM`、`NAMED`、`ROW_PERMISSION` |
| `expression` | `VARCHAR(1000)` | `NOT NULL` | 确定性 SQL 条件表达式（如 `work_orders.status = 'DELAYED' OR work_orders.downtime_minutes >= 60`；RLS 规则支持 `:user.plantArea` 占位符） |
| `description` | `VARCHAR(500)` | 可空 | 业务规则详细描述（`NAMED` 规则强依赖此字段做语义召回） |
| `embedding` | `vector(1024)` | 可空 | **v0.2.0 新增**：`NAMED` 规则的语义向量 |
| `is_system` | `BOOLEAN` | 默认 `FALSE` | 历史兼容字段（与 `filter_scope = 'SYSTEM'` 等效，推荐统一使用 `filter_scope`） |

---

### 10. `dsl_synonym`（业务同义词词典表）

- **定位与功能**：解决业务黑话、别名、缩写与标准元数据编码之间的语义鸿沟（如用户说“直通率 / FPY / 合格率” → 精准映射到指标 `yield_rate`；说“次品 / 废品” → 映射到 `total_defect_qty`）。
- **参与环节**：检索阶段参与同义词召回，并将映射结果以「同义词提示」直接注入候选上下文。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `synonym_text` | `VARCHAR(128)` | `NOT NULL`, 索引 + 联合唯一索引 | 用户口语词/业务别名/英文缩写（如 `FPY`、`直通率`、`停线时间`） |
| `object_type` | `VARCHAR(32)` | `NOT NULL`, 联合唯一索引 | 目标元数据对象类型：`ENTITY`、`METRIC`、`DIMENSION`、`ATTRIBUTE`、`FILTER` |
| `object_code` | `VARCHAR(64)` | `NOT NULL`, 索引 + 联合唯一索引 | 目标元数据编码（如 `yield_rate`、`total_downtime`） |
| `standard_name` | `VARCHAR(128)` | 可空 | 目标对象的标准中文名称（如 `良品率`），用于在 Prompt 中可读展示 |
| `description` | `VARCHAR(500)` | 可空 | 同义词场景补充说明 |
| `embedding` | `vector(1024)` | 可空 | 同义词语义向量 |

---

## 五、Tier 3：准确率自进化飞轮表（v0.2.0 新增）

### 11. `dsl_golden_case`（黄金范例库 / 动态 Few-Shot 表）

- **定位与功能**：沉淀经过验证的 **`自然语言问题 → 标准 SemanticQueryDSL`** 范例对。每次查询时，`DslRetriever` 会召回最相似的 Top-K Golden Case 作为动态 Few-Shot 注入 Prompt，显著提升复杂口径与时间趋势查询的首次生成准确率。
- **参与环节**：检索阶段动态 Few-Shot 召回；管理接口 `GET/POST /api/v1/metadata/golden-cases` 与 Bad Case 审核晋升写入。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `case_code` | `VARCHAR(64)` | `NOT NULL`, `UNIQUE` | 范例唯一编码（如 `gc_daily_output_yield_trend`） |
| `question` | `TEXT` | `NOT NULL` | 典型用户提问（用于语义相似度匹配与 Few-Shot 展示） |
| `intent` | `VARCHAR(32)` | 可空 | 对应查询意图（如 `METRIC_QUERY`、`DIMENSION_ANALYSIS`、`DETAIL_QUERY`、`FILTER_QUERY`） |
| `dsl_json` | `TEXT` | `NOT NULL` | 经人工/系统校验通过的标准 `SemanticQueryDSL` JSON 字符串 |
| `description` | `VARCHAR(500)` | 可空 | 范例设计意图或业务要点说明 |
| `source` | `VARCHAR(32)` | 默认 `'MANUAL'` | 范例来源：`MANUAL`（人工预置）、`PROMOTED_BAD_CASE`（由 Bad Case 修正晋升） |
| `embedding` | `vector(1024)` | 可空 | 问题语义向量，用于 Top-K 动态 Few-Shot 向量召回 |

---

### 12. `dsl_bad_case`（失败案例沉淀与审核工单表）

- **定位与功能**：自动捕获整个 NL2DSL2SQL 链路中的所有异常样本，形成“**自动捕获 → 人工定位修正 → 校验器把关 → 一键晋升 Golden Case**”的数据飞轮。
- **参与环节**：
  - **自动写入**：当 `validate_dsl` / `enrich_dsl` / `translate_sql` / `review_sql` / `execute_sql` 任一环节失败，或用户在 HITL 审批中拒绝执行 SQL（`HITL_DENIED`）时，由 `BadCaseService` 自动异步入库；
  - **人工审核**：通过 `GET /api/v1/metadata/bad-cases` 查看待处理案例，调用 `POST /api/v1/metadata/bad-cases/{id}/promote` 提交修正后的 DSL（后端会先跑一遍 `SemanticDslValidator`，校验通过后自动写入 `dsl_golden_case` 并生成向量），或调用 `POST /api/v1/metadata/bad-cases/{id}/dismiss` 忽略无效案例。

| 字段名 | 类型 / 默认值 | 约束 / 索引 | 作用与填写说明 |
|---|---|---|---|
| `id` | `BIGSERIAL` | `PRIMARY KEY` | 自增工单主键 |
| `session_id` | `VARCHAR(64)` | 可空 | 触发该失败案例的会话 ID，便于关联追踪排查 |
| `question` | `TEXT` | `NOT NULL` | 用户的原始问题 |
| `intent` | `VARCHAR(32)` | 可空 | 当时识别出的查询意图 |
| `dsl_json` | `TEXT` | 可空 | 当时 LLM 生成的原始 `SemanticQueryDSL` JSON（若有） |
| `generated_sql` | `TEXT` | 可空 | 当时翻译生成的 SQL（若有） |
| `failure_stage` | `VARCHAR(32)` | `NOT NULL` | 失败环节标识：`VALIDATE`、`ENRICH`、`TRANSLATE`、`REVIEW`、`EXECUTE`、`HITL_DENIED` 等 |
| `failure_reason` | `TEXT` | 可空 | 具体报错信息或拒绝原因 |
| `status` | `VARCHAR(32)` | `NOT NULL`, 默认 `'PENDING'`, 复合索引 | 审核流转状态：`PENDING`（待审核）、`PROMOTED`（已修正并晋升为 Golden Case）、`DISMISSED`（已忽略） |
| `corrected_dsl` | `TEXT` | 可空 | 人工审核时填写的正确 `SemanticQueryDSL` JSON |
| `reviewed_by` | `VARCHAR(64)` | 可空 | 审核人标识 |
| `reviewed_at` | `TIMESTAMPTZ` | 可空 | 审核处理时间 |
| `created_at` | `TIMESTAMPTZ` | `NOT NULL`, 默认 `now()` | 案例捕获入库时间 |

---

## 六、实战建模速查与避坑指南

### 1. 接入新业务场景的最小闭环步骤
1. **第一步（必填 4 表）**：录入 `dsl_entity`（配好 `physical_table`、`default_time_column`、`domain_code`）→ `dsl_attribute` → `dsl_relation` → `dsl_metric`。
2. **第二步（提准 4 表）**：录入常用分组 `dsl_dimension`、编码类枚举 `dsl_dimension_value`、业务黑话 `dsl_synonym`、高频复杂过滤口径 `dsl_filter (NAMED)`。
3. **第三步（飞轮闭环）**：按核心业务场景预置 5~10 条 `dsl_golden_case`，调用 `POST /api/v1/metadata/reindex` 刷新向量索引；上线后定期审核 `dsl_bad_case` 持续晋升。

### 3. pgvector HNSW 索引与多维度 Embedding 切换（v0.5.0 新增）

自 `v0.5.0` 起，所有 **8 张语义向量表**（`dsl_entity`、`dsl_attribute`、`dsl_metric`、`dsl_dimension`、`dsl_dimension_value`、`dsl_filter`、`dsl_synonym`、`dsl_golden_case`）与长期记忆表 `memory_session_summary` 均默认创建 pgvector **HNSW 余弦距离索引**（`USING hnsw (embedding vector_cosine_ops)`），使 `<=>` 向量召回在数万级元数据规模下保持亚毫秒级响应。

- 新建库通过 `docker/initdb/01_schema_metadata.sql` 与 `02_schema_memory.sql` 自动建索引；
- 存量升级执行幂等脚本 `docker/migrations/v0.5.0_upgrade.sql` 即可无损补齐所有 HNSW 索引。

**切换 Embedding 模型维度（768 / 1024 / 1536）**：
默认表结构为 `vector(1024)`（适配 `BAAI/bge-m3`）。如果你使用 768 维（如 `bge-base`、`nomic-embed-text`）或 1536 维（如 OpenAI `text-embedding-3-small`）模型：
1. 参考 [docker/migrations/v0.5.0_upgrade.sql](../docker/migrations/v0.5.0_upgrade.sql) 底部注释模板，先删除旧 HNSW 索引、将 9 张表的向量列 `ALTER COLUMN ... TYPE vector(<DIM>) USING NULL`，再重建 HNSW 索引；
2. 更新 `.env` 中的 `EMBEDDING_MODEL` 并调用 `POST /api/v1/metadata/reindex?force=true` 重新生成全部向量。

### 4. 声明式 YAML 语义模型（Semantic Model as Code）

从 `v0.5.0` 起，不再强制手写 `INSERT INTO data_agent.dsl_*` SQL：你可以直接在 Git 中维护一份声明式 YAML 文件（参见 [examples/semantic-model-manufacturing.yaml](../examples/semantic-model-manufacturing.yaml)），通过 `POST /api/v1/metadata/yaml/validate` 校验并通过 `POST /api/v1/metadata/yaml/apply` 幂等同步至 `data_agent` 元数据库。

---

### 2. 三个高频设计区分（避免用混）

| 容易混淆的概念 | 正确选型原则 |
|---|---|
| **`dsl_metric.filter_expression` vs `dsl_filter (NAMED)`** | 仅作用于**单个指标**（需要和无条件指标同屏对比，如“总产量 vs 已完工产量”）→ 填 `dsl_metric.filter_expression`（编译为 PG 原生 `FILTER (WHERE ...)`）；作用于**整条查询全局范围**（如“查异常工单明细/异常工单数量”）→ 填 `dsl_filter (filter_scope = 'NAMED')`（编译为全局 `WHERE`）。 |
| **`dsl_attribute` vs `dsl_dimension`** | 所有需要查明细、过滤、排序的列都应进 `dsl_attribute`；只有允许参与 `GROUP BY` 聚合分组、或需要关联 `dsl_dimension_value` 枚举字典的字段才进 `dsl_dimension`。 |
| **跨库查询边界** | 同一个 `datasource_code` 下的多张表可通过 `dsl_relation` 自动多跳 JOIN；不同 `datasource_code`（例如 MES PG 库与 ERP PG 库）的实体**不允许**单条 SQL 直接 JOIN，富化器会明确报错拦截。 |
