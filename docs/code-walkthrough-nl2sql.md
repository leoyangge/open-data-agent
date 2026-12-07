# Open Data Agent (`v0.4.0`) 源码全链路精读指南（小白友好版）

> **阅读目标**：带你顺着一个真实问题的生命周期，从 `Controller` 入口一路走到数据库执行并返回结果，搞清楚**每一段代码在哪里、在干什么、以及它为什么必须存在**。

---

## 0. 先用 3 分钟看懂全局：为什么要做 NL → DSL → SQL？

假设你是工厂厂长，问系统一句话：
> **「按车间对比总产量和良品率」**

### 如果用传统的“原始 Text-to-SQL”会怎样？
把数据库建表语句全塞给大模型，让它直接吐一条 SQL 字符串执行。痛点很明显：
1. **表名/字段幻觉**：大模型经常瞎编字段名，或者漏写多表关联（`work_orders` 要跳两张表才能连到 `workshops`）。
2. **口径不统一**：每个人问“良品率”，模型有时写 `good/planned`，有时写 `good/actual`，今天和明天算出来不一样。
3. **关联扇出算错数**：一不小心把 1:N 的子表 JOIN 进来，`SUM(actual_qty)` 直接翻倍。
4. **安全隐患**：万一用户在问题里夹带恶意诱导，大模型可能写出越权查表甚至修改数据的 SQL。

### Open Data Agent 的解法：给大模型一张“菜单”，由 Java 编译器写 SQL
可以把它想象成**餐厅点菜**：
- **大模型（点菜员）**：只负责听懂顾客的话，从我们给它的「语义菜单」（指标、维度、实体）里勾出结构化的点菜单——也就是 **`SemanticQueryDSL`**（纯业务 JSON，不含任何表名、列名、SQL）。
- **Java 语义引擎（后厨编译器）**：拿到点菜单后，由**100% 确定性的 Java 代码**完成规则校验、找表路径、补全 JOIN、注入过滤条件、翻译参数化 SQL、语法树安全审计、`EXPLAIN` 预演，最后放到只读连接池执行。

### 全链路流程图

```mermaid
flowchart TD
    U["用户提问: 按车间对比总产量和良品率"] --> C["① DataAgentController<br/>GET /api/v1/chat (SSE 流式入口)"]
    C --> S["② DataAgentServiceImpl<br/>模型路由 + 长期记忆 + 创建 Host Agent"]
    S --> H["③ Host Agent (LLM 第1次调用)<br/>理解问题，决定调用 call_sql_agent"]
    H --> R["④ A2aSqlHitlRunner<br/>追问改写(QueryPreprocessor) + 调度管线"]

    R --> P1["⑤ Stage 1: SemanticQueryPipeline.prepare()<br/>意图识别 + 混合RRF检索 + 模糊澄清 (0 LLM优先)"]
    P1 --> P2["⑥ Stage 2: SemanticQueryPipeline.compileWithRetry()<br/>LLM 第2次调用生成 SemanticQueryDSL<br/>↓<br/>校验 → 富化(BFS JOIN) → 翻译SQL → AST白名单 → PG EXPLAIN<br/>(失败自动带报错重试，最多3轮)"]
    P2 --> Plan["生成不可变 CompiledQueryPlan"]

    Plan --> HITL{"⑦ Stage 3: 智能 HITL 风险评估<br/>EXPLAIN代价/行数/JOIN数"}
    HITL -->|低风险| Auto["自动放行"]
    HITL -->|高风险| Wait["挂起等待用户点击<br/>POST /api/v1/chat/confirm"]
    Wait -->|批准| Auto
    Wait -->|拒绝/超时| Cancel["终止并记录 BadCase"]

    Auto --> Exec["⑧ Stage 4: SqlExecuteTool<br/>只读连接池参数化执行 SELECT"]
    Exec --> Emit["SSE直出 [QUERY_RESULT_JSON]<br/>前端渲染图表/表格/CSV + 写Redis快照"]
    Emit --> Final["⑨ Host Agent (LLM 第3次调用)<br/>结合前30行样本输出精炼中文结论"]
```

> **核心数字**：v0.4.0 瘦身后，一次普通问数通常只需要 **3 次 LLM 调用**（Host 派发 1 次 + DSL 生成 1 次 + Host 总结 1 次），其余检索、校验、找表、拼 SQL、安全检查、预检、执行全部是毫秒级 Java 确定性逻辑。

