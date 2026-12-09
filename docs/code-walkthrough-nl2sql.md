# Open Data Agent (`v0.5.0` — 100% PostgreSQL-Native) 源码全链路精读指南（小白友好版）

> **阅读目标**：顺着一个真实业务问题（如 **「按车间对比总产量和良品率」**）的完整生命周期，从 HTTP / MCP 入口一路走到 PostgreSQL 只读执行、前端渲染与准确率飞轮闭环，搞清楚 **v0.5.0 每一站代码在哪里、在干什么、为什么这样设计**。

---

## 0. 先用 3 分钟看懂全局：为什么要做「100% PostgreSQL 原生语义 DSL」？

假设你是工厂厂长，向系统提问：
> **「按车间对比总产量和良品率」**

### 传统“原始 Text-to-SQL”为什么容易翻车？
直接把建表 DDL 塞给大模型让它拼 SQL，在生产环境会踩四个大坑：
1. **表名/字段幻觉**：大模型容易瞎编列名，或漏掉多跳关联（`work_orders` 必须经 `production_lines` 才能连到 `workshops`）。
2. **指标口径漂移**：同样问“良品率”，今天算 `good / planned`，明天算 `good / actual`，甚至忘了防除零。
3. **1:N 关联扇出算错数**：误把一对多子表 JOIN 进来，`SUM(actual_qty)` 直接翻倍。
4. **安全越权与注入风险**：Prompt 注入可能诱骗模型写出写库、锁表、偷查 `pg_catalog` / `data_agent` 或绕过租户行级权限的 SQL。

### Open Data Agent v0.5.0 的解法：大模型只“点菜单”，Java 编译器写原生 PG SQL
把整个系统想象成一家**高度自动化的标准化连锁餐厅**：
- **大模型（按需出场的点菜员）**：只负责在必要时从「语义菜单」（指标、维度、实体、命名规则）里勾出纯业务 JSON —— **`SemanticQueryDSL`**（绝不包含任何物理表名、列名或 SQL）。
- **Java 确定性语义编译器（全自动后厨）**：100% 面向 **PostgreSQL 16 + pgvector** 深度优化（`FILTER (WHERE ...)`、`DATE_TRUNC`、`INTERVAL` 日历自关联、`FULL OUTER JOIN (IS NOT DISTINCT FROM)`、`GENERATE_SERIES` 补零、`EXPLAIN (FORMAT JSON)`、pgvector HNSW 索引），同时通过 **Direct Fast-Path 直通路由 + 多级缓存 + 虚拟线程并行检索**把可控环节全留在微秒~毫秒级 Java 代码里：
  - **高频/重复问句或命中 Golden Case**：**0 次 LLM 调用**（仍 100% 实时校验、实时按 `dsl.time.zone` 展开日期、实时绑定当前用户 RLS、实时 `EXPLAIN` 与实时查业务库），端到端 **~10–30ms**。
  - **首次冷门单意图问句**：走 Direct Fast-Path 仅 **1 次 LLM 调用**（只做 DSL 生成，简单问句走 `fast` 模型 + JSON Mode），端到端 **~1–2s**。
  - **复合多问 / 异常归因“为什么” / 多轮追问 / 闲聊**：自动进入完整 **Host `ReActAgent`** 多工具编排，能力零妥协。
  - **外部 Agent / IDE 接入**：同时暴露标准 **MCP Server（`POST /mcp` JSON-RPC 2.0）**，复用同一套 `SemanticQueryPipeline` 与安全护栏。

### v0.5.0 全链路架构全景图

```mermaid
flowchart TD
    U["Web UI (零构建单文件 index.html)\nPOST / GET /api/v1/chat (SSE)"] --> Auth["① ApiKeyAuthFilter\n常量时间比对 + 覆盖 /api/v1/** & /mcp/**\n拦截静态后缀与 .. 路径穿越"]
    MCPClient["Claude Desktop / Cursor / 外部 Agent\nPOST /mcp (JSON-RPC 2.0)"] --> Auth

    Auth --> C["DataAgentController\nPOST / GET /api/v1/chat\n+ UserContextResolver (header/signed/jwt)\n+ GlobalExceptionHandler (400/422/500)"]
    Auth --> MCP["McpServerController (POST /mcp)\n4 个只读工具: query_business_data /\nanalyze_root_cause / list_metrics / list_metadata"]

    C --> S["② DataAgentServiceImpl\n中英文 Fast-Path 资格判定 + 分层模型路由\n+ HostTraceRecorder (独立 traceId)"]
    S -->|"明确单意图查数\n(Direct Fast-Path, 0 Host LLM)"| R["SqlHitlRunner.runDetailed()\n独立问句零 I/O 短路跳过追问改写"]
    S -->|"复合多问/归因/追问/闲聊\n(完整 Host 编排)"| H["Host ReActAgent (DataAgentFactory)\n复用预扫描 Toolkit.copy() + 30s 缓存并行长期记忆"]
    H -->|"call_sql_agent"| R
    H -->|"analyze_root_cause"| RCA["RootCauseAnalysisService\n一阶自身变化(Rate)+结构变化(Mix)归因"]

    R --> P1["③ SemanticQueryPipeline.prepare()\n中英文 RuleIntentClassifier (0 LLM)\n+ DslRetriever (pgvector HNSW + cacheVersion LexicalIndex RRF)\n+ QueryClarificationService"]
    MCP -->|"query_business_data"| P1
    P1 --> P2["④ SemanticQueryPipeline.compileWithRetry()\n先查 Compiled DSL Cache / Golden Case (0 LLM)\n未命中调 DslGenerationTool (最多 3 轮自修复)\n↓\nSemanticDslValidator → SemanticDslEnricher (BFS/OR/Top-N/Drill-across/RLS)\n→ PostgreSqlTranslator → SqlSafetyValidator (PG AST)\n→ SqlExecuteTool.explainSql (EXPLAIN JSON)"]
    P2 --> Plan["封印不可变单次消费 CompiledQueryPlan"]

    Plan --> HITL{"⑤ 智能 HITL 风险门禁\nSqlHitlRunner + SqlConfirmRegistry\n(支持 Redis Pub/Sub 跨节点审批同步)"}
    HITL -->|"低风险"| Auto["自动放行 ([SQL智能放行])"]
    HITL -->|"高风险"| Wait["挂起审批 ([SQL确认待审批])\nPOST /api/v1/chat/confirm"]
    Wait -->|"批准"| Auto
    Wait -->|"拒绝/超时"| Bad["终止并异步写入 dsl_bad_case"]

    Auto --> Exec["SqlExecuteTool (businessJdbcTemplate / BusinessDataSourceRouter)\n只读角色 data_agent_reader + TRANSACTION READ ONLY + timeout + maxRows"]
    Exec --> Emit["⑥ SSE 直出 [QUERY_RESULT_JSON] (口径/SVG 图表/表格/CSV)\n+ 0ms 零幻觉摘要 + Redis 3 轮快照 + PG 归档\n+ 前端 ★ Save Golden / 👎 Report Issue 飞轮闭环"]
```

