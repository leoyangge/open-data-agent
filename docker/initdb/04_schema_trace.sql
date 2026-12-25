-- Open Data Agent v0.6.0: Persistent Execution Trace Schema (PostgreSQL)
CREATE SCHEMA IF NOT EXISTS data_agent;

CREATE TABLE IF NOT EXISTS data_agent.trace_execution_log (
    id                BIGSERIAL PRIMARY KEY,
    trace_id          VARCHAR(64) NOT NULL UNIQUE,
    session_id        VARCHAR(64) NOT NULL,
    user_id           VARCHAR(64),
    channel           VARCHAR(32) NOT NULL DEFAULT 'CHAT',
    tool_name         VARCHAR(64),
    domain_code       VARCHAR(64) NOT NULL DEFAULT 'default',
    question          TEXT,
    intent            VARCHAR(32),
    tier              VARCHAR(32),
    model_name        VARCHAR(128),
    status            VARCHAR(32) NOT NULL DEFAULT 'RUNNING',
    dsl_json          TEXT,
    compiled_sql      TEXT,
    explain_cost      DOUBLE PRECISION,
    explain_plan_rows BIGINT,
    row_count         INT,
    hitl_approved     BOOLEAN,
    failure_stage     VARCHAR(64),
    error_message     TEXT,
    steps_json        TEXT,
    tool_calls_json   TEXT,
    llm_calls_json    TEXT,
    start_time_ms     BIGINT NOT NULL,
    end_time_ms       BIGINT,
    duration_ms       BIGINT NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS ix_trace_execution_log_session_id
    ON data_agent.trace_execution_log (session_id);
CREATE INDEX IF NOT EXISTS ix_trace_execution_log_channel
    ON data_agent.trace_execution_log (channel);
CREATE INDEX IF NOT EXISTS ix_trace_execution_log_status
    ON data_agent.trace_execution_log (status);
CREATE INDEX IF NOT EXISTS ix_trace_execution_log_start_time_ms
    ON data_agent.trace_execution_log (start_time_ms DESC);
CREATE INDEX IF NOT EXISTS ix_trace_execution_log_created_at
    ON data_agent.trace_execution_log (created_at DESC);
CREATE INDEX IF NOT EXISTS ix_trace_execution_log_domain_code
    ON data_agent.trace_execution_log (domain_code);

COMMENT ON TABLE data_agent.trace_execution_log IS 'Open Data Agent 全链路执行追踪日志表（覆盖 Chat 与 MCP 入口的 DSL/SQL/阶段耗时/工具与 LLM 调用明细）';
COMMENT ON COLUMN data_agent.trace_execution_log.id IS '自增主键';
COMMENT ON COLUMN data_agent.trace_execution_log.trace_id IS '单轮追踪唯一标识（UUID）';
COMMENT ON COLUMN data_agent.trace_execution_log.session_id IS '会话标识';
COMMENT ON COLUMN data_agent.trace_execution_log.user_id IS '用户标识（可空）';
COMMENT ON COLUMN data_agent.trace_execution_log.channel IS '请求通道（CHAT / CHAT_FAST_PATH / CHAT_REACT / MCP）';
COMMENT ON COLUMN data_agent.trace_execution_log.tool_name IS 'MCP 工具名或调用入口名称（可空）';
COMMENT ON COLUMN data_agent.trace_execution_log.domain_code IS '所属业务域编码（默认 default）';
COMMENT ON COLUMN data_agent.trace_execution_log.question IS '用户原始问句或查询请求';
COMMENT ON COLUMN data_agent.trace_execution_log.intent IS '识别出的查询意图类型';
COMMENT ON COLUMN data_agent.trace_execution_log.tier IS '路由复杂度档位（fast / strong）';
COMMENT ON COLUMN data_agent.trace_execution_log.model_name IS '实际调用的 LLM 模型名称';
COMMENT ON COLUMN data_agent.trace_execution_log.status IS '执行状态（RUNNING / COMPLETED / FAILED / CANCELLED）';
COMMENT ON COLUMN data_agent.trace_execution_log.dsl_json IS '生成的结构化语义查询 DSL JSON';
COMMENT ON COLUMN data_agent.trace_execution_log.compiled_sql IS '编译翻译后的最终只读 PostgreSQL SQL';
COMMENT ON COLUMN data_agent.trace_execution_log.explain_cost IS 'PostgreSQL EXPLAIN 预估执行代价';
COMMENT ON COLUMN data_agent.trace_execution_log.explain_plan_rows IS 'PostgreSQL EXPLAIN 预估扫描行数';
COMMENT ON COLUMN data_agent.trace_execution_log.row_count IS 'SQL 实际返回行数';
COMMENT ON COLUMN data_agent.trace_execution_log.hitl_approved IS 'HITL 人工审批结果（true 批准 / false 拒绝 / null 免审或未触发）';
COMMENT ON COLUMN data_agent.trace_execution_log.failure_stage IS '失败所处阶段（如 INTENT / DSL_GEN / DSL_VALIDATE / SQL_EXECUTE 等）';
COMMENT ON COLUMN data_agent.trace_execution_log.error_message IS '失败或取消原因描述';
COMMENT ON COLUMN data_agent.trace_execution_log.steps_json IS '执行阶段时间线 JSON 数组';
COMMENT ON COLUMN data_agent.trace_execution_log.tool_calls_json IS '工具调用记录 JSON 数组';
COMMENT ON COLUMN data_agent.trace_execution_log.llm_calls_json IS 'LLM 调用耗时与 Token 用量 JSON 数组';
COMMENT ON COLUMN data_agent.trace_execution_log.start_time_ms IS '执行开始时间戳（毫秒）';
COMMENT ON COLUMN data_agent.trace_execution_log.end_time_ms IS '执行结束时间戳（毫秒，运行中可空）';
COMMENT ON COLUMN data_agent.trace_execution_log.duration_ms IS '总执行耗时（毫秒）';
COMMENT ON COLUMN data_agent.trace_execution_log.created_at IS '记录入库时间';