---

## 第 1 站：Controller 入口 — 接住用户的提问

- **核心文件**：`src/main/java/io/opendataagent/controller/DataAgentController.java`

### 1.1 流式问数接口 `GET /api/v1/chat`
```java
@GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<String> chat(ChatRequest request, HttpServletRequest httpRequest) {
    return dataAgentService.chat(
            request.getSessionId(),
            request.getUserId(),
            request.getQuestion(),
            request.getDomain(),
            extractUserContext(httpRequest));
}
```

**为什么这样设计（存在的作用）？**
1. **为什么返回 `Flux<String>` + `text/event-stream`（SSE）而不是普通的 `String`？**
   - 问数链路包含大模型推理、数据库预检、甚至可能停下来等人工审批（最长 5 分钟）。如果用普通 HTTP 同步返回，浏览器早超时了，用户也只能干等白屏。
   - SSE（Server-Sent Events）允许服务端像“打字机”一样源源不断把进度、待审批 SQL 卡片、图表 JSON、最终回答实时推给前端页面（`static/index.html`）。
2. **`extractUserContext(httpRequest)` 是干什么的？**
   - 从请求头提取 `X-User-Context` / `X-User-Tenant` / `X-User-Plant-Area` 等上下文参数，作为后续行级权限（RLS，如 `:user.plantArea`）的绑定数据源（预留给下游业务系统网关透传）。

### 1.2 人工确认接口 `POST /api/v1/chat/confirm`
```java
@PostMapping(value = "/chat/confirm", ...)
public ConfirmResponse confirm(@RequestBody ConfirmRequest request) {
    return dataAgentService.confirm(request);
}
```
- 当系统判定某条 SQL 风险较高（如全表扫描、大明细导出）时，SSE 流会推送一张待审批卡片并**暂停等待**；用户在页面点击“批准”或“拒绝”时，前端就会发第二个请求到这个接口，去唤醒暂停中的查询线程（详见第 7 站）。

---

## 第 2 站：Service 编排层 — 准备模型、记忆与双通道 SSE

- **核心文件**：`src/main/java/io/opendataagent/service/impl/DataAgentServiceImpl.java`
- **配合类**：
  - `agent/A2aHostModelRouter.java`（大小模型路由）
  - `agent/DynamicRoutingChatModel.java`（动态模型代理）
  - `agent/A2aHostAgentFactory.java`（创建 Host Agent）
  - `agent/A2aHostChatContext.java`（单次请求上下文与 SSE 桥接槽）
  - `memory/MemoryProfileService.java`（读取用户长期画像与历史摘要）

### 这段代码按顺序干了 5 件事：

1. **生成/归一 `sessionId` 和 `userId`，开启链路追踪（Trace）**
   - 调用 `traceRecorder.start(sid, trimmed)`，后续每一步耗时、用了什么模型、生成的 SQL、是否审批通过，都会记到 `HostTraceRecord`，方便你在 `/api/v1/traces/{sessionId}` 排障。
2. **问题复杂度分流（`modelRouter.route(trimmed)`）**
   - `QuestionComplexityClassifier` 根据问句长度和关键词（如“总数”走 `fast` 模型，“对比/同比/明细”走 `strong` 模型）决定本轮用哪个档位的模型，在保证准确率的同时省钱提速。
3. **拼接长期记忆进系统提示词（`buildHostSystemPrompt`）**
   - 从 PostgreSQL 读取该用户的长期偏好画像（`memory_user_profile`）以及语义最相关的历史会话摘要（`memory_session_summary`），拼进 Host 的 System Prompt，让系统记住用户常用口径。
4. **合并三条响应式流（极其关键的一行代码）**：
   ```java
   Flux<String> bridgeFlux = hostCtx.getSseSink().asFlux();
   Flux<String> head = Flux.just("sessionId: " + sid + "\n", ...);
   return Flux.merge(head, agentFlux, bridgeFlux) ...
   ```
   - **小白容易困惑：为什么要有 `bridgeFlux`？**
   - 因为 `agentFlux` 只输出 Host Agent 自己说的话；而 SQL 审批卡片（`[SQL确认待审批]`）和结构化图表数据（`[QUERY_RESULT_JSON]`）是在工具内部（`A2aSqlHitlRunner`）产生的。通过 `hostCtx.getSseSink()` 这个“侧边水管”，工具内部可以直接把图表 JSON 和审批卡片实时塞进同一个 SSE 流里推给前端，**不需要绕路让大模型复述一遍**（既省 token，又避免大模型把数字抄错）。