---

## 第 1 站：入口与安全边界 — 鉴权、身份解析、统一异常与 MCP Server

这一站把守整个系统的网络大门，确保**未鉴权请求进不来、客户端伪造不了身份上下文、所有异常都有规范 JSON 响应、外部 MCP 工具绝不触碰原始 SQL**。

### 1.1 API Key 网关过滤器（`ApiKeyAuthFilter`）
- **核心文件**：`src/main/java/io/opendataagent/config/ApiKeyAuthFilter.java`
- **关键实现**：
  1. **常量时间比对防计时攻击**：构造时预计算配置密钥的 SHA-256 摘要（`apiKeyDigest`），每次校验使用 `MessageDigest.isEqual(...)` 比对请求头 `X-API-KEY`；当 `data-agent.security.api-key-required=true` 且密钥为空时直接启动失败（fail-fast）。
  2. **全保护范围 + 防路径绕过**：保护 `/api/v1/**`、`/mcp/**` 及非静态非健康检查的 Agent RPC 入口（含 `POST /`）；在 `isPublicPath(path)` 顶部**优先拦截** `path == null || path.contains("..") || "/api".equals(path) || path.startsWith("/api/") || "/mcp".equals(path) || path.startsWith("/mcp/")` 直接返回 `false`，彻底堵住用 `GET /api/v1/traces/foo.js` 或 `/static/../api/v1/traces` 借静态扩展名白名单绕过鉴权的漏洞。
  3. **显式放行白名单**：仅对 `OPTIONS` 预检以及 `GET/HEAD` 的 `/`、`/index.html`、`/actuator/health/**`、`/.well-known/agent-card.json`（默认随 `DATA_AGENT_CARD_ENABLED=false` 关闭）、静态资源放行。

### 1.2 流式对话入口（`DataAgentController`）与可插拔身份解析（`UserContextResolver`）
- **核心文件**：
  - `src/main/java/io/opendataagent/controller/DataAgentController.java`
  - `src/main/java/io/opendataagent/config/UserContextResolver.java`
  - `src/main/java/io/opendataagent/config/DefaultUserContextResolver.java`
- **双模式流式接口**：
  - **`POST /api/v1/chat`**（推荐生产使用，JSON Body 传递 `sessionId`/`userId`/`question`/`domain`，避免长问题与敏感词暴露在 URL 日志中，输出 `text/event-stream`）。
  - **`GET /api/v1/chat`**（保留查询参数兼容）。
  - 其余接口：`POST /api/v1/chat/confirm`、`GET /api/v1/traces`、`GET /api/v1/traces/{sessionIdOrTraceId}`。
- **可插拔身份上下文解析（三种安全模式）**：
  `DataAgentController` 与 `McpServerController` 不再自己手扒 Header，而是统一委托给 `userContextResolver.resolve(httpRequest)`，由 `data-agent.security.user-context-mode` 控制：
  1. **`header`（默认本地开发模式）**：读取 `X-User-Context` JSON 与快捷头 `X-User-Tenant` / `X-User-Plant-Area` / `X-User-Department`。
  2. **`signed`（生产网关签名模式）**：校验 `X-User-Context-Signature`（对原始 `X-User-Context` 使用 `data-agent.security.user-context-secret` 做 HMAC-SHA256 验签，支持 Hex / Base64 / Base64URL），缺签、验签失败或未配密钥一律 **fail-closed 返回空 Map**，绝不信任未签名快捷头。
  3. **`jwt`（标准认证模式）**：校验 `Authorization: Bearer <token>` 的 HS256 JWT 签名及 `exp`/`nbf` 有效期，提取已验证 Claims；任何异常一律 fail-closed，绝不采信客户端伪造的 `X-User-*` 头。

### 1.3 统一异常映射（`GlobalExceptionHandler`）
- **核心文件**：`src/main/java/io/opendataagent/controller/GlobalExceptionHandler.java`
- `@RestControllerAdvice` 将控制器抛出的异常统一转为结构化 JSON `{"ok": false, "code": "...", "message": "..."}`：
  - `IllegalArgumentException` / 请求体解析错误 → `400 Bad Request`（`INVALID_ARGUMENT` / `BAD_REQUEST`）
  - `DataAgentException`（语义编译/业务规则/RLS 拒绝）→ `422 Unprocessable Entity`（`DATA_AGENT_ERROR`）
  - 兜底未捕获异常 → `500 Internal Server Error`（`INTERNAL_ERROR`）

