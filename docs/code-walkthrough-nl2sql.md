# Open Data Agent (`v0.4.0` 极速优化版) 源码全链路精读指南（小白友好版）

> **阅读目标**：带你顺着一个真实问题（如 **「按车间对比总产量和良品率」**）的完整生命周期，从 `Controller` 入口一路走到数据库只读执行与结果直出，搞清楚**优化后的每一站代码在哪里、在干什么、为什么这样设计，以及它如何把端到端耗时从 10 秒级压缩到毫秒/秒级**。

---

## 0. 先用 3 分钟看懂全局：为什么要做「语义 DSL + 极速直通」？

假设你是工厂厂长，向系统提问：
> **「按车间对比总产量和良品率」**

### 传统“原始 Text-to-SQL”为什么容易翻车？
如果直接把建表 DDL 塞给大模型让它吐 SQL，会遇到四个老大难问题：
1. **表名/字段幻觉**：大模型容易瞎编列名，或漏掉多跳关联（`work_orders` 需经 `production_lines` 才能连到 `workshops`）。
2. **指标口径漂移**：同样问“良品率”，今天算 `good/planned`，明天算 `good/actual`。
3. **1:N 关联扇出算错数**：误把一对多子表 JOIN 进来，`SUM(actual_qty)` 直接翻倍。
4. **安全越权风险**：Prompt 注入可能诱骗模型写出写库、锁表或偷查系统表的 SQL。

### Open Data Agent 的解法：给大模型一张“点菜单”，由 Java 编译器写 SQL + 多级确定性加速
把整个系统想象成**标准化连锁餐厅**：
- **大模型（仅按需出场的点菜员）**：只负责在必要时从「语义菜单」（指标、维度、实体）里勾出纯业务 JSON —— **`SemanticQueryDSL`**（不含任何物理表名、列名或 SQL）。
- **Java 语义编译与加速引擎（全自动后厨）**：通过 **Direct Fast-Path 直通路由 + 多级内存缓存（元数据目录 / Embedding / 检索候选 / 编译 DSL / AST 白名单）+ 虚拟线程并行检索**，把**所有可确定性完成的环节全部留在微秒~毫秒级 Java 代码里**：
  - **高频/重复问句或命中 Golden Case**：**0 次 LLM 调用**（仍 100% 实时校验、实时注入当前日期与行级权限 RLS、实时 `EXPLAIN` 与实时查业务库），端到端 **~10–30ms**。
  - **首次冷门单意图问句**：仅 **1 次 LLM 调用**（只做 DSL 生成，且简单问句自动路由 `fast` 模型 + JSON Mode），端到端 **~1–2s**。
  - **复合多问 / 归因“为什么” / 寒暄 / 追问 / 外部 A2A 协作**：自动进入完整 **Host `ReActAgent`** 多工具编排，功能零妥协。

### 全链路架构流程图（优化后）

```mermaid
flowchart TD
    U["用户提问: 按车间对比总产量和良品率"] --> C["① DataAgentController\nGET /api/v1/chat (SSE 流式入口 + 提取 RLS 请求头)"]
    C --> S["② DataAgentServiceImpl\n模型分层路由 + Direct Fast-Path 资格判定"]

    S -->|"明确单意图查数\n(Fast-Path 命中, 0 Host LLM)"| R["③ A2aSqlHitlRunner.runDetailed()\n独立问句短路跳过 Redis/PG 追问改写"]
    S -->|"寒暄/归因/复合/追问/外部A2A\n(完整 Host 编排)"| H["③' Host ReActAgent\n复用预扫描 Toolkit.copy() + 30s缓存并行长期记忆"]
    H -->|"call_sql_agent"| R
    H -->|"analyze_root_cause"| RCA["RootCauseAnalysisService\n确定性多维下钻归因"]
    H -->|"call_external_agent"| EXT["外部 A2A Agent"]

    R --> P1["④ Stage 1: SemanticQueryPipeline.prepare()\n扩容规则意图(0 LLM) + DslRetriever 候选缓存\n(未命中时: 缓存/熔断 Embedding + 虚拟线程 6 路并行 pgvector + TTL 元数据缓存)"]
    P1 --> P2["⑤ Stage 2: SemanticQueryPipeline.compileWithRetry()\n先查 Compiled DSL Cache / Golden Case 精确直通 (0 LLM)\n未命中时才调 DslGenerationTool (分层路由 + JSON Mode)\n↓\n校验 → 富化(实时日期+RLS+BFS JOIN) → SQL翻译 → AST缓存审计 → PG EXPLAIN"]
    P2 --> Plan["封印不可变单次消费 CompiledQueryPlan"]

    Plan --> HITL{"⑥ Stage 3: 智能 HITL 风险门禁\nEXPLAIN代价/行数/JOIN数/敏感表"}
    HITL -->|"低风险"| Auto["自动放行 (SSE推 [SQL智能放行])"]
    HITL -->|"高风险"| Wait["挂起等待人工审批\nPOST /api/v1/chat/confirm"]
    Wait -->|"批准"| Auto
    Wait -->|"拒绝/超时"| Cancel["终止并异步记录 BadCase"]

    Auto --> Exec["⑦ Stage 4: SqlExecuteTool\n只读隔离连接池执行实时参数化 SELECT"]
    Exec --> Emit["⑧ SSE直出 [QUERY_RESULT_JSON] (图表/表格/口径/CSV)\n+ 写 Redis 语义快照 (不重复双写)"]
    Emit --> Final["⑨ 结论生成与收尾\nFast-Path: 0ms 零幻觉确定性摘要 (可切轻量流式 LLM)\n异步同步 Host AgentState + PG 归档 + Trace 完成"]
```