5. **收尾清理与记忆归档（`doFinally`）**：
   - 如果用户中途关掉网页（`CANCEL`），自动调用 `confirmRegistry.invalidateSession(sid)` 作废挂起的审批，避免后台线程死等 5 分钟造成内存泄漏。
   - 正常结束时调用 `queryPreprocessor.rememberTurn(...)`，把本轮问答和最终 DSL 存入 Redis 快照并异步归档到 PG 表 `memory_session_archive`。

---

## 第 3 站：Host Agent — 听懂意图、拆解任务、调度工具

- **核心文件**：
  - `src/main/java/io/opendataagent/agent/A2aHostPrompt.java`（总控提示词）
  - `src/main/java/io/opendataagent/agent/A2aRemoteAgentTools.java`（挂载给 Host 的工具）

### Host Agent 手里有 3 把工具：
| 工具名 | 什么时候被 Host 调用 | 底层实现 |
|---|---|---|
| `call_sql_agent(query)` | 所有查数类问题（统计、对比、趋势、同环比、明细、排名） | 本地直调 `A2aSqlHitlRunner.run()` |
| `analyze_root_cause(...)` | 问「为什么下降/偏低/异常升高」等归因问题 | 直调 `RootCauseAnalysisService.analyze()` |
| `call_external_agent(query)` | 查公司制度/SOP 文档（需配置启用外部 A2A 服务） | 通过 A2A 协议调用远程 Agent |

**为什么不让 Controller 直接调 SQL 管线，而要多包一层 Host Agent？**
1. **处理复合问题**：比如用户一口气问「查一下冲压车间总产量，再看看为什么焊装车间良率下降」，Host 可以把问题拆成 2 个子任务，分别调 `call_sql_agent` 和 `analyze_root_cause`，最后汇总成一个完整回答。
2. **自然处理寒暄与澄清**：问「你好」直接礼貌回复，不惊动数据库；子管线返回口径澄清选项时，Host 用自然语言引导用户选择。
3. **结合前文对话**：Host 通过 `SpringRedisAgentStateStore` 托管多轮对话历史，能自然衔接上下文。

> 这里发生了 **第 1 次 LLM 调用**：Host 看到问题「按车间对比总产量和良品率」，决定发出 tool call：`call_sql_agent("按车间对比总产量和良品率")`。

---

## 第 4 站：多轮追问改写 — 听懂「那夜班呢？」

进入 `A2aSqlHitlRunner.run(query, hostCtx, timeoutMs)`（`agent/A2aSqlHitlRunner.java`）后，第一行核心逻辑是：
```java
String effectiveQuery = queryPreprocessor.preprocess(sid, uid, query);
```
- **核心文件**：
  - `src/main/java/io/opendataagent/memory/QueryPreprocessor.java`
  - `src/main/java/io/opendataagent/memory/QueryContextRewriter.java`
  - `src/main/java/io/opendataagent/memory/impl/RedisSessionSnapshotStore.java`

**它解决什么问题？**
- 第一轮你问：「按车间对比总产量和良品率」（系统把这轮生成的 DSL 存进 Redis 的 3 轮快照栈）。
- 第二轮你只说了一句：「那夜班呢？」
- 如果直接拿「那夜班呢？」去检索元数据，系统根本不知道你要查什么指标！
- `QueryContextRewriter` 先用轻量规则判断这句是不是**依赖上文的追问**：
  - 如果是自包含问句（如「按车间对比总产量和良品率」），**0 次 LLM 调用，直接原样放行**。
  - 如果是残缺追问（如「那夜班呢？」）且 Redis 里有前序快照，就调一次 Fast LLM 结合上一轮 DSL 改写成完整问句：「**按车间对比夜班的总产量和良品率**」。

---

## 第 5 站：Stage 1 准备阶段 — 意图分类、混合检索与模糊澄清

`A2aSqlHitlRunner` 调用核心管线的第一阶段：
```java
prepared = pipeline.prepare(effectiveQuery, hostCtx.getDomainCode(), sqlSession);
```
- **核心文件**：`src/main/java/io/opendataagent/semantic/pipeline/SemanticQueryPipeline.java`