### 1.4 标准 MCP Server（`McpServerController`）
- **核心文件**：`src/main/java/io/opendataagent/controller/McpServerController.java`
- 提供标准 JSON-RPC 2.0 端点 **`POST /mcp`**（支持 `initialize`、`notifications/initialized`、`ping`、`tools/list`、`tools/call`），暴露 4 个严格只读的语义工具：
  1. `query_business_data`：走 `SemanticQueryPipeline.runNonInteractive(...)`，自动携带 `UserContextResolver` 解析的用户上下文与 `domain`，受完整 AST 白名单与只读池保护。
  2. `analyze_root_cause`：走 `RootCauseAnalysisService` 做确定性多维下钻归因。
  3. `list_metrics`：返回已治理指标目录与业务口径。
  4. `list_metadata`：返回实体、维度与命名过滤规则概览。
- **硬边界拦截**：内置 `FORBIDDEN_SQL_ARG_KEYS`（`sql`、`raw_sql`、`sql_query`、`jdbc_params` 等），任何试图传入原始 SQL 的 MCP 工具调用一律直接报 `-32602 Invalid Params` 拒绝。

---

## 第 2 站：Service 编排与多轮记忆 — Fast-Path 分流、中英文追问改写与独立 Trace

- **核心文件**：
  - `src/main/java/io/opendataagent/service/impl/DataAgentServiceImpl.java`
  - `src/main/java/io/opendataagent/agent/DataAgentFactory.java` & `DataAgentTools.java`
  - `src/main/java/io/opendataagent/memory/QueryPreprocessor.java` & `QueryContextRewriter.java`
  - `src/main/java/io/opendataagent/memory/impl/RedisSessionSnapshotStore.java`
  - `src/main/java/io/opendataagent/controller/MemoryController.java` & `service/MemoryManagementService.java`
  - `src/main/java/io/opendataagent/agent/trace/HostTraceRecorder.java` & `HostTraceRecord.java`

### 2.1 中英文 Direct Fast-Path vs Host `ReActAgent`
`DataAgentServiceImpl.isEligibleForDirectSqlFastPath(question)` 做保守前置判定：
- 开启 `data-agent.fast-path.enabled=true`；
- 非复合多问（排除中文「顺便/并且/分别查」与英文 `and also` / 多问号等）；
- 非归因诊断（排除中文「为什么/根因/归因」与英文 `why` / `root cause` / `reason` 等）；
- 非上下文元对话（排除「刚才/怎么算/explain」等）；
- 非省略追问（`QueryContextRewriter.shouldRewrite(text)` 为 `false`）；
- `RuleIntentClassifier.tryMatch(text)` 明确命中业务查数意图（`METRIC_QUERY` / `DIMENSION_ANALYSIS` / `DETAIL_QUERY`）。

**两条执行路径**：
- **命中 Fast-Path（85%+ 常规查数）**：直接跳进 `SqlHitlRunner.runDetailed(...)`，省掉 Host 派发和复述 2 次 LLM 调用；默认 0ms 输出零幻觉确定性摘要（可配 `data-agent.fast-path.llm-summary=true` 切流式 LLM 润色），并在后台虚拟线程把本轮问答异步同步到 Redis `AgentState`，确保下一轮如果追问「why did yield drop?」切回 Host `ReActAgent` 时上下文无缝衔接。
- **未命中 Fast-Path**：进入 `DataAgentFactory` 构造的无状态 `ReActAgent`（启动期预扫描 `@Tool` 生成 `templateToolkit`，每次请求 `copy()` 零反射），调用本地进程内工具 `call_sql_agent` 或 `analyze_root_cause`，并结合 `MemoryProfileService`（30s TTL 缓存 + 虚拟线程并行查 PG 用户画像与历史摘要）。

### 2.2 中英文追问改写与 3 轮 Redis 快照栈
- `QueryPreprocessor.preprocess(sid, uid, query)` 先跑纯内存正则 `QueryContextRewriter.shouldRewrite(trimmed)`（~0.001ms）：
  - **独立完整问句直接原样放行**（0 Redis / 0 PG / 0 LLM）。
  - **命中省略/指代特征**（中文「那焊装车间呢 / 改按产线 / 换成夜班」或英文 `what about` / `how about` / `instead` / `change to` / `only for` / `compare with` / `also`）时，才从 `RedisSessionSnapshotStore` 读取最近 **3 轮语义快照栈**（`metric` / `dimensions` / `filters` / `timeRange` / `question`），由 `fast` 档 LLM 补全为自包含问句。

### 2.3 薄 `MemoryController` + `MemoryManagementService` + 显式 PG XML Mapper
- `MemoryController`（`/api/v1/memory/session/{sessionId}` 与 `/user/{userId}` 的 `GET`/`DELETE`）现在是彻底的薄控制层，单行委托给 `MemoryManagementService`。
- `MemoryManagementService` 全面淘汰了旧版 `LambdaQueryWrapper`，改用 `src/main/resources/mapper/memory/` 下的 3 个显式 PostgreSQL Mapper XML（`MemorySessionArchiveMapper.xml`、`MemorySessionSummaryMapper.xml`、`MemoryUserProfileMapper.xml`，零 `SELECT *`，显式列名）。