> **性能对比速览**：
> - **内部控制面（元数据检索、校验、富化、AST、记忆预处理）**：从 **60–130+ 次串行 PG/Redis 查询（数百毫秒~数秒）** 优化为 **TTL 内存索引 O(1) 命中（<1ms）**，且离线 Embedding 不再产生 ~4s TCP 连接拒绝阻塞。
> - **LLM 轮次**：单意图查数从固定 **3–4 次串行 LLM** 降为 **冷启动 1 次 LLM / 缓存与 Golden Case 命中 0 次 LLM**。

---

## 第 1 站：Controller 入口 — 接住流式请求与行级权限上下文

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
**设计要点**：
1. **SSE（`text/event-stream`）流式推送**：问数可能经历编译、数据库执行乃至最长 5 分钟的人工审批，SSE 可实时推送进度、审批卡片、图表 JSON 与文字结论，避免 HTTP 超时与白屏。
2. **`extractUserContext(httpRequest)`**：从请求头提取 `X-User-Context`（JSON）或 `X-User-Tenant` / `X-User-Plant-Area` / `X-User-Department`，供后续行级权限（RLS，`:user.<key>`）做参数化绑定，**即使命中 DSL 缓存也始终按当前请求人的实时权限重新富化 SQL**。

### 1.2 人工确认与可观测接口
- `POST /api/v1/chat/confirm`：前端点击「批准 / 拒绝」后唤醒挂起中的 HITL 确认线程。
- `GET /api/v1/traces` 与 `GET /api/v1/traces/{sessionId}`：查看全链路耗时、命中 `fast-path` 标记、生成 SQL 及审批结果。

---

## 第 2 站：Service 编排层 — 分流极速直通 vs 完整 Host Agent

- **核心文件**：`src/main/java/io/opendataagent/service/impl/DataAgentServiceImpl.java`
- **配合类**：
  - `agent/A2aHostModelRouter.java` & `agent/QuestionComplexityClassifier.java`（大小模型分层路由）
  - `agent/A2aHostAgentFactory.java`（预扫描 `Toolkit.copy()` 构造无状态 Host Agent）
  - `agent/A2aHostChatContext.java`（单次请求上下文、SSE 侧边通道与快照写入标记）
  - `memory/MemoryProfileService.java`（30s TTL 缓存 + 并行读取用户画像与历史摘要）

### 2.1 核心提速点：Direct SQL Fast-Path（跳过 Host 第 1 次与第 3 次 LLM）
在旧版中，即便用户只问一句非常明确的「总产量是多少？」或「按车间对比总产量和良品率」，请求也要先等 Host Agent 调一次 LLM 决定去调 `call_sql_agent(原句)`（白耗 2–4 秒），查完后再等 Host 调一次 LLM 复述结论（又白耗 2–4 秒）。