`prepare()` 内部连续做 3 件事（正常情况下 **0 次 LLM 调用**）：

### 5.1 意图分类（`IntentTool` + `RuleIntentClassifier`）
- **文件**：`tools/IntentTool.java`、`semantic/intent/RuleIntentClassifier.java`
- **作用**：把问题归入 4 种意图之一：
  - `METRIC_QUERY`（查指标汇总值，如「总产量是多少」）
  - `DIMENSION_ANALYSIS`（按维度对比/趋势/排名，如「按车间对比……」）
  - `DETAIL_QUERY`（列出明细行，如「列出已延期的工单明细」）
  - `NON_BUSINESS`（闲聊寒暄 → 直接短路返回，不再查元数据和数据库）
- **设计巧思**：先走 `RuleIntentClassifier` 正则规则（毫秒级、免费），只有规则拿不准时才兜底调一次 LLM。

### 5.2 混合 RRF 元数据检索（`DslRetriever`）
- **文件**：`tools/DslRetriever.java`
- **问题背景**：生产环境的业务库可能有几十张表、几百个指标和维度，全部塞进 Prompt 既贵又会让模型眼花缭乱。所以必须先“挑出跟当前问题最相关的候选子集”。
- **v0.4.0 混合检索怎么做（为什么这么强）**：
  1. **向量召回（语义理解）**：把问句转成 1024 维向量，用 PostgreSQL `pgvector` 在 `dsl_metric`、`dsl_dimension`、`dsl_entity`、`dsl_synonym`、`dsl_filter`、`dsl_golden_case` 表中按余弦相似度搜 Top-N。
  2. **词法 + 枚举值精确命中（防长句稀释）**：每次查询**同时**扫描字面匹配——包括指标名、维度名、同义词（如「良率」→ `yield_rate`）、命名规则（如「异常工单」→ `abnormal_work_order`），**以及维度枚举值 `dsl_dimension_value`**（例如问句里出现「白班」「冲压车间」「东厂区」，直接把对应的 `shift`、`workshop_name`、`plant_area` 维度提权拉进候选集！）。
  3. **RRF（倒排融合）排序**：把向量排名和词法排名按 `1 / (60 + rank)` 融合，并对字面精确命中的编码加权，最后截断为 Top-K（默认最多 5 个指标、8 个维度）。
  4. **桥接实体自动补全（`collectBridgeEntities`）**：
     - 举个关键例子：我们的例子选中了指标 `total_output`（在 `work_order` 表）和维度 `workshop_name`（在 `workshop` 表）。
     - 它们之间没有直接外键！必须经过中间表 `production_line`（`work_order → production_line → workshop`）。
     - `DslRetriever` 会自动在关系图上跑一次 BFS，把中间桥接实体 `production_line` 及其属性、过滤规则一并拉进候选集 `DslCandidate`！

### 5.3 构建 LLM 菜单（`CandidateContextTool`）+ 模糊澄清（`QueryClarificationService`）
- **`CandidateContextTool.java`**：把 `DslCandidate` 格式化成一段人类和大模型都极易读懂的文本（包含：可用指标、可用维度、可用实体、维度枚举值映射、同义词提示、可用属性、命名业务规则、以及相似的 `Golden Case` 历史范例）。
- **`QueryClarificationService.java`**：检查是否存在真实口径歧义。例如用户只说了「查产量」，而候选里有「总产量 / 已完工产量 / 良品产量」三个口径相近的指标且都没精确点名，系统会在这里**直接拦下并反问用户选哪一个**，不盲猜乱查。

---

## 第 6 站：Stage 2 核心编译闭环 — 从 DSL 到不可变 SQL 计划

这是整个项目**技术含金量最高**的一站！代码在 `SemanticQueryPipeline.compileWithRetry(...)`：

```text
最多循环 3 次（默认 dsl.pipeline.max-compile-attempts=3）：
  ① DslGenerationTool    → 调 LLM 生成 SemanticQueryDSL JSON
  ② SemanticDslValidator → 12 项语义规则确定性校验
  ③ SemanticDslEnricher  → 语义编码转物理表/列 + BFS JOIN + 扇出防护 + 注入系统/RLS过滤
  ④ PostgreSqlTranslator → 确定性拼接参数化 SQL + JDBC 参数列表
  ⑤ SqlSafetyValidator   → JSqlParser AST 只读与函数/表名白名单审计
  ⑥ SqlExecuteTool.explainSql() → 真实连 PG 执行 EXPLAIN (FORMAT JSON) 预演
  （任意一步失败 → 异步记入 BadCase 表 → 把精确报错回喂给第 ① 步重试！）
  全部通过 → 封装为不可变 CompiledQueryPlan
```