### 2.4 独立 `traceId` 多轮链路追踪（`HostTraceRecorder`）
- `HostTraceRecord` 新增 UUID `traceId`（同时保留 `durationMs` 耗时字段）；
- `HostTraceRecorder` 内部以 `records`（`Map<traceId, HostTraceRecord>`）保存同会话所有历史轮次，再维护 `latestTraceBySession`（`sessionId -> latest traceId`）二级索引：
  - `GET /api/v1/traces/{traceId}` 精确返回指定一轮；
  - `GET /api/v1/traces/{sessionId}` 返回该会话最新一轮，同会话多轮提问再也不会互相覆盖。

---

## 第 3 站：元数据检索与三种语义建模输入

这一站解决两个问题：**语义元数据怎么进系统**，以及**用户提问时怎么在毫秒内精准捞出相关菜单项**。

### 3.1 三种语义建模方式（均幂等写入 `data_agent.dsl_*`）
1. **原生 SQL 初始化**：见 `docker/initdb/01_schema_metadata.sql`（12 张 `dsl_*` 表）与 `03_demo_manufacturing.sql`。
2. **自动扫描冷启动（`MetadataBootstrapService`）**：`POST /api/v1/metadata/bootstrap` 扫描目标 PostgreSQL 库的 `information_schema` 与 `pg_constraint` 外键自动生成实体/属性/关系/指标/枚举草稿，审阅后 `POST /api/v1/metadata/bootstrap/apply` 幂等入库。v0.5.0 修复了非 `public` schema 下 `physical_table`（`schema.table`）与 `buildRelations` / `buildCountMetric` / `buildSumMetric` / `sampleEnumDimension` 表名不一致的 Bug。
3. **声明式 YAML 语义建模（Model as Code，`SemanticModelYamlService`）**：
   - **核心文件**：`src/main/java/io/opendataagent/semantic/model/SemanticModelYamlService.java`、`SemanticModelYamlModels.java`、参考模板 `examples/semantic-model-manufacturing.yaml`。
   - **安全防反序列化**：强制使用 SnakeYAML **`SafeConstructor`** + 加固 `LoaderOptions`（禁止重复 Key、限制最大别名数 `50`、最大嵌套深度 `50`、最大体积 `5MB`），彻底拦截 `!!javax.script...` 等恶意 YAML Tag 攻击。
   - **三接口闭环**：
     - `GET /api/v1/metadata/yaml/export?domain=...`：导出可读 YAML，明文数据源密码自动脱敏为 `${DATASOURCE_<CODE>_PASSWORD}` 占位符。
     - `POST /api/v1/metadata/yaml/validate`：校验编码格式、跨对象引用完整性、`filter_scope`、`relation_type`、`polarity`、PostgreSQL-only `dialect`/`jdbcUrl` 与 `goldenCase.dslJson` 可解析性。
     - `POST /api/v1/metadata/yaml/apply`：校验通过后在事务内经 `@Qualifier("jdbcTemplate")` 对 `data_agent.dsl_*` 11 张表执行幂等 `INSERT ... ON CONFLICT (...) DO UPDATE`，成功后调用 `metaDataService.evictCache()` 并按需触发 `DslEmbeddingSeedService.reindex(false)`。

### 3.2 混合 RRF 检索与内存词法索引（`DslRetriever`）
- **核心文件**：`src/main/java/io/opendataagent/tools/DslRetriever.java`、`config/EmbeddingClient.java`、`semantic/metadata/DslMetaDataServiceImpl.java`
- **四层检索加速**：
  1. **pgvector HNSW 余弦索引**：8 张 `dsl_*` 向量表与 `memory_session_summary(summary_embedding)` 均通过 `USING hnsw (... vector_cosine_ops)` 加速 `<=>` 向量召回（见 `01_schema_metadata.sql`、`02_schema_memory.sql`、`docker/migrations/v0.5.0_upgrade.sql`）。
  2. **基于 `cacheVersion` 的不可变 `LexicalIndex` 内存词法索引**：`DslRetriever` 不再每次请求重复拉取全量元数据与 `DslDimensionValue` 枚举表并重复小写化；而是按 `metaDataService.getCacheVersion()` 缓存预小写化、预拆 bigram 的内存索引，元数据不变时零重复构建，变更驱逐后自动重建。
  3. **虚拟线程 6 路并行 pgvector + RRF 融合 + 自动降级**：冷查询时用 `Executors.newVirtualThreadPerTaskExecutor()` 并行执行 6 路向量检索，并与词法/维度枚举/同义词/命名过滤规则做 RRF 倒排融合；本地未部署 Embedding 服务时 `EmbeddingClient` 自动触发 30s 离线熔断，无缝降级为纯内存词法 + 枚举匹配。
  4. **领域无关中英文意图与澄清**：`RuleIntentClassifier` 与 `QueryClarificationService` 已全面清除旧版制造业硬编码词，统一改为领域无关中英文通用规则与澄清策略。

---

## 第 4 站：闭环编译、高级语义 DSL 与 PostgreSQL 原生翻译

这是整个平台的确定性大脑：**大模型绝不碰 SQL，所有校验、JOIN、防扇出、高级分析语法与 PG 翻译全在服务端闭环完成**。