优化后，`DataAgentServiceImpl.isEligibleForDirectSqlFastPath(question)` 做了**保守而严格的前置分流**：
只有**同时满足以下全部条件**，才直接进入 `buildDirectSqlFastPathFlux(...)`：
1. 开关开启：`a2a.host.fast-path.enabled=true`（默认开启）。
2. 未启用外部协作 Agent（`a2a.external-agent.enabled=false`）。
3. 非复合多问（不含 2 个及以上问号，不含「顺便 / 并且 / 分别查 / 再查」等复合连接词）。
4. 非根因诊断问题（不含「为什么 / 为何 / 原因 / 根因 / 归因 / 排查 / 诊断 / why」）。
5. 非上下文元问题（不含「刚才 / 上面 / 解释一下 / 怎么算 / 计算公式」）。
6. 非省略追问（`QueryContextRewriter.shouldRewrite(text)` 为 `false`）。
7. `RuleIntentClassifier.tryMatch(text)` 明确命中业务查数意图（`METRIC_QUERY` / `DIMENSION_ANALYSIS` / `DETAIL_QUERY`）。

**两条路径对比**：
- **命中 Fast-Path（85%+ 常规查数）**：
  - 跳过 `buildHostSystemPrompt`（不惊动 PG 长期记忆与 Embedding）与 Host `ReActAgent` 创建。
  - 在 `Schedulers.boundedElastic()` 上直接调用 `sqlHitlRunner.runDetailed(...)`，通过同一条 `hostCtx.getSseSink()` 推送 `[SQL智能放行]` / `[SQL确认待审批]` 与 `[QUERY_RESULT_JSON]`。
  - 若意外被判为 `NON_BUSINESS`，无缝回退到 `buildHostAgentFlux(...)` 兜底。
  - 查数成功后直接输出 **0ms 零幻觉确定性摘要**（如需改为流式 LLM 润色，可将 `a2a.host.fast-path.llm-summary` 设为 `true`）。
  - 流完成后在后台虚拟线程中把本轮 `(UserMessage, AssistantMessage)` 同步写入 `SpringRedisAgentStateStore`（`syncFastPathTurnToAgentStateAsync`）——**确保下一轮哪怕你追问「刚才那个车间为什么良率低？」切回完整 Host Agent 时，上下文依然无缝衔接！**
- **未命中 Fast-Path（寒暄、归因、复合问、追问、外部 A2A）**：
  - 走 `buildHostAgentFlux(...)` 完整 `ReActAgent` 编排（同样享有多项底层加速）：
    - `A2aHostAgentFactory` 在启动时一次性扫描 `@Tool` 注解生成 `templateToolkit`，每次请求只做浅拷贝 `templateToolkit.copy()`，零反射开销。
    - 已彻底删除历史遗留死类 `DynamicRoutingChatModel` 及无效 `Reactor Context` 绑定。
    - `MemoryProfileService` 对用户画像和近期摘要做 **30 秒 TTL 缓存**，未命中时用虚拟线程并行查询 PG 画像与摘要；调用 `DELETE /api/v1/memory/user/{userId}` 时自动 `evictUser`。

### 2.2 双通道 SSE 合并与零竞态收尾
```java
return Flux.concat(head, Flux.merge(workFlux, bridgeFlux))
        .doOnComplete(() -> finalizeOnce.accept(SignalType.ON_COMPLETE))
        .doOnError(e -> { ... finalizeOnce.accept(SignalType.ON_ERROR); })
        .doFinally(finalizeOnce)
        .onErrorResume(e -> Flux.just("错误: " + e.getMessage()));
```
- `Flux.concat(head, ...)` 保证 `sessionId / tier / model` 头部元数据永远最先到达前端。
- `bridgeFlux`（`hostCtx.getSseSink().asFlux()`）让工具内部直接把 `[SQL确认待审批]` 和 `[QUERY_RESULT_JSON]` 实时塞入 SSE 流。
- **竞态修复**：`finalizeOnce`（`AtomicBoolean` 幂等保护）在 `doOnComplete` 中**先于下游收到结束信号**执行 Trace 完结与归档，杜绝了流刚结束立刻查 `/api/v1/traces/{sid}` 时状态仍显示 `RUNNING` 的问题；并且检查 `hostCtx.isSnapshotPersisted()`，避免与 `A2aSqlHitlRunner` 重复双写 Redis 快照。

---

## 第 3 站：Host 完整编排与工具路由（复杂/归因/追问场景）

- **核心文件**：
  - `src/main/java/io/opendataagent/agent/A2aHostPrompt.java`
  - `src/main/java/io/opendataagent/agent/A2aRemoteAgentTools.java`