下面逐个拆解这 6 个齿轮为什么必须存在：

### 6.1 生成结构化 DSL（`DslGenerationTool`）
- **文件**：`tools/DslGenerationTool.java`、`semantic/prompt/SemanticPromptTemplates.java`
- **第 2 次 LLM 调用**发生在这里（低温 `temperature=0.2`，追求稳定不发散）。
- 给大模型的输入 = 系统提示词（DSL JSON 规范） + 当前日期 + 用户问题 + 意图 + 第 5 站拼好的候选元数据菜单（如果是重试轮次，还会附上**上一次失败的 DSL 和精确报错原因**）。
- 大模型为我们的示例产出如下 `SemanticQueryDSL` JSON：
  ```json
  {
    "metrics": ["total_output", "yield_rate"],
    "entity": "work_order",
    "dimensions": ["workshop_name"],
    "orderBy": [{"field": "total_output", "direction": "DESC"}]
  }
  ```
- **注意边界**：大模型输出到这里就结束了！它**不知道**物理表叫 `work_orders` 还是 `workshops`，也不知道怎么 JOIN，更碰不到后面的 SQL。

### 6.2 确定性规则校验（`SemanticDslValidator`）
- **文件**：`semantic/validator/SemanticDslValidator.java`
- **作用**：在翻译 SQL 之前，先抓出大模型可能犯的 12 类逻辑错误：
  - 指标/实体/维度编码是不是大模型瞎编的（不在元数据表中）？
  - 多指标或 `HAVING` 指标是否属于同一个主实体？
  - 聚合查询里 `orderBy` 字段是否出现在已选指标或分组维度中（避免 PG 报错 `must appear in GROUP BY`）？
  - 跨表同名字段（比如 `status` 同时存在于工单、产线、设备表）有没有用 `entity.attribute` 消歧？
  - 枚举过滤值（比如 `shift = 'MIDNIGHT'`）是不是非法值？
  - `strict-metric-dimension` 开启时，指标与维度是否在 `dsl_metric_dimension` 白名单里兼容？
- 只要有一项不通过，直接返回清晰的中文报错列表，进入下一轮自动修正！

### 6.3 语义富化与物理映射（`SemanticDslEnricher`）
- **文件**：`semantic/enricher/SemanticDslEnricher.java`、`semantic/enricher/SqlParameterCoercer.java`
- **作用**：把纯业务的 `SemanticQueryDSL` 翻译成带物理表、物理列、JOIN 路径和参数占位符的 `EnrichedQueryDSL`。内部完成了 5 件硬核工作：
  1. **指标表达式重写**：
     - 读取 `dsl_metric.expression`（如 `SUM(work_orders.actual_qty)`）。
     - 如果指标配有 `filter_expression`（如 `completed_output` 要求 `work_orders.status = 'COMPLETED'`），自动重写成 PG 原生高效语法 `SUM(work_orders.actual_qty) FILTER (WHERE work_orders.status = 'COMPLETED')`。
  2. **BFS 最短 JOIN 路径 + 1:N 扇出防护（`ensureJoinsForEntity` / `findRelationPath`）**：
     - 根据 `dsl_relation` 关系图做广度优先搜索（BFS），自动找到 `work_order → production_line → workshop` 这条 2 跳最短路径，生成两条 `LEFT JOIN`。
     - **什么是扇出防护（Fan-out Guard）？** 假设主实体是「车间」（1 条记录），你要查「车间预算总和（SUM）」，却误按「产线」（1 个车间有 3 条产线，1:N 关系）去关联。一旦 JOIN，车间的 1 行会裂变成 3 行，预算总和直接翻 3 倍！`isFanOutSensitiveMetric` 检测到 `SUM/COUNT/AVG` 指标要走 `1:N` 边时，会**主动熔断报错**，杜绝静默算错数。
  3. **过滤条件与参数类型强转（`SqlParameterCoercer`）**：
     - 把所有用户输入值统一替换成 `?` 占位符，并根据元数据字段的 `data_type`（`int`/`decimal`/`date`/`boolean`）把字符串转成严格的 Java JDBC 类型（PostgreSQL 驱动对类型很严格，把 `"100"` 当 `String` 绑给 `INT` 列会报错）。
  4. **相对时间与同环比预扩（`enrichTimeRange` / `enrichComparison`）**：
     - 把 `LAST_7_DAYS` / `THIS_MONTH` / `THIS_YEAR` 等相对时间确定性地算出半开区间 `col >= ? AND col < ?`（对数据库 B-Tree 索引极友好）。
     - 如果同时带了按日/月趋势 + 同比/环比（`YOY`/`MOM`），会自动把内层查询开始日期**向左多扩一个对比周期**，再记录外层裁回边界，防止展示的第一期对比值变成 `NULL`。
  5. **自动注入规则与权限过滤**：
     - 把 `presetFilters`（如 `abnormal_work_order`）展开为对应的业务条件；
     - 为所有参与 JOIN 的实体强制追加 `SYSTEM` 过滤和 `ROW_PERMISSION` 行级权限（`:user.<key>` 参数化绑定，缺失即报错 fail-closed）。