### 4.1 确定性闭环编译管线（`SemanticQueryPipeline`）
- **核心文件**：`src/main/java/io/opendataagent/semantic/pipeline/SemanticQueryPipeline.java`、`CompiledQueryPlan.java`
- **执行流程**：
  1. **Step 0（0-LLM 极速直通）**：优先按 `(LocalDate.now(SemanticTimeRange.getDefaultZoneId()), domain, intent, metaCacheVersion, normalizedQuestion)` 查 Compiled DSL Cache，未命中再查 Golden Case 精确匹配；**命中后仍 100% 走下方完整实时校验、实时日期展开、实时用户 RLS 富化与实时 EXPLAIN**。
  2. **Step 1（最多 3 轮自修复循环，`dsl.pipeline.max-compile-attempts`）**：
     - `DslGenerationTool`（当前日期统一对齐 `LocalDate.now(SemanticTimeRange.getDefaultZoneId())`，首轮按复杂度路由 `fast`/`strong` + JSON Mode，重试自动升级 `strong` 并带回精确错误反馈）
     - → `SemanticDslValidator`（语义校验）
     - → `SemanticDslEnricher`（语义富化）
     - → `PostgreSqlTranslator`（原生 PG SQL 翻译）
     - → `SqlSafetyValidator`（JSqlParser PG AST 安全审计）
     - → `SqlExecuteTool.explainSql()`（真实连只读 PG 执行 `EXPLAIN (FORMAT JSON)`）
  3. **封印不可变计划**：编译通过后封装为 `public final class CompiledQueryPlan`（全 `final` 字段 + 不可变 `params` + CAS `tryConsume()`），交付后续 HITL 审批与执行。

### 4.2 v0.5.0 语义校验与富化升级（`SemanticDslValidator` & `SemanticDslEnricher`）
- **核心文件**：
  - `src/main/java/io/opendataagent/model/dto/dsl/SemanticQueryDSL.java`、`SemanticFilter.java`、`SemanticWindowRank.java`、`EnrichedQueryDSL.java`
  - `src/main/java/io/opendataagent/semantic/validator/SemanticDslValidator.java`
  - `src/main/java/io/opendataagent/semantic/enricher/SemanticDslEnricher.java`
- **P0 关键修复**：
  - **`table_alias` 角色扮演关联**：`ensureJoinsForEntity` 记录 `entityTableAliases`，所有维度/属性/过滤/排序/系统过滤/RLS 均先建立 JOIN 再按已解析的 `table_alias` 限定列，同一物理表以不同别名关联时零冲突。
  - **精准 `isTautologyFilter`**：仅跳过 `1=1`/`0=0`/`'1'='1'`/`true` 等真正恒真式，不再误删 `approved_at IS NOT NULL` 等合法业务系统过滤。
  - **精确 `LIKE` 下划线转义**：对不含显式 `%` 但含 `_` 或 `\` 的模糊值（如 `PRD_S01`），自动转义并生成 `LIKE ? ESCAPE '\'` 包裹 `%...%`，既模糊匹配又避免 `_` 误当单字通配符。
- **P2 高级语义 DSL 能力**：
  1. **嵌套 `OR`/`AND` 条件组（`SemanticFilter.logic` + `children`）**：递归校验与富化为带括号的参数化 `WhereColumn`（如 `(work_orders.status = ? OR work_orders.shift = ?)`），严格保持 JDBC `?` 参数顺序，完全向后兼容扁平 `filters`。
  2. **分页偏移（`offset`）**：校验 `offset >= 0`，配合 `limit` 翻译为 `LIMIT x OFFSET y`。
  3. **分组 Top-N 窗口排名（`SemanticWindowRank` / `EnrichedWindowRank`）**：支持 `partitionBy`、`orderBy`、`topN`、`rankFunction`（`ROW_NUMBER` / `RANK` / `DENSE_RANK`）、`rankAlias`（默认 `rn`）。
  4. **缺失时间桶补零（`fillMissingBuckets`）**：在 `EnrichedQueryDSL.TimeBucket` 自动透传 `rangeStart` / `rangeEnd` 与 `SelectColumn.metric` 标记，供翻译器生成连续日历序列。
  5. **跨事实表多实体查询（`drillAcrossBranches`）**：当 `metrics` 横跨多个不同主实体且存在共享 `dimensions`/`timeDimension` 时，Validator 放行合法多主实体同维度聚合，Enricher 为每个主实体独立构造一条完整的 `EnrichedQueryDSL` 分支（各自独立跑 BFS JOIN、1:N 扇出防护、SYSTEM 过滤、RLS fail-closed，并强制同数据源校验）。
- **核心防线常驻**：BFS 最短 JOIN + `1:N` 扇出防重复求和 + 指标级 `filter_expression` 重写为 PG 原生 `FILTER (WHERE ...)` + `:user.<key>` Fail-Closed 行级权限参数化绑定。

### 4.3 100% PostgreSQL 原生翻译器（`PostgreSqlTranslator`）
- **核心文件**：`src/main/java/io/opendataagent/semantic/translator/AbstractDslTranslator.java`、`PostgreSqlTranslator.java`、`enums/SqlDialect.java`
- `SqlDialect` 保持唯一枚举 `POSTGRESQL`，拒绝任何非 PostgreSQL 配置与 JDBC URL。
- 核心原生 SQL 生成模式：
  - **时间分桶与同环比（红线）**：`CAST(DATE_TRUNC('month', col) AS DATE)` + `INTERVAL` 日历间隔自关联 + 首期时间窗自动预扩 + 外层裁回 + 标量对比 `FULL OUTER JOIN (... IS NOT DISTINCT FROM ...)`（严禁退回易错位的 `LAG()`）。
  - **占比分析（`SHARE`）**：`WITH base AS (...)` + `SUM(...) OVER ()`。
  - **分组 Top-N（`windowRank`）**：外层 CTE 链 `ranked_base -> ranked` 包装 `ROW_NUMBER()/RANK()/DENSE_RANK() OVER (PARTITION BY ... ORDER BY ...) AS "rn"` + `WHERE "rn" <= topN`。
  - **缺失时间桶补零（`fillMissingBuckets`）**：利用 PG 原生 `GENERATE_SERIES(CAST(? AS DATE), CAST(? AS DATE) - INTERVAL '1 day', INTERVAL '1 day/week/month')` 构建 `calendar_spine` CTE，配合 `dim_keys CROSS JOIN` 与 `LEFT JOIN`，并将指标列 `COALESCE(..., 0)`，精确维护参数顺序。
  - **跨事实表合并（`drillAcrossBranches`）**：每条分支编译为独立 CTE（`branch_0`, `branch_1`, ...），外层按共享维度与 `time_bucket` 做 `FULL OUTER JOIN (... IS NOT DISTINCT FROM ...)` 并用 `COALESCE` 合并维度列，无缝衔接 `windowRank` / `ORDER BY` / `LIMIT` / `OFFSET`。