当请求未命中 Fast-Path 时，Host `ReActAgent` 手握 3 把工具进行智能编排：

| 工具名 | 适用场景 | 底层实现 |
|---|---|---|
| `call_sql_agent(query)` | 复合拆解出的子查数任务、追问补全后的查数任务 | 本地直调 `A2aSqlHitlRunner.run()` |
| `analyze_root_cause(...)` | 「为什么良品率偏低」「停机异常原因」等根因诊断 | 直调 `RootCauseAnalysisService.analyze()`（共享 TTL 元数据缓存与只读连接池） |
| `call_external_agent(query)` | 制度 / SOP / 外部工作流问答（`a2a.external-agent.enabled=true`） | A2A 协议调用远程 Agent |

---

## 第 4 站：多轮追问改写 — 独立问句零 I/O 短路

- **核心文件**：
  - `src/main/java/io/opendataagent/memory/QueryPreprocessor.java`
  - `src/main/java/io/opendataagent/memory/QueryContextRewriter.java`
  - `src/main/java/io/opendataagent/memory/impl/RedisSessionSnapshotStore.java`

进入 `A2aSqlHitlRunner.runDetailed(...)` 后，第一行调用：
```java
String effectiveQuery = queryPreprocessor.preprocess(sid, uid, query);
```
**优化亮点（前置短路）**：
- `QueryPreprocessor.preprocess` 现在**先执行纯内存正则 `rewriter.shouldRewrite(trimmed)`**（耗时 ~0.001ms）：
  - 对「按车间对比总产量和良品率」这类独立完整问句，**直接原样放行，0 次 Redis 查询、0 次 PG 画像查询、0 次 LLM 调用**！
  - 仅当命中省略/指代特征（如「那夜班呢？」「改按产线统计」「换成大批量工单」）时，才去 Redis 读最近 3 轮语义快照栈 + 读取（已缓存的）用户画像，并调一次 `fast` 档 LLM 补全为自包含问句。

---

## 第 5 站：Stage 1 准备阶段 — TTL 元数据缓存、并行混合检索与模糊澄清

`A2aSqlHitlRunner` 调用 `pipeline.prepare(effectiveQuery, domainCode, sqlSession)`，正常情况下 **0 次 LLM 调用**，热缓存下耗时 **< 1ms**：

### 5.1 意图分类（`IntentTool` + `RuleIntentClassifier`）
- **文件**：`tools/IntentTool.java`、`semantic/intent/RuleIntentClassifier.java`
- **优化点**：
  1. 扩容领域无关中英文规则（补充「分布」「按天/周/月/季/年」「top」「总和/汇总/累计/比例」及「按…查/看/汇总/分析」模式），大幅提高规则首命中率（0ms）。
  2. 规则未命中需兜底 LLM 时，`IntentTool` 通过 `A2aHostModelRouter` 改走 **`fast` 档模型** + `ResponseFormat.jsonObject()`，不再白烧强模型。

### 5.2 元数据目录 TTL 缓存（`DslMetaDataServiceImpl`）— 消灭 60–130+ 次/请求 DB 风暴
- **文件**：`semantic/metadata/DslMetaDataServiceImpl.java`、`semantic/metadata/IDslMetaDataService.java`
- **根因**：优化前，单次问数要在 `DslRetriever`、`SemanticDslValidator`、`SemanticDslEnricher` 中反复查 `dsl_entity / dsl_metric / dsl_dimension / dsl_attribute / dsl_dimension_value / dsl_filter / dsl_metric_dimension` 达 60–130+ 次。
- **优化方案**：
  - 引入线程安全 TTL 目录缓存（`dsl.metadata.cache-ttl-ms`，默认 `60000ms`，`<=0` 可关闭），内部构建 `entityIndex / metricIndex / dimensionIndex` 等 **O(1) 哈希索引**。
  - 属性查询通过 `selectByEntityCodes` 一次批量预加载并按实体分组；枚举值按缺失维度增量加载；指标-维度兼容关系直接复用 `getMetricDimensionsByMetricCode` 内存列表；空结果用哨兵/空列表缓存防止无过滤规则实体反复穿透 DB。
  - 维护单调递增的 `cacheVersion`：`MetadataController` 在 `reloadDataSources`、`reindex`、`createGoldenCase`、`promoteBadCase`、`applyBootstrapDraft` 时自动调用 `metaDataService.evictCache()`，联动下游检索与 DSL 缓存即时失效。