### 6.4 参数化 SQL 翻译（`AbstractDslTranslator` + `PostgreSqlTranslator`）
- **文件**：
  - `semantic/translator/AbstractDslTranslator.java`
  - `semantic/translator/PostgreSqlTranslator.java`
- **作用**：把 `EnrichedQueryDSL` 确定性拼装成合法的 PostgreSQL 参数化 SQL 和严格顺序对齐的 `List<Object> parameters`。
  - 所有表名/列名走 `quoteIdentifier` 正则白名单加双引号，杜绝标识符注入。
  - 时间趋势用 `CAST(DATE_TRUNC('month', "work_orders"."order_date") AS DATE)`。
  - **v0.4.0 同环比翻译**：用 `WITH base AS (...) SELECT ... FROM base cur LEFT JOIN base prev ON prev."time_bucket" = CAST(cur."time_bucket" - INTERVAL '1 month' AS DATE)` 做日历自关联（遇工厂休假空档、闰年绝不错位）；无时间桶的标量对比用双 CTE `FULL OUTER JOIN` + `IS NOT DISTINCT FROM`（本期停产归零的产线也能展示出来）。
  - 我们的示例在这一步产出最终 SQL：
    ```sql
    SELECT workshops.workshop_name AS "workshop_name",
           SUM(work_orders.actual_qty) AS "total_output",
           ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2) AS "yield_rate"
    FROM "work_orders"
    LEFT JOIN "production_lines" ON work_orders.line_id = production_lines.id
    LEFT JOIN "workshops" ON production_lines.workshop_id = workshops.id
    GROUP BY "workshops"."workshop_name"
    ORDER BY "total_output" DESC
    LIMIT 500
    ```

### 6.5 AST 只读安全审计（`SqlSafetyValidator`）
- **文件**：`semantic/security/SqlSafetyValidator.java`
- **作用**：在 SQL 触碰数据库之前，用 JSqlParser 把 SQL 解析成语法树（AST）逐节点审查：
  - 必须是**单条**只读 `SELECT` / `WITH CTE`；
  - 禁止 `SELECT ... INTO`（PG 会建表）、禁止 `FOR UPDATE/SHARE` 锁行、禁止表值函数；
  - **函数白名单**：只允许 `SUM/COUNT/ROUND/NULLIF/DATE_TRUNC/REPLACE/...` 等分析函数，像 `pg_sleep`、`set_config`、`pg_read_file`、`dblink` 全部拦死；
  - **表名白名单**：AST 里出现的每一张物理表都必须来自刚才的 `EnrichedQueryDSL`，严禁偷看 `data_agent.*` 或 `pg_catalog.*`。

### 6.6 数据库真实验证：`EXPLAIN (FORMAT JSON)`（`SqlExecuteTool.explainSql`）
- **文件**：`tools/SqlExecuteTool.java`
- **作用**：真正发给只读业务 PostgreSQL 执行 `EXPLAIN (FORMAT JSON) <SQL>`（**只做查询计划分析，不真正扫表取数**）：
  - 100% 校验 SQL 语法、表是否存在、列是否存在、JOIN 条件与参数类型是否合法；
  - 提取 PostgreSQL 优化器估算的 **`Total Cost`（总代价）** 和 **`Plan Rows`（预计返回行数）**，供下一步智能 HITL 评估风险。