---

## 第 5 站：AST 安全、EXPLAIN、分布式 HITL 与只读执行

- **核心文件**：
  - `src/main/java/io/opendataagent/semantic/security/SqlSafetyValidator.java`
  - `src/main/java/io/opendataagent/config/DataSourceConfig.java` & `BusinessDataSourceRouter.java`
  - `src/main/java/io/opendataagent/tools/SqlExecuteTool.java`
  - `src/main/java/io/opendataagent/agent/SqlHitlRunner.java`、`SqlConfirmRegistry.java`、`PendingSqlConfirm.java`

### 5.1 纯粹 PostgreSQL AST 安全白名单（`SqlSafetyValidator`）
- 基于 **JSqlParser 4.9** 解析 SQL 抽象语法树（内置 256 条线程安全 LRU 缓存）：
  - 仅允许单语句 `SELECT` 或只读 `WITH` CTE；拦截 `INSERT`/`UPDATE`/`DELETE`/`DROP`/`SELECT ... INTO`/`FOR UPDATE|SHARE` 与多语句分号注入。
  - 严格 PostgreSQL 安全函数白名单（放行聚合、窗口排名 `ROW_NUMBER`/`RANK`/`DENSE_RANK`、日期/数值/字符串函数，拦截 `pg_sleep`、`pg_read_file`、`dblink`、`set_config`、`lo_import` 等危险函数）。
  - 表值函数仅精确放行**无 schema 前缀的 `GENERATE_SERIES`**（且递归检查内部参数），拦截其余一切表值函数。
  - 严禁访问 `pg_catalog`、`information_schema`、`data_agent`、`pg_toast` 等系统/元数据 schema。
  - 递归收集 `EnrichedQueryDSL` 及其 `drillAcrossBranches` 全部授权物理表形成物理表白名单，防止未授权表混入。

### 5.2 双数据源隔离与 `EXPLAIN (FORMAT JSON)`（`SqlExecuteTool`）
- `SqlExecuteTool` 与 `BusinessDataSourceRouter` 显式注入 `@Qualifier("businessJdbcTemplate")`，与 `@Primary` 的读写元数据库 `metaDataSource` 物理隔离（`ArchitectureGuardsTest` 硬性守护）。
- 业务连接池（含 `dsl_datasource` 多 PG 库动态路由）强制四重保护：
  1. 独立只读角色 `data_agent_reader`（仅对业务 schema 有 `SELECT` 权限，对 `data_agent` 零权限）
  2. `readOnly = true` + `SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY`
  3. 会话级 `statement_timeout`（默认 `10000ms`）
  4. JDBC `maxRows`（默认 `500`）
- 编译阶段真实执行 `EXPLAIN (FORMAT JSON)`，提取 `Total Cost` 与 `Plan Rows` 喂给智能 HITL。

### 5.3 智能 HITL 与多节点 Redis Pub/Sub 同步（`SqlHitlRunner` & `SqlConfirmRegistry`）
- **不可变计划契约**：`PendingSqlConfirm` 持有 `private final CompiledQueryPlan`，审批卡片展示的 SQL 与最终执行的是同一不可变对象（`plan.tryConsume()` CAS 防重放），彻底消除 TOCTOU 篡改风险。
- **有效超时控制**：`SqlHitlRunner.runDetailed(query, chatCtx, timeoutMs)` 传入的 `timeoutMs > 0` 时精确生效，否则回退 `confirmRegistry.getTimeoutMs()`。
- **跨节点分布式同步（优雅降级）**：开启 `data-agent.distributed.redis-sync-enabled=true` 且存在 Redis 时：
  - **HITL 审批同步（`SqlConfirmRegistry`）**：挂起节点写带 TTL 的 `data-agent:hitl:pending:<confirmId>`；当负载均衡把 `POST /api/v1/chat/confirm` 打到另一台实例时，该节点经 Pub/Sub 频道 **`data-agent:hitl:decision`** 广播审批决定，原挂起节点瞬间唤醒 `CompletableFuture` 继续推流！
  - **元数据与 DSL 缓存失效同步（`DslMetaDataServiceImpl` + `SemanticQueryPipeline`）**：任意节点修改元数据调用 `evictCache()` 时，通过 Pub/Sub 频道 **`data-agent:metadata:evict`**（带 `nodeId` 防自回环）广播给全集群，各节点自动 `evictLocalCache()` 并清空本地 `dslCache`。
  - 无 Redis 或 Redis 不可用时自动无缝退回本机内存模式，不影响单测与单机部署。

---

## 第 6 站：零构建单文件前端与准确率飞轮闭环（`index.html`）

