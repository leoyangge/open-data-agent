-- Open Data Agent v0.6.0 Idempotent Schema Upgrade (Smart Manufacturing MES/QMS/EAM Suite)
-- Safe to run repeatedly on existing v0.4.0 / v0.5.0 databases without data loss.

-- =====================================================================
-- 1. Enhance demo_factory.work_orders for OEE & hourly trend analytics
-- =====================================================================
ALTER TABLE demo_factory.work_orders
    ADD COLUMN IF NOT EXISTS started_at TIMESTAMPTZ NOT NULL DEFAULT now();
ALTER TABLE demo_factory.work_orders
    ADD COLUMN IF NOT EXISTS planned_runtime_minutes INT NOT NULL DEFAULT 480;
ALTER TABLE demo_factory.work_orders
    ADD COLUMN IF NOT EXISTS ideal_cycle_seconds NUMERIC(8,2) NOT NULL DEFAULT 50.00;

-- =====================================================================
-- 2. Add demo_factory.downtime_events & demo_factory.defect_records
-- =====================================================================
CREATE TABLE IF NOT EXISTS demo_factory.downtime_events (
    id               BIGSERIAL PRIMARY KEY,
    event_no         VARCHAR(32) NOT NULL UNIQUE,
    equipment_id     BIGINT NOT NULL REFERENCES demo_factory.equipments(id),
    line_id          BIGINT NOT NULL REFERENCES demo_factory.production_lines(id),
    work_order_id    BIGINT REFERENCES demo_factory.work_orders(id),
    fault_category   VARCHAR(32) NOT NULL,
    fault_code       VARCHAR(32) NOT NULL,
    fault_reason     VARCHAR(128) NOT NULL,
    start_time       TIMESTAMPTZ NOT NULL,
    end_time         TIMESTAMPTZ NOT NULL,
    duration_minutes INT NOT NULL,
    is_planned       BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX IF NOT EXISTS ix_downtime_events_start_time ON demo_factory.downtime_events (start_time);
CREATE INDEX IF NOT EXISTS ix_downtime_events_equipment ON demo_factory.downtime_events (equipment_id);

CREATE TABLE IF NOT EXISTS demo_factory.defect_records (
    id              BIGSERIAL PRIMARY KEY,
    record_no       VARCHAR(32) NOT NULL UNIQUE,
    work_order_id   BIGINT NOT NULL REFERENCES demo_factory.work_orders(id),
    equipment_id    BIGINT NOT NULL REFERENCES demo_factory.equipments(id),
    defect_category VARCHAR(32) NOT NULL,
    defect_code     VARCHAR(32) NOT NULL,
    defect_reason   VARCHAR(128) NOT NULL,
    defect_qty      INT NOT NULL,
    inspected_at    TIMESTAMPTZ NOT NULL,
    disposition     VARCHAR(32) NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_defect_records_inspected_at ON demo_factory.defect_records (inspected_at);
CREATE INDEX IF NOT EXISTS ix_defect_records_equipment ON demo_factory.defect_records (equipment_id);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'data_agent_reader') THEN
        GRANT SELECT ON ALL TABLES IN SCHEMA demo_factory TO data_agent_reader;
    END IF;
EXCEPTION
    WHEN insufficient_privilege THEN
        RAISE NOTICE 'Skipping reader grants due to non-superuser privileges';
END
$$;

-- =====================================================================
-- 3. Idempotent Smart Manufacturing Semantic Metadata Additions
-- =====================================================================
INSERT INTO data_agent.dsl_entity (entity_code, entity_name, entity_type, datasource_code, domain_code, physical_table, primary_key, default_time_column, description) VALUES
('downtime_event', '设备停机事件', 'ENTITY', 'default', 'manufacturing', 'downtime_events', 'id', 'start_time',   '设备停机与故障事件流水，关联具体设备与产线，用于设备停机时长、停机次数、故障分类与MTTR分析'),
('defect_record',  '质量不良记录', 'ENTITY', 'default', 'manufacturing', 'defect_records',  'id', 'inspected_at', '质量检验不良原因明细记录，关联工单与设备，用于不良原因柏拉图与返工/报废处置分析')
ON CONFLICT (entity_code) DO NOTHING;

INSERT INTO data_agent.dsl_attribute (entity_code, attribute_code, attribute_name, physical_column, data_type, attribute_type, is_queryable, is_aggregatable, description) VALUES
('work_order',     'planned_runtime_minutes', '计划稼动时长', 'planned_runtime_minutes', 'int',         'MEASURE',   TRUE, TRUE,  '工单班次计划可用运行分钟数（默认480分钟）'),
('work_order',     'ideal_cycle_seconds',     '标准节拍(秒)', 'ideal_cycle_seconds',     'numeric',     'MEASURE',   TRUE, TRUE,  '单件产品理论标准加工节拍（秒/件）'),
('work_order',     'started_at',              '开工时间',     'started_at',              'timestamptz', 'ATTRIBUTE', TRUE, FALSE, '工单实际开工时间戳（支持按小时趋势分析）'),
('downtime_event', 'event_no',                '停机事件编号', 'event_no',                'varchar',     'ATTRIBUTE', TRUE, FALSE, '唯一设备停机事件编号'),
('downtime_event', 'fault_category',          '故障分类',     'fault_category',          'varchar',     'ATTRIBUTE', TRUE, FALSE, '故障大类（MECHANICAL、ELECTRICAL、SENSOR、MATERIAL、CHANGEOVER）'),
('downtime_event', 'fault_code',              '故障代码',     'fault_code',              'varchar',     'ATTRIBUTE', TRUE, FALSE, '标准化设备故障代码'),
('downtime_event', 'fault_reason',            '故障原因',     'fault_reason',            'varchar',     'ATTRIBUTE', TRUE, FALSE, '设备停机故障详细原因描述'),
('downtime_event', 'start_time',              '停机开始时间', 'start_time',              'timestamptz', 'ATTRIBUTE', TRUE, FALSE, '停机事件开始时间戳'),
('downtime_event', 'end_time',                '停机结束时间', 'end_time',                'timestamptz', 'ATTRIBUTE', TRUE, FALSE, '停机事件恢复时间戳'),
('downtime_event', 'duration_minutes',        '停机持续分钟', 'duration_minutes',        'int',         'MEASURE',   TRUE, TRUE,  '单次设备停机持续分钟数'),
('downtime_event', 'is_planned',              '是否计划停机', 'is_planned',              'boolean',     'ATTRIBUTE', TRUE, FALSE, '是否计划内换型/维保停机（false为非计划故障停机）'),
('defect_record',  'record_no',               '质检不良单号', 'record_no',               'varchar',     'ATTRIBUTE', TRUE, FALSE, '唯一质量不良检验记录编号'),
('defect_record',  'defect_category',         '不良分类',     'defect_category',         'varchar',     'ATTRIBUTE', TRUE, FALSE, '质量不良大类（WELD_SPATTER、DIMENSIONAL、SURFACE_SCRATCH、TORQUE_FAIL、ALIGNMENT）'),
('defect_record',  'defect_code',             '不良代码',     'defect_code',             'varchar',     'ATTRIBUTE', TRUE, FALSE, '标准化质量缺陷代码'),
('defect_record',  'defect_reason',           '不良原因',     'defect_reason',           'varchar',     'ATTRIBUTE', TRUE, FALSE, '具体质量缺陷原因说明'),
('defect_record',  'inspected_defect_qty',    '质检不良数量', 'defect_qty',              'int',         'MEASURE',   TRUE, TRUE,  '本次质检记录的不良品数量'),
('defect_record',  'inspected_at',            '检验时间',     'inspected_at',            'timestamptz', 'ATTRIBUTE', TRUE, FALSE, '质量检验发生时间戳'),
('defect_record',  'disposition',             '处置方式',     'disposition',             'varchar',     'ATTRIBUTE', TRUE, FALSE, '不良品处置方式（REWORK返工、SCRAP报废、CONCESSION让步接收）')
ON CONFLICT (entity_code, attribute_code) DO NOTHING;

INSERT INTO data_agent.dsl_relation (relation_code, source_entity, target_entity, relation_type, join_type, join_condition, priority, description) VALUES
('rel_downtime_equipment', 'downtime_event', 'equipment',       'MANY_TO_ONE', 'LEFT JOIN', 'downtime_events.equipment_id = equipments.id',  10, '每次停机事件归属于具体生产设备'),
('rel_downtime_line',      'downtime_event', 'production_line', 'MANY_TO_ONE', 'LEFT JOIN', 'downtime_events.line_id = production_lines.id', 20, '每次停机事件关联所属产线'),
('rel_defect_work_order',  'defect_record',  'work_order',      'MANY_TO_ONE', 'LEFT JOIN', 'defect_records.work_order_id = work_orders.id', 10, '每条质检不良记录归属于生产工单'),
('rel_defect_equipment',   'defect_record',  'equipment',       'MANY_TO_ONE', 'LEFT JOIN', 'defect_records.equipment_id = equipments.id',   10, '每条质检不良记录关联责任设备')
ON CONFLICT (relation_code) DO NOTHING;

INSERT INTO data_agent.dsl_metric (metric_code, metric_name, metric_type, entity_code, aggregation_type, expression, filter_expression, dependent_entities, unit, precision_value, result_type, polarity, numerator_expression, denominator_expression, description) VALUES
('oee',                   '设备综合效率OEE', 'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(work_orders.good_qty * work_orders.ideal_cycle_seconds) * 100.0 / NULLIF(SUM(work_orders.planned_runtime_minutes) * 60.0, 0), 2)', NULL, NULL, '%', 2, 'NUMBER', 'POSITIVE', 'SUM(work_orders.good_qty * work_orders.ideal_cycle_seconds)', 'SUM(work_orders.planned_runtime_minutes) * 60.0', '设备综合效率 OEE = 时间开动率 × 性能开动率 × 良品率（良品标准工时 / 计划稼动总时长 × 100%）'),
('availability_rate',     '时间开动率',      'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0)) * 100.0 / NULLIF(SUM(work_orders.planned_runtime_minutes), 0), 2)', NULL, NULL, '%', 2, 'NUMBER', 'POSITIVE', 'SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0))', 'SUM(work_orders.planned_runtime_minutes)', '时间开动率/稼动率 = (计划稼动时长 - 停机时长) / 计划稼动时长 × 100%'),
('performance_rate',      '性能开动率',      'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(work_orders.actual_qty * work_orders.ideal_cycle_seconds) * 100.0 / NULLIF(SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0)) * 60.0, 0), 2)', NULL, NULL, '%', 2, 'NUMBER', 'POSITIVE', 'SUM(work_orders.actual_qty * work_orders.ideal_cycle_seconds)', 'SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0)) * 60.0', '性能开动率 = 实际产量标准工时 / 实际运行净时长 × 100%'),
('plan_achievement_rate', '计划达成率',      'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(work_orders.actual_qty) * 100.0 / NULLIF(SUM(work_orders.planned_qty), 0), 2)', NULL, NULL, '%', 2, 'NUMBER', 'POSITIVE', 'SUM(work_orders.actual_qty)', 'SUM(work_orders.planned_qty)', '生产计划达成率/完工率 = 实际产量 / 计划产量 × 100%'),
('defect_rate',           '不良率',          'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(work_orders.defect_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)', NULL, NULL, '%', 2, 'NUMBER', 'NEGATIVE', 'SUM(work_orders.defect_qty)', 'SUM(work_orders.actual_qty)', '生产不良率/废品率 = 不良数 / 实际产量 × 100%'),
('equipment_downtime',    '设备停机时长',    'STATISTICS', 'downtime_event', 'SUM',   'SUM(downtime_events.duration_minutes)', NULL, NULL, '分钟', 0, 'INTEGER', 'NEGATIVE', NULL, NULL, '按设备停机事件统计的累计停机持续分钟数'),
('downtime_count',        '停机次数',        'STATISTICS', 'downtime_event', 'COUNT', 'COUNT(downtime_events.id)', NULL, NULL, '次', 0, 'INTEGER', 'NEGATIVE', NULL, NULL, '设备停机故障发生总次数'),
('mttr_minutes',          '平均修复时间MTTR','STATISTICS', 'downtime_event', 'RATIO', 'ROUND(SUM(downtime_events.duration_minutes) * 1.0 / NULLIF(COUNT(downtime_events.id), 0), 2)', NULL, NULL, '分钟', 2, 'NUMBER', 'NEGATIVE', 'SUM(downtime_events.duration_minutes)', 'COUNT(downtime_events.id)', '平均故障修复时间 MTTR = 累计停机时长 / 停机次数'),
('defect_record_qty',     '质检不良数',      'STATISTICS', 'defect_record',  'SUM',   'SUM(defect_records.defect_qty)', NULL, NULL, '件', 0, 'INTEGER', 'NEGATIVE', NULL, NULL, '质量检验明细表统计的不良品总数')
ON CONFLICT (metric_code) DO NOTHING;

INSERT INTO data_agent.dsl_filter (filter_code, filter_name, entity_code, attribute_code, operator_type, filter_scope, expression, description, is_system) VALUES
('unplanned_downtime', '非计划停机', 'downtime_event', 'is_planned',  'EQ', 'NAMED', 'downtime_events.is_planned = false',     '排除计划换模维保后的非计划设备故障停机事件', FALSE),
('scrap_defect',       '报废不良',   'defect_record',  'disposition', 'EQ', 'NAMED', 'defect_records.disposition = ''SCRAP''', '处置方式为直接报废的严重质量缺陷记录', FALSE)
ON CONFLICT (filter_code) DO NOTHING;

INSERT INTO data_agent.dsl_dimension (dimension_code, dimension_name, entity_code, attribute_code, dimension_type, physical_column, description) VALUES
('equipment_name',  '设备名称', 'equipment',      'equipment_name',  'ATTRIBUTE', 'equipments.equipment_name',      '具体生产设备/机台名称'),
('equipment_type',  '设备类型', 'equipment',      'equipment_type',  'ENUM',      'equipments.equipment_type',      '设备工艺类别：PRESS、ROBOT、WELDER、SENSOR、AGV、TORQUE、VISION'),
('fault_category',  '故障分类', 'downtime_event', 'fault_category',  'ENUM',      'downtime_events.fault_category', '设备故障大类'),
('fault_reason',    '故障原因', 'downtime_event', 'fault_reason',    'ATTRIBUTE', 'downtime_events.fault_reason',   '设备停机具体故障原因'),
('defect_category', '不良分类', 'defect_record',  'defect_category', 'ENUM',      'defect_records.defect_category', '质量缺陷大类'),
('defect_reason',   '不良原因', 'defect_record',  'defect_reason',   'ATTRIBUTE', 'defect_records.defect_reason',   '具体质量不良原因描述'),
('disposition',     '处置方式', 'defect_record',  'disposition',     'ENUM',      'defect_records.disposition',     '不良品处置方式')
ON CONFLICT (dimension_code) DO NOTHING;

INSERT INTO data_agent.dsl_dimension_value (dimension_code, value_code, value_name, physical_value, description) VALUES
('fault_category',  'MECHANICAL',      '机械故障',   'MECHANICAL',      '机械传动与夹具类故障'),
('fault_category',  'ELECTRICAL',      '电气故障',   'ELECTRICAL',      '电气与变频控制类故障'),
('fault_category',  'SENSOR',          '传感器异常', 'SENSOR',          '视觉/激光传感器检测异常'),
('fault_category',  'MATERIAL',        '缺料等待',   'MATERIAL',        '物流上料等待停机'),
('fault_category',  'CHANGEOVER',      '换模换型',   'CHANGEOVER',      '计划换模换型调试'),
('defect_category', 'WELD_SPATTER',    '焊渣飞溅',   'WELD_SPATTER',    '焊接飞溅缺陷'),
('defect_category', 'DIMENSIONAL',     '尺寸超差',   'DIMENSIONAL',     '关键尺寸公差超标'),
('defect_category', 'SURFACE_SCRATCH', '表面划伤',   'SURFACE_SCRATCH', '冲压件外观表面划伤'),
('defect_category', 'TORQUE_FAIL',     '扭矩不合格', 'TORQUE_FAIL',     '拧紧枪扭矩检测不达标'),
('defect_category', 'ALIGNMENT',       '装配偏移',   'ALIGNMENT',       '定位或装配间隙偏移'),
('disposition',     'REWORK',          '返工',       'REWORK',          '返工修复处理'),
('disposition',     'SCRAP',           '报废',       'SCRAP',           '直接报废处理'),
('disposition',     'CONCESSION',      '让步接收',   'CONCESSION',      '评审让步接收')
ON CONFLICT DO NOTHING;

INSERT INTO data_agent.dsl_metric_dimension (metric_code, dimension_code, relation_type, is_required, description) VALUES
('oee',                   'workshop_name',   'GROUP', FALSE, '按车间统计OEE'),
('oee',                   'line_name',       'GROUP', FALSE, '按产线统计OEE'),
('oee',                   'shift',           'GROUP', FALSE, '按班次统计OEE'),
('availability_rate',     'workshop_name',   'GROUP', FALSE, '按车间统计时间开动率'),
('availability_rate',     'line_name',       'GROUP', FALSE, '按产线统计时间开动率'),
('plan_achievement_rate', 'workshop_name',   'GROUP', FALSE, '按车间统计计划达成率'),
('plan_achievement_rate', 'line_name',       'GROUP', FALSE, '按产线统计计划达成率'),
('defect_rate',           'workshop_name',   'GROUP', FALSE, '按车间统计不良率'),
('defect_rate',           'line_name',       'GROUP', FALSE, '按产线统计不良率'),
('equipment_downtime',    'equipment_name',  'GROUP', FALSE, '按设备统计停机时长'),
('equipment_downtime',    'fault_category',  'GROUP', FALSE, '按故障分类统计停机时长'),
('equipment_downtime',    'workshop_name',   'GROUP', FALSE, '按车间统计设备停机时长'),
('mttr_minutes',          'equipment_name',  'GROUP', FALSE, '按设备统计平均修复时间MTTR'),
('mttr_minutes',          'fault_category',  'GROUP', FALSE, '按故障分类统计MTTR'),
('defect_record_qty',     'defect_category', 'GROUP', FALSE, '按不良分类做柏拉图统计'),
('defect_record_qty',     'disposition',     'GROUP', FALSE, '按处置方式统计质检不良数'),
('defect_record_qty',     'equipment_name',  'GROUP', FALSE, '按设备统计质检不良数')
ON CONFLICT (metric_code, dimension_code) DO NOTHING;

INSERT INTO data_agent.dsl_synonym (synonym_text, object_type, object_code, standard_name, description) VALUES
('设备综合效率', 'METRIC',    'oee',                   '设备综合效率OEE',  'OEE综合效率映射 oee'),
('综合效率',     'METRIC',    'oee',                   '设备综合效率OEE',  '综合效率映射 oee'),
('稼动率',       'METRIC',    'availability_rate',     '时间开动率',       '稼动率/可用率映射 availability_rate'),
('开动率',       'METRIC',    'availability_rate',     '时间开动率',       '时间开动率映射 availability_rate'),
('计划完成率',   'METRIC',    'plan_achievement_rate', '计划达成率',       '生产计划完成率映射 plan_achievement_rate'),
('完工率',       'METRIC',    'plan_achievement_rate', '计划达成率',       '计划完工率映射 plan_achievement_rate'),
('次品率',       'METRIC',    'defect_rate',           '不良率',           '次品率映射 defect_rate'),
('废品率',       'METRIC',    'defect_rate',           '不良率',           '废品率映射 defect_rate'),
('平均修复时间', 'METRIC',    'mttr_minutes',          '平均修复时间MTTR', 'MTTR平均维修时长映射 mttr_minutes'),
('故障停机',     'METRIC',    'equipment_downtime',    '设备停机时长',     '设备故障停机时长映射 equipment_downtime'),
('故障原因',     'DIMENSION', 'fault_category',        '故障分类',         '停机故障原因分类映射 fault_category'),
('不良原因',     'DIMENSION', 'defect_category',       '不良分类',         '质量缺陷原因/柏拉图映射 defect_category')
ON CONFLICT DO NOTHING;

INSERT INTO data_agent.dsl_golden_case (case_code, question, intent, dsl_json, description, source) VALUES
('gc_oee_by_workshop',
 '按车间对比OEE、时间开动率和计划达成率',
 'DIMENSION_ANALYSIS',
 '{"metrics":["oee","availability_rate","plan_achievement_rate"],"entity":"work_order","dimensions":["workshop_name"],"orderBy":[{"field":"oee","direction":"DESC"}]}',
 '智能制造核心KPI：按车间对比OEE、时间开动率与计划达成率',
 'SEED'),
('gc_equipment_downtime_top',
 '哪台设备的非计划停机时长最长？',
 'DIMENSION_ANALYSIS',
 '{"metric":"equipment_downtime","entity":"downtime_event","dimensions":["equipment_name"],"presetFilters":["unplanned_downtime"],"orderBy":[{"field":"equipment_downtime","direction":"DESC"}],"limit":5}',
 '设备维度非计划停机时长Top-N（经downtime_event->equipment无扇出）',
 'SEED'),
('gc_fault_mttr',
 '按故障分类统计停机次数和平均修复时间MTTR',
 'DIMENSION_ANALYSIS',
 '{"metrics":["downtime_count","mttr_minutes","equipment_downtime"],"entity":"downtime_event","dimensions":["fault_category"],"orderBy":[{"field":"equipment_downtime","direction":"DESC"}]}',
 '按故障大类分析停机频次与MTTR',
 'SEED'),
('gc_defect_pareto',
 '按不良分类统计质检不良数及占比',
 'DIMENSION_ANALYSIS',
 '{"metric":"defect_record_qty","entity":"defect_record","dimensions":["defect_category"],"comparison":{"type":"SHARE","targetMetric":"defect_record_qty"},"orderBy":[{"field":"defect_record_qty","direction":"DESC"}]}',
 '质量不良原因柏拉图占比分析',
 'SEED'),
('gc_hourly_downtime',
 '按小时查看最近24小时设备停机时长趋势',
 'DIMENSION_ANALYSIS',
 '{"metric":"equipment_downtime","entity":"downtime_event","timeDimension":{"field":"downtime_event.start_time","granularity":"HOUR","alias":"time_bucket"},"timeRange":{"field":"downtime_event.start_time","preset":"LAST_24_HOURS"},"fillMissingBuckets":true,"orderBy":[{"field":"time_bucket","direction":"ASC"}]}',
 '最近24小时按小时粒度设备停机趋势（含GENERATE_SERIES补零）',
 'SEED')
ON CONFLICT (case_code) DO NOTHING;

-- =====================================================================
-- 4. Persistent Execution Trace Log Table (Chat & MCP Observability)
-- =====================================================================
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