### 5.3 加固 Embedding / Rerank 客户端 + 并行混合 RRF 检索（`DslRetriever`）
- **文件**：`config/EmbeddingClient.java`、`config/RerankClient.java`、`tools/DslRetriever.java`
- **四重加速**：
  1. **`DslRetriever` 候选结果 LRU 缓存**：按 `(metaCacheVersion, domain, question)` 缓存不可变 `DslCandidate`（256 条 / 60s TTL），重复问句直接微秒级返回，连 6 路 pgvector 查询与词法扫描都一并省掉。
  2. **`EmbeddingClient` 超时 + LRU 向量缓存 + 离线熔断**：显式配置 `1.5s` 连接超时与 `5s` 读取超时；512 条 / 10min LRU 缓存避免同请求或重复问句重复算向量；遇到连接异常自动开启 **30s 离线熔断**（彻底消除本地未起 Embedding 服务时 Windows 每次请求 ~4.1s 的 TCP 阻塞；手动 `/metadata/reindex` 时自动 `resetCircuit()`）。`RerankClient` 同步加超时与 30s 熔断。
  3. **Java 21 虚拟线程并行 I/O**：冷检索时，6 路 pgvector 向量查询（指标、维度、实体、同义词、Golden Case、命名过滤规则）以及开启 Rerank 时的双路重排全部通过 `Executors.newVirtualThreadPerTaskExecutor()` 并行派发。
  4. **单次构建桥接关系图**：`collectBridgeEntities` 先一次性构建无向邻接表，再做多对点 BFS 补全中间桥接实体（如 `work_order → production_line → workshop`），消除原 $O(N^2 \cdot |E|)$ 重复建图。

### 5.4 构建菜单（`CandidateContextTool`）+ 模糊澄清（`QueryClarificationService`）
- `CandidateContextTool` 将候选元数据组装为结构化上下文；若问题存在真实口径歧义（如仅问「查产量」命中多个相近指标），`QueryClarificationService` 直接拦截并输出可点选澄清选项，0 LLM 浪费。

---

## 第 6 站：Stage 2 核心编译闭环 — 0-LLM 缓存/范例直通 + 确定性编译自修复

- **核心文件**：`src/main/java/io/opendataagent/semantic/pipeline/SemanticQueryPipeline.java`

```text
Step 0 (0-LLM 极速直通):
  先查 Compiled DSL Cache（按 日期 + 业务域 + 意图 + 元数据版本 + 归一化问句）
  未命中再查 Golden Case 精确匹配（dsl_golden_case 已审校范例）
  → 命中后仍完整执行下方 ②~⑥ 实时编译（实时日期 + 实时 RLS + 实时 EXPLAIN）
  → 若校验/富化失败则自动驱逐缓存并无缝回退到 Step 1

Step 1 (冷门新问句闭环编译，最多 3 轮):
  ① DslGenerationTool    → 按问题复杂度路由 fast/strong 模型 + JSON Mode 生成 SemanticQueryDSL（重试自动升级 strong）
  ② SemanticDslValidator → 12 项确定性语义规则校验（全走 TTL 内存缓存）
  ③ SemanticDslEnricher  → 物理表列映射 + 复用关系图 BFS JOIN + 1:N 扇出防护 + 实时时间窗 + SYSTEM/RLS 注入
  ④ PostgreSqlTranslator → 确定性生成参数化 PG SQL + 绑定参数列表
  ⑤ SqlSafetyValidator   → JSqlParser AST 只读与函数/表名白名单审计（带 256 条验证结果 LRU 缓存）
  ⑥ SqlExecuteTool.explainSql() → 真实连只读 PG 执行 EXPLAIN (FORMAT JSON) 预演
  全部通过 → 写入 Compiled DSL Cache + 封印为不可变单次消费 CompiledQueryPlan
```