### 6.7 封印为不可变计划（`CompiledQueryPlan`）
- **文件**：`semantic/pipeline/CompiledQueryPlan.java`
- **作用**：把通过全部 6 关校验的 `sql`、`params`、`datasourceCode`、`enrichedDsl`、`explainTotalCost`、`explainPlanRows` 封装进一个不可变 Java 对象，并分配唯一 `planId` 和原子消费标记 `AtomicBoolean consumed`。
- **意义**：从这一刻起，**谁都改不了这条 SQL 和参数**——待会儿拿给用户审的、智能 HITL 评估的、最终送进 JDBC 执行的，100% 是同一个对象。

---

## 第 7 站：Stage 3 智能 HITL 审批 — 怎么实现“暂停等待人类点击”？

- **核心文件**：
  - `config/A2aHostConfirmProperties.java`（风险分级规则）
  - `agent/A2aSqlHitlRunner.java`（`evaluateAndAwaitConfirm` & `waitDecision`）
  - `agent/PendingSqlConfirm.java` & `agent/A2aSqlConfirmRegistry.java`（内存挂起登记表）

### 7.1 分级决策（`confirmProperties.evaluate(...)`）
在 `mode=smart`（默认）下，系统自动判断风险：
- 命中以下任意一条 → **需要人工审批**：
  - 命中配置的敏感表（`sensitiveTables`）
  - `EXPLAIN` 预估代价 > `500.0` 或扫描行数 > `5000`
  - `JOIN` 表数 > `2`
  - 明细查询且 `LIMIT > 50`
- 全部在安全阈值内（例如我们的「按车间汇总产量和良率」）→ **自动放行**，SSE 推一条 `[SQL智能放行]` 提示，直接进入执行！

### 7.2 两个独立的 HTTP 请求是怎么“隔空握手”的？
小白最常好奇：`/api/v1/chat` 是第 1 个请求，用户点确认发的是 `/api/v1/chat/confirm` 第 2 个请求，它们怎么联动？
其实原理非常朴素——**一个全局 `ConcurrentHashMap` + `CompletableFuture<Boolean>`**：
1. 查询线程（请求 1）创建一个 `PendingSqlConfirm`（里面带一个尚未完成的 `CompletableFuture<Boolean> decision`），以 `confirmId` 为 key 存进 `A2aSqlConfirmRegistry`。
2. 请求 1 把包含 `confirmId` 和 `plan.getSql()` 的卡片推给前端，然后调用 `pending.getDecision().get(timeoutMs, MILLISECONDS)` **原地阻塞等待**。
3. 用户在页面点击「批准」，前端发请求 2 到 `POST /api/v1/chat/confirm`。
4. 请求 2 在 `confirmRegistry` 里按 `confirmId` 找到同一个 `PendingSqlConfirm`，调用 `decision.complete(true)`！
5. 请求 1 瞬间被唤醒，拿到 `true`，立刻继续往下执行 SQL（超时或拒绝则拿到 `false`，记录 `HITL_DENIED` BadCase 并礼貌结束）。

---

## 第 8 站：Stage 4 只读执行、结果直出与前端渲染

### 8.1 双数据源物理隔离
- **核心文件**：`config/DataSourceConfig.java`、`config/BusinessDataSourceRouter.java`
- 系统严格维护两套独立的 HikariCP 连接池：
  1. `metaDataSource`（读写）：只给 MyBatis-Plus 读写 `data_agent` 元数据表和记忆表。
  2. `businessDataSource` / 多业务库动态路由池（**只读隔离**）：专供 `SqlExecuteTool` 使用，建连即执行：
     ```sql
     SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY;
     SET statement_timeout = 10000;
     ```
     同时 `JdbcTemplate.setMaxRows(500)` 兜底防爆内存，配合 PG 独立只读角色 `data_agent_reader`（无权访问 `data_agent` schema），实现代码 + 连接池 + 数据库三层隔离。