- **核心文件**：`src/main/resources/static/index.html`（零 Node/npm 构建链、零外部 HTTP(S) CDN 依赖，离线可用）
- **核心通信与安全机制**：
  1. **默认 `POST /api/v1/chat` + 标准多行 SSE 解析**：`streamWithFetch` 通过 `POST` JSON Body 发送 `sessionId`、`question`、`domain`，请求头携带 `X-API-KEY` 与可选 `X-User-Context`；按标准 SSE 空行边界（`/\r?\n\r?\n/`）切分事件，多行 `data:` 用 `\n` 正确拼接，保证开启 API Key 后 `[SQL确认待审批]` 与 `[QUERY_RESULT_JSON]` 100% 稳定渲染。
  2. **彻底防 XSS**：`escapeHtml` 完整转义 `& < > " '`；全文件零内联 `onclick`/`onchange` 字符串拼接，全部改用 `document.createElement` + `textContent` + `addEventListener`。
  3. **多轮 Trace 精确展示**：读取 `t.durationMs ?? t.totalDurationMs ?? 0`，按 `t.traceId || t.sessionId` 独立展示每轮耗时与步骤时间线。
- **完整飞轮与 6 标签语义建模工作台**：
  - **顶部工具栏**：内置 `Domain` 切换（自动刷新对应业务域推荐问题）与 `User Context (JSON)` 配置弹窗（一键本地测试 `:user.<key>` RLS）。
  - **结果卡片飞轮动作**：每条结构化查询卡片除 `SQL`、`Export CSV`、离线 SVG 自动图表外，直接提供 **`★ Save Golden`**（`POST /api/v1/metadata/golden-cases`）与 **`👎 Report Issue`**（`POST /api/v1/metadata/bad-cases/feedback`）。
  - **右侧 6 标签工作台抽屉**：
    1. `Metadata`：元数据概览、`Seed Missing Embeddings` / `Force Reindex All`、PG 多库列表与 `Reload Pools`；
    2. `Bad Cases`：查看 `PENDING` 失败案例、编辑 `correctedDsl`、一键 `Promote to Golden` 或 `Dismiss`；
    3. `Bootstrap`：`Generate Draft` 扫描 PG 库结构 → 预览编辑 JSON → `Apply & Reindex`；
    4. `YAML Model`：`Export Current YAML` → 编辑粘贴 → `Validate` → `Apply`（含完整错误/告警提示）；
    5. `Traces`：每轮独立 Trace 列表与步骤耗时明细；
    6. `Memory`：查看 Redis 短期状态、3 轮快照、PG `summary` 会话摘要与用户画像，支持一键 `Reset Session Memory`。

---

## 第 7 站：质量护栏、14 个月动态 Demo 与可复现评测体系

为确保开源协作与 Agent 迭代永不破坏核心架构，v0.5.0 建立了四层自动化保障：

1. **静态与反射架构守卫（`src/test/java/io/opendataagent/arch/ArchitectureGuardsTest.java`）**：
   每次 `mvn test` 自动校验 7 条红线（14/14 用例，含反例自测）：LLM `@Tool` 禁止接触原始 SQL / `SqlExecuteTool`、HITL `CompiledQueryPlan` / `PendingSqlConfirm` 不可变、业务路径强制 `@Qualifier("businessJdbcTemplate")`、Mapper XML 纯 PG 显式字段、迁移脚本 100% 幂等无破坏性语句、资源目录零密钥 & 前端零构建无 CDN、零远端 Agent 调用与零旧命名残留。
2. **14 个月动态智能制造 Demo 数据（`docker/initdb/03_demo_manufacturing.sql`）**：
   基于 `CURRENT_DATE` 用 PostgreSQL `generate_series` 确定性生成约 **160 条跨 14 个月工单数据**（覆盖去年同期、上季、上月、本月、近 30 天、近 7 天、昨日、今日，含 `COMPLETED`/`DELAYED`/`IN_PROGRESS` 及冲压/焊装/总装不同良率与停机分布），开箱即支持同比、环比、趋势与双期归因，且 `ON CONFLICT (order_no) DO NOTHING` 100% 幂等。
3. **Testcontainers 真实 PostgreSQL 集成测试（`src/test/java/io/opendataagent/integration/PostgresIntegrationTest.java`）**：
   基于 `pgvector/pgvector:pg16`（`@Testcontainers(disabledWithoutDocker = true)`，无 Docker 宿主机自动优雅跳过），自动加载 `01..03*.sql` 与双次幂等执行 `v0.5.0_upgrade.sql`，实测全部 9 个 HNSW 索引、14 个月动态数据完整性、`data_agent_reader` 写拒绝与 `data_agent` schema 隔离、真实 PG `EXPLAIN (FORMAT JSON)` 及跨年 YoY 查询。
4. **多领域可复现离线评测基准（`Nl2Dsl2SqlBenchmarkRunnerTest` + `benchmark_multi_domain.json`）**：
   覆盖 **智能制造（12 场景）+ 电商订单（12 场景）= 24 场景**（11 类题型：单指标、多维对比、过滤指标、时间趋势、同环比、占比、明细分页、嵌套 OR、分组 Top-N、RLS 绑定与 fail-closed、1:N 扇出拦截），全链路经 `SemanticDslValidator -> SemanticDslEnricher -> PostgreSqlTranslator -> SqlSafetyValidator`，输出精确编译通过率、PG SQL+AST 验证率与平均/P95 延迟统计（详见 [docs/benchmark.md](benchmark.md)）。

---

## 附录 A：v0.5.0 核心配置速查（`application.yaml`）