### 为什么「缓存 SemanticQueryDSL」既极速又绝对安全？
- **缓存的绝不是查询结果行，也不是带死参数/旧权限的 SQL**，而仅仅是纯业务的语义骨架（例如 `{"metrics":["total_output","yield_rate"],"entity":"work_order","dimensions":["workshop_name"]}`）。
- **每次命中都重新执行 `compileCandidateDsl(...)`**：
  - 相对时间（如 `TODAY`、`THIS_MONTH`）实时按当天日期展开（且缓存键包含 `LocalDate.now()`，跨天自动失效）。
  - 行级权限 RLS（如 `:user.plantArea`）实时按当前调用用户的 `userContext` 绑定，不同厂区用户共享同一 DSL 骨架但各自生成严格隔离的参数化 SQL。
  - 元数据变更后 `metaCacheVersion` 递增，缓存自动失效。
  - 业务库查询每次 100% 实时执行，数据零延迟。

### 各编译齿轮的针对性优化
1. **`DslGenerationTool`**：接入 `A2aHostModelRouter`（首轮按复杂度路由 `fast/strong`，失败重试升级 `strong`）并启用 `ResponseFormat.jsonObject()`，输出更紧凑、解析失败率更低。
2. **`SemanticDslEnricher`**：`collectEntitiesReferencedInSql` 仅在候选实体缺失表映射时才查全表；`ensureJoinsForEntity` 预构建一次排序后的邻接图，避免在扇出安全检查与普通路径回退间重复建图排序。
3. **`SqlSafetyValidator`**：内置 256 条线程安全 LRU 缓存（键为 `trimmedSql + "\0" + sortedAllowedTables`），既彻底保留 AST 只读/函数白名单/物理表白名单防御，又避免 `explainSql` 与紧随其后的 `executeSql` 对同一条不可变 SQL 做两次 JSqlParser 解析。
4. **去掉无效序列化**：移除编译过程中从未被读取的 `session.setEnrichedDslJson(JSON.toJSONString(enriched))`。

---

## 第 7 站：Stage 3 智能 HITL 风险门禁 — 审跑严格一致

- **核心文件**：`config/A2aHostConfirmProperties.java`、`agent/A2aSqlHitlRunner.java`、`agent/A2aSqlConfirmRegistry.java`、`agent/PendingSqlConfirm.java`

无论走 Direct Fast-Path 还是完整 Host Agent，**全部共用同一套不可变 `CompiledQueryPlan` 与 HITL 门禁**：
- **智能分级（默认 `mode=smart`）**：低代价聚合/小明细（未命中敏感表、EXPLAIN 代价 ≤ 500、预估行数 ≤ 5000、JOIN ≤ 2、明细 LIMIT ≤ 50）自动放行，SSE 推送 `[SQL智能放行]`。
- **高风险挂起审批**：在 `A2aSqlConfirmRegistry` 注册 `CompletableFuture<Boolean>`，通过 `hostCtx.emit` 向前端推送 `[SQL确认待审批]` 卡片并阻塞等待；前端点击批准/拒绝调用 `POST /api/v1/chat/confirm` 唤醒；客户端断开 SSE 时自动 `invalidateSession` 作废挂起防止泄漏；拒绝/超时异步记入 `BadCase`。

---

## 第 8 站：Stage 4 只读执行、双路直出与极速结论摘要

- **核心文件**：`config/DataSourceConfig.java`、`config/BusinessDataSourceRouter.java`、`tools/SqlExecuteTool.java`、`model/dto/dsl/QueryResultPayload.java`

1. **三层只读隔离**：`businessDataSource` / 多 PG 库动态路由池强制只读角色 `data_agent_reader` + `TRANSACTION READ ONLY` + `statement_timeout=10000ms` + `maxRows=500`。
2. **单次消费执行**：`plan.tryConsume()` CAS 防重放，命中 `SqlSafetyValidator` 缓存后直发只读 JDBC 参数化查询。
3. **前端数据直出（`[QUERY_RESULT_JSON]`）**：打包完整展示行（最多 200 行 + CSV 导出）、指标公式口径卡片、已生效过滤条件、自动图表建议（`KPI`/`LINE`/`BAR`/`PIE`/`TABLE`）直推前端渲染。
4. **不重复写快照**：`A2aSqlHitlRunner` 更新 Redis 语义快照后调用 `hostCtx.markSnapshotPersisted()`，让流结束时的 `rememberTurn` 跳过二次同步 Redis 读写，仅异步写穿 PG 归档表 `memory_session_archive`。
5. **零幻觉即时摘要 vs 流式 LLM 总结**：
   - **Fast-Path 默认（`a2a.host.fast-path.llm-summary=false`）**：`A2aSqlHitlRunner.formatDeterministicSummary(...)` 在 **~0.05ms** 内直接基于真实结果行与指标元数据生成中文结论（0 行提示、单行 KPI 数值+单位、明细条数+截断提醒、多行分组各指标最高/最低值洞察），0 Token、0 幻觉。
   - 如需 Fast-Path 对多行结果仍由 LLM 撰写自然语言分析，仅需将 `a2a.host.fast-path.llm-summary=true`（走无工具轻量流式提示词）；或将 `a2a.host.fast-path.enabled=false` 全面切回 Host `ReActAgent`。