### 8.2 执行与双路输出（`executePlan` + `QueryResultPayload`）
- **核心文件**：`semantic/pipeline/SemanticQueryPipeline.java`、`model/dto/dsl/QueryResultPayload.java`
1. `plan.tryConsume()` 用 CAS 保证计划只能执行一次。
2. `jdbcTemplate.queryForList(plan.getSql(), plan.getParams().toArray())` 安全执行参数化查询，拿到 `List<Map<String, Object>> rows`。
3. **两条完全不同的数据去向（非常实用！）**：
   - **去向 A — 直出前端（`QueryResultPayload`）**：把完整结果（最多 200 行展示 + CSV 导出）、指标计算公式口径卡片、已生效过滤条件、图表建议类型（`KPI`/`LINE`/`BAR`/`PIE`/`TABLE`）打包成 `[QUERY_RESULT_JSON]...[/QUERY_RESULT_JSON]`，通过 `hostCtx.emit(...)` 直接送给前端画图和渲染表格。
   - **去向 B — 返回给 Host 大模型（`formatToolResultForLlm`）**：为了防止 500 行宽表把大模型上下文撑爆、拖慢回答，**只截取前 30 行样本**（`dsl.result.llm-max-rows`）返回给 Host，并在触达 500 行上限时附带明确的截断提醒。
4. **刷新短期语义快照**：调用 `queryPreprocessor.rememberSnapshotOnly(...)` 把本轮 DSL 压入 Redis 3 轮快照栈，马上支持下一轮追问。

### 8.3 最终结论输出（第 3 次 LLM 调用）
- `A2aSqlHitlRunner.run()` 返回精炼后的查询结果文本给 Host Agent。
- Host Agent 做最后一次推理（**第 3 次 LLM 调用**），结合前文对话与查回来的真实数字，流式输出简明、准确的业务结论。
- 流结束时触发 `DataAgentServiceImpl` 的 `doFinally`：记录 `Trace` 完成状态，并异步归档本轮问答到 PG。

---

## 附录：全链路核心类速查表 & 推荐阅读顺序

如果你准备亲自打开 IDE 读源码，建议**不要按包名乱翻，按下面 1 → 10 的顺序顺着调用栈读**，1 小时就能把整个项目吃透：

| 阅读顺序 | 文件路径 | 一句话职责 |
|---|---|---|
| 1 | `controller/DataAgentController.java` | HTTP/SSE 入口（`/chat`、`/chat/confirm`、`/traces`） |
| 2 | `service/impl/DataAgentServiceImpl.java` | 模型路由、记忆注入、创建 Host、合并 SSE 流与收尾归档 |
| 3 | `agent/A2aHostPrompt.java` & `agent/A2aRemoteAgentTools.java` | Host 提示词与 3 个核心工具路由入口 |
| 4 | `agent/A2aSqlHitlRunner.java` | 串联追问改写、语义管线、HITL 等待、结果卡片推送与快照更新 |
| 5 | `semantic/pipeline/SemanticQueryPipeline.java` & `CompiledQueryPlan.java` | **核心引擎**：`prepare` → `compileWithRetry` → `executePlan` 全闭环 |
| 6 | `tools/DslRetriever.java` & `tools/CandidateContextTool.java` | pgvector + 词法/枚举值 RRF 混合召回、桥接实体补全、菜单拼装 |
| 7 | `tools/DslGenerationTool.java` & `semantic/validator/SemanticDslValidator.java` | 调 LLM 出 DSL（含失败重试反馈）+ 12 项确定性校验 |
| 8 | `semantic/enricher/SemanticDslEnricher.java` | 语义转物理表列、BFS JOIN + 扇出防护、相对时间与过滤注入 |
| 9 | `semantic/translator/AbstractDslTranslator.java` & `PostgreSqlTranslator.java` | 确定性翻译参数化 PG SQL（含日历间隔同环比与窗口占比） |
| 10 | `semantic/security/SqlSafetyValidator.java` & `tools/SqlExecuteTool.java` | JSqlParser AST 白名单 + PG `EXPLAIN` 预检 + 只读隔离执行 |

> **小技巧**：阅读第 6–9 站时，强烈建议同步打开单元测试 `src/test/java/io/opendataagent/eval/BaseCaseRegressionSuiteTest.java` 和 `src/test/resources/eval/base_cases_manufacturing.json`，直接点 Debug 跑一条用例（比如 `BC-02` 跨 2 跳多指标对比，或 `BC-22` 今年按月同比），对着断点一步步看 `SemanticQueryDSL` 是怎么变成 `EnrichedQueryDSL` 再变成最终 SQL 的，理解最快！