| 配置项 | 环境变量 | 默认值 | 作用 |
|---|---|---|---|
| `data-agent.security.api-key-required` | `API_KEY_REQUIRED` | `false` | 生产环境设为 `true` 强制开启常量时间 `X-API-KEY` 鉴权 |
| `data-agent.security.user-context-mode` | `DATA_AGENT_USER_CONTEXT_MODE` | `header` | RLS 身份解析模式：`header`（本地）\| `signed`（HMAC-SHA256）\| `jwt`（HS256 Bearer） |
| `data-agent.security.user-context-secret` | `DATA_AGENT_USER_CONTEXT_SECRET` | 空 | `signed`/`jwt` 模式验签密钥（为空时 fail-closed） |
| `data-agent.distributed.redis-sync-enabled` | `DATA_AGENT_REDIS_SYNC_ENABLED` | `true` | 开启多节点 Redis Pub/Sub（HITL 审批同步 & 元数据/DSL 缓存失效广播） |
| `agentscope.a2a.server.enabled` | `DATA_AGENT_CARD_ENABLED` | `false` | AgentCard 服务端点默认关闭，按需显式开启 |
| `data-agent.fast-path.enabled` | `DATA_AGENT_FAST_PATH_ENABLED` | `true` | 开启单意图查数直通通道（跳过 Host 派发 LLM） |
| `data-agent.fast-path.llm-summary` | `DATA_AGENT_FAST_PATH_LLM_SUMMARY` | `false` | `false` 用 0ms 零幻觉确定性摘要；`true` 走轻量流式 LLM 总结 |
| `dsl.translator.dialect` / `dsl.dialect` | `DSL_DIALECT` | `postgresql` | 固定 PostgreSQL 原生翻译器 |
| `dsl.time.zone` | `DSL_TIME_ZONE` | `Asia/Shanghai` | 全局相对时间与 DSL 缓存键统一时区 |
| `dsl.metadata.cache-ttl-ms` | `DSL_METADATA_CACHE_TTL_MS` | `60000` | 元数据目录内存缓存 TTL（变更接口自动 `evictCache` 并广播） |
| `dsl.pipeline.dsl-cache-enabled` | `DSL_PIPELINE_DSL_CACHE_ENABLED` | `true` | 开启已编译 `SemanticQueryDSL` 缓存（命中仍实时富化 RLS 与实时查库） |

---

## 附录 B：全链路核心类速查表 & 推荐阅读顺序（1 → 12）

建议顺着调用栈对照单测（`SecurityAndApiTest`、`McpServerControllerTest`、`ChatFastPathOptimizationTest`、`BaseCaseRegressionSuiteTest`、`Nl2Dsl2SqlBenchmarkRunnerTest`）断点精读：

| 阅读顺序 | 文件路径 | 一句话职责 |
|---|---|---|
| 1 | `config/ApiKeyAuthFilter.java` & `config/DefaultUserContextResolver.java` | 常量时间 API Key 网关（防静态后缀/`..` 绕过）与可插拔身份解析（`header`/`signed`/`jwt`） |
| 2 | `controller/DataAgentController.java`、`McpServerController.java`、`GlobalExceptionHandler.java` | `POST/GET /api/v1/chat` SSE、`POST /mcp` JSON-RPC 2.0 入口与统一 400/422/500 异常处理 |
| 3 | `service/impl/DataAgentServiceImpl.java` & `agent/trace/HostTraceRecorder.java` | 中英文 Fast-Path 分流、Host `ReActAgent` 编排、双通道 SSE 合并与独立 `traceId` 追踪 |
| 4 | `memory/QueryPreprocessor.java`、`QueryContextRewriter.java`、`service/MemoryManagementService.java` | 独立问句短路、中英文 3 轮快照追问改写与显式 PG XML Mapper 记忆管理 |
| 5 | `semantic/metadata/DslMetaDataServiceImpl.java` & `semantic/model/SemanticModelYamlService.java` | 元数据 TTL 缓存 + Redis Pub/Sub 失效广播；SnakeYAML `SafeConstructor` 声明式 YAML 建模 |
| 6 | `tools/DslRetriever.java` & `config/EmbeddingClient.java` | pgvector HNSW 6 路虚拟线程并行检索、`cacheVersion` `LexicalIndex` 融合与 30s 离线熔断 |
| 7 | `semantic/pipeline/SemanticQueryPipeline.java` & `CompiledQueryPlan.java` | **核心引擎**：0-LLM Cache/Golden 直通、最多 3 轮自修复闭环、不可变单次消费执行计划 |
| 8 | `tools/DslGenerationTool.java` & `semantic/validator/SemanticDslValidator.java` | 分层模型生成 DSL（对齐 `dsl.time.zone`）与全规则校验（含 OR 组/Top-N/分页/跨事实表） |
| 9 | `semantic/enricher/SemanticDslEnricher.java` | `table_alias`、BFS JOIN、1:N 扇出防护、嵌套 OR、`windowRank`、`drillAcrossBranches`、`LIKE ESCAPE` 与 Fail-Closed RLS |
| 10 | `semantic/translator/PostgreSqlTranslator.java` & `semantic/security/SqlSafetyValidator.java` | 100% 原生 PG SQL 翻译（日历同环比/`GENERATE_SERIES` 补零/CTE 排名/Drill-across）与纯粹 PG AST 白名单 |
| 11 | `agent/SqlHitlRunner.java`、`SqlConfirmRegistry.java`、`tools/SqlExecuteTool.java` | 智能 HITL、Redis Pub/Sub 跨节点审批唤醒、`EXPLAIN` 预检、只读 PG 隔离执行与结果直出 |
| 12 | `src/main/resources/static/index.html` & `src/test/java/io/opendataagent/arch/ArchitectureGuardsTest.java` | 零构建 6 标签飞轮工作台前端与 7 大静态/反射架构守卫 |