---

## 附录 A：核心加速开关速查（`application.yaml`）

| 配置项 | 环境变量 | 默认值 | 作用 |
|---|---|---|---|
| `a2a.host.fast-path.enabled` | `A2A_FAST_PATH_ENABLED` | `true` | 开启单意图查数直通通道（跳过 Host 派发 LLM） |
| `a2a.host.fast-path.llm-summary` | `A2A_FAST_PATH_LLM_SUMMARY` | `false` | `false` 用 0ms 确定性摘要；`true` 对多行结果走轻量流式 LLM 总结 |
| `dsl.metadata.cache-ttl-ms` | `DSL_METADATA_CACHE_TTL_MS` | `60000` | 元数据目录内存缓存 TTL（`<=0` 关闭；变更接口会自动 `evictCache`） |
| `dsl.pipeline.dsl-cache-enabled` | `DSL_PIPELINE_DSL_CACHE_ENABLED` | `true` | 开启已编译 `SemanticQueryDSL` 缓存（仍 100% 实时富化 RLS 与实时查库） |
| `embedding.connect-timeout-ms` / `read-timeout-ms` | — | `1500` / `5000` | Embedding 请求超时（配合内置 512 条 LRU 缓存与 30s 离线熔断） |

---

## 附录 B：全链路核心类速查表 & 推荐阅读顺序

建议按以下 **1 → 10** 顺着调用栈精读（对照单测 `ChatFastPathOptimizationTest` 与 `BaseCaseRegressionSuiteTest` 断点调试最快）：

| 阅读顺序 | 文件路径 | 一句话职责（含优化亮点） |
|---|---|---|
| 1 | `controller/DataAgentController.java` | HTTP/SSE 入口（`/chat`、`/chat/confirm`、`/traces`）与 RLS 请求头提取 |
| 2 | `service/impl/DataAgentServiceImpl.java` | 分层路由、Direct Fast-Path 资格判定、双通道 SSE 合并、无竞态 `finalizeOnce` 与异步状态同步 |
| 3 | `agent/A2aHostAgentFactory.java` & `agent/A2aRemoteAgentTools.java` | 预扫描 `Toolkit.copy()` 构建 Host Agent；复杂/归因/外部 A2A 工具入口 |
| 4 | `agent/A2aSqlHitlRunner.java` | 串联追问改写、语义管线、HITL 门禁、卡片直出、快照标记与 0ms 确定性摘要 |
| 5 | `memory/QueryPreprocessor.java` & `memory/MemoryProfileService.java` | 独立问句零 Redis/PG 短路；长期记忆 30s 缓存与虚拟线程并行查询 |
| 6 | `semantic/metadata/DslMetaDataServiceImpl.java` | 元数据 TTL 目录缓存、O(1) 索引、批量属性预加载与变更驱逐（`cacheVersion`） |
| 7 | `tools/DslRetriever.java` & `config/EmbeddingClient.java` | 候选 LRU 缓存、虚拟线程 6 路并行 pgvector + Rerank、Embedding 缓存与 30s 离线熔断 |
| 8 | `semantic/pipeline/SemanticQueryPipeline.java` & `CompiledQueryPlan.java` | **核心引擎**：Golden Case 精确直通 + Compiled DSL Cache（0-LLM）+ 闭环自修复编译 |
| 9 | `tools/DslGenerationTool.java`、`SemanticDslValidator.java`、`SemanticDslEnricher.java` | 分层模型 + JSON Mode 生成 DSL、规则校验、关系图复用 BFS JOIN、扇出防护与实时 RLS 注入 |
| 10 | `semantic/translator/PostgreSqlTranslator.java`、`SqlSafetyValidator.java`、`SqlExecuteTool.java` | 参数化 PG SQL 翻译、AST 白名单 LRU 缓存、`EXPLAIN` 预检与只读隔离执行 |
