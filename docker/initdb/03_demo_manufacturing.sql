-- Open Data Agent: Smart Manufacturing (MES) Demo Business Database & Semantic Metadata
CREATE SCHEMA IF NOT EXISTS demo_factory;

-- =====================================================================
-- 1. Demo Smart Manufacturing Tables (demo_factory schema)
-- =====================================================================
CREATE TABLE IF NOT EXISTS demo_factory.workshops (
    id            BIGSERIAL PRIMARY KEY,
    workshop_code VARCHAR(32) NOT NULL UNIQUE,
    workshop_name VARCHAR(100) NOT NULL,
    plant_area    VARCHAR(32) NOT NULL,
    manager       VARCHAR(64) NOT NULL
);

CREATE TABLE IF NOT EXISTS demo_factory.production_lines (
    id          BIGSERIAL PRIMARY KEY,
    line_code   VARCHAR(32) NOT NULL UNIQUE,
    line_name   VARCHAR(100) NOT NULL,
    workshop_id BIGINT NOT NULL REFERENCES demo_factory.workshops(id),
    line_type   VARCHAR(32) NOT NULL,
    status      VARCHAR(32) NOT NULL
);

CREATE TABLE IF NOT EXISTS demo_factory.equipments (
    id             BIGSERIAL PRIMARY KEY,
    equipment_code VARCHAR(32) NOT NULL UNIQUE,
    equipment_name VARCHAR(128) NOT NULL,
    line_id        BIGINT NOT NULL REFERENCES demo_factory.production_lines(id),
    equipment_type VARCHAR(32) NOT NULL,
    status         VARCHAR(32) NOT NULL,
    rated_capacity INT NOT NULL
);

CREATE TABLE IF NOT EXISTS demo_factory.work_orders (
    id               BIGSERIAL PRIMARY KEY,
    order_no         VARCHAR(32) NOT NULL UNIQUE,
    line_id          BIGINT NOT NULL REFERENCES demo_factory.production_lines(id),
    product_code     VARCHAR(32) NOT NULL,
    product_name     VARCHAR(128) NOT NULL,
    shift            VARCHAR(16) NOT NULL,
    order_date       DATE NOT NULL,
    status           VARCHAR(32) NOT NULL,
    planned_qty      INT NOT NULL,
    actual_qty       INT NOT NULL,
    good_qty         INT NOT NULL,
    defect_qty       INT NOT NULL,
    downtime_minutes INT NOT NULL DEFAULT 0
);

-- =====================================================================
-- 2. Sample Manufacturing Data
-- =====================================================================
INSERT INTO demo_factory.workshops (id, workshop_code, workshop_name, plant_area, manager) VALUES
(1, 'WS-01', '冲压车间', 'EAST_PLANT', '张伟'),
(2, 'WS-02', '焊装车间', 'EAST_PLANT', '李强'),
(3, 'WS-03', '总装车间', 'WEST_PLANT', '王芳')
ON CONFLICT (id) DO NOTHING;

INSERT INTO demo_factory.production_lines (id, line_code, line_name, workshop_id, line_type, status) VALUES
(1, 'LINE-A1', '冲压A1产线', 1, 'STAMPING', 'ACTIVE'),
(2, 'LINE-A2', '冲压A2产线', 1, 'STAMPING', 'ACTIVE'),
(3, 'LINE-B1', '焊装B1产线', 2, 'WELDING',  'ACTIVE'),
(4, 'LINE-C1', '总装C1产线', 3, 'ASSEMBLY', 'ACTIVE'),
(5, 'LINE-C2', '总装C2产线', 3, 'ASSEMBLY', 'MAINTENANCE')
ON CONFLICT (id) DO NOTHING;

INSERT INTO demo_factory.equipments (id, equipment_code, equipment_name, line_id, equipment_type, status, rated_capacity) VALUES
(1, 'EQ-101', '2000T高速冲床#1',   1, 'PRESS',  'RUNNING',     500),
(2, 'EQ-102', '自动上料机械手#1',  1, 'ROBOT',  'RUNNING',     520),
(3, 'EQ-103', '1600T精密冲床#2',   2, 'PRESS',  'RUNNING',     450),
(4, 'EQ-201', '六轴焊接机器人#1',  3, 'WELDER', 'RUNNING',     380),
(5, 'EQ-202', '激光焊缝检测仪#1',  3, 'SENSOR', 'FAULT',       400),
(6, 'EQ-301', 'AGV总装输送线#1',   4, 'AGV',    'RUNNING',     320),
(7, 'EQ-302', '扭矩智能拧紧枪#1',  4, 'TORQUE', 'RUNNING',     350),
(8, 'EQ-303', '视觉终检工位#2',    5, 'VISION', 'MAINTENANCE', 300)
ON CONFLICT (id) DO NOTHING;

-- 10 canonical recent work orders (preserving legacy order_no compatibility, anchored dynamically to CURRENT_DATE)
INSERT INTO demo_factory.work_orders (order_no, line_id, product_code, product_name, shift, order_date, status, planned_qty, actual_qty, good_qty, defect_qty, downtime_minutes) VALUES
('WO-20260301', 1, 'PRD-S01', '新能源车门外板', 'DAY',   CURRENT_DATE - 4, 'COMPLETED',   500, 495, 488,  7, 15),
('WO-20260302', 1, 'PRD-S01', '新能源车门外板', 'NIGHT', CURRENT_DATE - 4, 'COMPLETED',   480, 470, 460, 10, 25),
('WO-20260303', 2, 'PRD-S02', '底盘加强横梁',   'DAY',   CURRENT_DATE - 3, 'COMPLETED',   450, 448, 442,  6, 10),
('WO-20260304', 3, 'PRD-W01', '电池包下箱体',   'DAY',   CURRENT_DATE - 3, 'COMPLETED',   360, 355, 341, 14, 40),
('WO-20260305', 3, 'PRD-W01', '电池包下箱体',   'NIGHT', CURRENT_DATE - 2, 'DELAYED',     360, 310, 289, 21, 95),
('WO-20260306', 4, 'PRD-A01', '智能座舱总成',   'DAY',   CURRENT_DATE - 2, 'COMPLETED',   320, 320, 317,  3,  5),
('WO-20260307', 4, 'PRD-A01', '智能座舱总成',   'NIGHT', CURRENT_DATE - 1, 'COMPLETED',   300, 296, 291,  5, 12),
('WO-20260308', 5, 'PRD-A02', '电驱模块总成',   'DAY',   CURRENT_DATE - 1, 'DELAYED',     280, 220, 205, 15, 110),
('WO-20260309', 1, 'PRD-S01', '新能源车门外板', 'DAY',   CURRENT_DATE,     'COMPLETED',   500, 502, 497,  5,  8),
('WO-20260310', 2, 'PRD-S02', '底盘加强横梁',   'NIGHT', CURRENT_DATE,     'IN_PROGRESS', 440, 380, 372,  8, 20)
ON CONFLICT (order_no) DO NOTHING;

-- Deterministic 14-month dynamic work order dataset (~150 additional rows, total ~160 rows)
-- Covers: last year same period (YoY), last quarter, last month, this month (MoM), last 30 days, last 7 days, yesterday, today.
-- Distinct workshop profiles:
--   - Stamping (LINE-A1/A2): high volume (440-520), high yield (~98.4%), low downtime (8-22m)
--   - Welding  (LINE-B1):    medium volume (320-380), elevated recent defect & downtime spikes for root-cause analysis
--   - Assembly (LINE-C1/C2): C1 steady high yield (~98.2%), C2 periodic maintenance delays & higher downtime
WITH raw_series AS (
    -- 140 evenly spaced historical orders spanning 14 months (CURRENT_DATE - 425 days .. CURRENT_DATE - 8 days)
    SELECT
        gs AS seq_no,
        (CURRENT_DATE - (5 + gs * 3))::DATE AS order_date,
        ((gs - 1) % 5) + 1 AS line_id,
        CASE WHEN gs % 2 = 1 THEN 'DAY' ELSE 'NIGHT' END AS shift,
        'WO-HIST-' || LPAD(gs::TEXT, 3, '0') AS order_no
    FROM generate_series(1, 140) AS gs
    UNION ALL
    -- 10 denser recent orders inside the last 10 days (ensuring daily continuity for LAST_7_DAYS / LAST_30_DAYS)
    SELECT
        140 + gs AS seq_no,
        (CURRENT_DATE - (gs % 7))::DATE AS order_date,
        ((gs + 1) % 5) + 1 AS line_id,
        CASE WHEN gs % 2 = 0 THEN 'DAY' ELSE 'NIGHT' END AS shift,
        'WO-RECENT-' || LPAD(gs::TEXT, 2, '0') AS order_no
    FROM generate_series(1, 10) AS gs
),
shaped AS (
    SELECT
        order_no,
        line_id,
        CASE line_id
            WHEN 1 THEN 'PRD-S01'
            WHEN 2 THEN 'PRD-S02'
            WHEN 3 THEN 'PRD-W01'
            WHEN 4 THEN 'PRD-A01'
            ELSE        'PRD-A02'
        END AS product_code,
        CASE line_id
            WHEN 1 THEN '新能源车门外板'
            WHEN 2 THEN '底盘加强横梁'
            WHEN 3 THEN '电池包下箱体'
            WHEN 4 THEN '智能座舱总成'
            ELSE        '电驱模块总成'
        END AS product_name,
        shift,
        order_date,
        CASE
            WHEN order_date >= CURRENT_DATE - 1 AND seq_no % 5 = 0 THEN 'IN_PROGRESS'
            WHEN (line_id = 3 AND seq_no % 3 = 0) OR (line_id = 5 AND seq_no % 2 = 0) THEN 'DELAYED'
            ELSE 'COMPLETED'
        END AS status,
        CASE line_id
            WHEN 1 THEN 480 + (seq_no % 5) * 10
            WHEN 2 THEN 440 + (seq_no % 4) * 10
            WHEN 3 THEN 350 + (seq_no % 4) * 10
            WHEN 4 THEN 300 + (seq_no % 5) * 10
            ELSE        270 + (seq_no % 4) * 10
        END AS planned_qty,
        -- Recent 35 days show realistic output pressure on Welding (line 3) & Assembly C2 (line 5) for RCA/MoM contrast
        CASE
            WHEN order_date >= CURRENT_DATE - 35 AND line_id = 3 THEN 310 + (seq_no % 4) * 8
            WHEN order_date >= CURRENT_DATE - 35 AND line_id = 5 THEN 225 + (seq_no % 4) * 10
            WHEN line_id = 1 THEN 472 + (seq_no % 5) * 9
            WHEN line_id = 2 THEN 432 + (seq_no % 4) * 9
            WHEN line_id = 3 THEN 340 + (seq_no % 4) * 8
            WHEN line_id = 4 THEN 295 + (seq_no % 5) * 9
            ELSE                  255 + (seq_no % 4) * 8
        END AS actual_qty,
        CASE
            WHEN order_date >= CURRENT_DATE - 35 AND line_id = 3 THEN 18 + (seq_no % 6) * 2
            WHEN order_date >= CURRENT_DATE - 35 AND line_id = 5 THEN 14 + (seq_no % 5) * 2
            WHEN line_id = 1 THEN 5 + (seq_no % 4)
            WHEN line_id = 2 THEN 6 + (seq_no % 4)
            WHEN line_id = 3 THEN 10 + (seq_no % 5)
            WHEN line_id = 4 THEN 4 + (seq_no % 4)
            ELSE                  9 + (seq_no % 5)
        END AS defect_qty,
        CASE
            WHEN order_date >= CURRENT_DATE - 35 AND line_id = 3 THEN 65 + (seq_no % 5) * 12
            WHEN order_date >= CURRENT_DATE - 35 AND line_id = 5 THEN 75 + (seq_no % 4) * 15
            WHEN line_id = 1 THEN 8 + (seq_no % 5) * 3
            WHEN line_id = 2 THEN 10 + (seq_no % 4) * 4
            WHEN line_id = 3 THEN 28 + (seq_no % 5) * 8
            WHEN line_id = 4 THEN 6 + (seq_no % 4) * 3
            ELSE                  35 + (seq_no % 5) * 10
        END AS downtime_minutes
    FROM raw_series
)
INSERT INTO demo_factory.work_orders (
    order_no, line_id, product_code, product_name, shift, order_date,
    status, planned_qty, actual_qty, good_qty, defect_qty, downtime_minutes
)
SELECT
    order_no,
    line_id,
    product_code,
    product_name,
    shift,
    order_date,
    status,
    planned_qty,
    actual_qty,
    GREATEST(actual_qty - defect_qty, 0) AS good_qty,
    defect_qty,
    downtime_minutes
FROM shaped
ON CONFLICT (order_no) DO NOTHING;

-- =====================================================================
-- 3. Read-Only Isolation Role for Business DataSource
--    data_agent_reader can ONLY SELECT on demo_factory, NO write/DDL, NO access to data_agent.*
-- =====================================================================
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'data_agent_reader') THEN
        CREATE ROLE data_agent_reader WITH LOGIN PASSWORD 'data_agent_reader';
    END IF;
    GRANT USAGE ON SCHEMA demo_factory TO data_agent_reader;
    GRANT SELECT ON ALL TABLES IN SCHEMA demo_factory TO data_agent_reader;
    ALTER DEFAULT PRIVILEGES IN SCHEMA demo_factory GRANT SELECT ON TABLES TO data_agent_reader;
    REVOKE ALL ON SCHEMA data_agent FROM PUBLIC;
    REVOKE ALL ON SCHEMA data_agent FROM data_agent_reader;
EXCEPTION
    WHEN insufficient_privilege THEN
        RAISE NOTICE 'Skipping role/grant setup due to non-superuser privileges';
END
$$;

-- =====================================================================
-- 4. Semantic Layer Metadata (data_agent.dsl_*)
-- =====================================================================
INSERT INTO data_agent.dsl_entity (entity_code, entity_name, entity_type, datasource_code, domain_code, physical_table, primary_key, default_time_column, description) VALUES
('workshop',        '车间',     'ENTITY', 'default', 'manufacturing', 'workshops',        'id', NULL,         '制造车间主数据，包含车间名称、所属厂区与负责人'),
('production_line', '产线',     'ENTITY', 'default', 'manufacturing', 'production_lines', 'id', NULL,         '生产线信息，归属于车间，包含产线类型与运行状态'),
('equipment',       '设备',     'ENTITY', 'default', 'manufacturing', 'equipments',       'id', NULL,         '生产设备台账，归属于产线，包含设备类型、状态与额定产能'),
('work_order',      '生产工单', 'ENTITY', 'default', 'manufacturing', 'work_orders',      'id', 'order_date', '车间生产工单执行记录，包含计划产量、实际产量、良品数、不良数、停机时长与班次')
ON CONFLICT (entity_code) DO NOTHING;

INSERT INTO data_agent.dsl_attribute (entity_code, attribute_code, attribute_name, physical_column, data_type, attribute_type, is_queryable, is_aggregatable, description) VALUES
('workshop',        'workshop_code',    '车间编码',     'workshop_code',    'varchar', 'ATTRIBUTE', TRUE,  FALSE, '唯一车间编码'),
('workshop',        'workshop_name',    '车间名称',     'workshop_name',    'varchar', 'ATTRIBUTE', TRUE,  FALSE, '车间名称（冲压车间、焊装车间、总装车间）'),
('workshop',        'plant_area',       '厂区',         'plant_area',       'varchar', 'ATTRIBUTE', TRUE,  FALSE, '所属厂区（EAST_PLANT、WEST_PLANT）'),
('workshop',        'manager',          '车间负责人',   'manager',          'varchar', 'ATTRIBUTE', TRUE,  FALSE, '车间管理员姓名'),
('production_line', 'line_code',        '产线编码',     'line_code',        'varchar', 'ATTRIBUTE', TRUE,  FALSE, '唯一产线编码'),
('production_line', 'line_name',        '产线名称',     'line_name',        'varchar', 'ATTRIBUTE', TRUE,  FALSE, '产线名称'),
('production_line', 'line_type',        '产线类型',     'line_type',        'varchar', 'ATTRIBUTE', TRUE,  FALSE, '工艺类型（STAMPING、WELDING、ASSEMBLY）'),
('production_line', 'line_status',      '产线状态',     'status',           'varchar', 'ATTRIBUTE', TRUE,  FALSE, '产线状态（ACTIVE、MAINTENANCE）'),
('equipment',       'equipment_code',   '设备编号',     'equipment_code',   'varchar', 'ATTRIBUTE', TRUE,  FALSE, '唯一设备台账编号'),
('equipment',       'equipment_name',   '设备名称',     'equipment_name',   'varchar', 'ATTRIBUTE', TRUE,  FALSE, '设备名称'),
('equipment',       'equipment_type',   '设备类型',     'equipment_type',   'varchar', 'ATTRIBUTE', TRUE,  FALSE, '设备类型（PRESS、ROBOT、WELDER、SENSOR、AGV、TORQUE、VISION）'),
('equipment',       'equipment_status', '设备状态',     'status',           'varchar', 'ATTRIBUTE', TRUE,  FALSE, '设备实时状态（RUNNING、MAINTENANCE、FAULT）'),
('equipment',       'rated_capacity',   '额定产能',     'rated_capacity',   'int',     'MEASURE',   TRUE,  TRUE,  '设备额定班次产能'),
('work_order',      'order_no',         '工单号',       'order_no',         'varchar', 'ATTRIBUTE', TRUE,  FALSE, '唯一生产工单编号'),
('work_order',      'product_code',     '产品编码',     'product_code',     'varchar', 'ATTRIBUTE', TRUE,  FALSE, '生产物料/产品编码'),
('work_order',      'product_name',     '产品名称',     'product_name',     'varchar', 'ATTRIBUTE', TRUE,  FALSE, '生产产品名称'),
('work_order',      'shift',            '班次',         'shift',            'varchar', 'ATTRIBUTE', TRUE,  FALSE, '生产班次（DAY白班、NIGHT夜班）'),
('work_order',      'order_date',       '生产日期',     'order_date',       'date',    'ATTRIBUTE', TRUE,  FALSE, '工单生产日期'),
('work_order',      'order_status',     '工单状态',     'status',           'varchar', 'ATTRIBUTE', TRUE,  FALSE, '工单状态（COMPLETED、IN_PROGRESS、DELAYED）'),
('work_order',      'planned_qty',      '计划产量',     'planned_qty',      'int',     'MEASURE',   TRUE,  TRUE,  '工单计划生产数量'),
('work_order',      'actual_qty',       '实际产量',     'actual_qty',       'int',     'MEASURE',   TRUE,  TRUE,  '工单实际完工数量'),
('work_order',      'good_qty',         '良品数',       'good_qty',         'int',     'MEASURE',   TRUE,  TRUE,  '工单合格良品数量'),
('work_order',      'defect_qty',       '不良数',       'defect_qty',       'int',     'MEASURE',   TRUE,  TRUE,  '工单不良缺陷数量'),
('work_order',      'downtime_minutes', '停机时长(分)', 'downtime_minutes', 'int',     'MEASURE',   TRUE,  TRUE,  '工单生产期间非计划停机分钟数')
ON CONFLICT (entity_code, attribute_code) DO NOTHING;

INSERT INTO data_agent.dsl_relation (relation_code, source_entity, target_entity, relation_type, join_type, join_condition, priority, description) VALUES
('rel_line_workshop',      'production_line', 'workshop',        'MANY_TO_ONE', 'LEFT JOIN', 'production_lines.workshop_id = workshops.id',  10, '每条产线归属于一个车间'),
('rel_equipment_line',     'equipment',       'production_line', 'MANY_TO_ONE', 'LEFT JOIN', 'equipments.line_id = production_lines.id',     10, '每台设备归属于一条产线'),
('rel_work_order_line',    'work_order',      'production_line', 'MANY_TO_ONE', 'LEFT JOIN', 'work_orders.line_id = production_lines.id',    10, '每张生产工单在一条产线上执行')
ON CONFLICT (relation_code) DO NOTHING;

INSERT INTO data_agent.dsl_metric (metric_code, metric_name, metric_type, entity_code, aggregation_type, expression, filter_expression, dependent_entities, unit, precision_value, result_type, polarity, numerator_expression, denominator_expression, description) VALUES
('total_output',       '总产量',     'STATISTICS', 'work_order', 'SUM',   'SUM(work_orders.actual_qty)',                                                       NULL,                               NULL, '件',   0, 'INTEGER', 'POSITIVE', NULL, NULL, '生产工单实际总产量汇总'),
('completed_output',   '已完工产量', 'STATISTICS', 'work_order', 'SUM',   'SUM(work_orders.actual_qty)',                                                       'work_orders.status = ''COMPLETED''', NULL, '件',   0, 'INTEGER', 'POSITIVE', NULL, NULL, '仅统计已完工状态生产工单的实际产量（指标级口径过滤示例）'),
('good_output',        '良品产量',   'STATISTICS', 'work_order', 'SUM',   'SUM(work_orders.good_qty)',                                                         NULL,                               NULL, '件',   0, 'INTEGER', 'POSITIVE', NULL, NULL, '生产工单合格良品总数量'),
('total_defect_qty',   '不良品总数', 'STATISTICS', 'work_order', 'SUM',   'SUM(work_orders.defect_qty)',                                                       NULL,                               NULL, '件',   0, 'INTEGER', 'NEGATIVE', NULL, NULL, '生产工单不良品/缺陷总数量'),
('yield_rate',         '良品率',     'STATISTICS', 'work_order', 'RATIO', 'ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)', NULL,                         NULL, '%',    2, 'NUMBER',  'POSITIVE', 'SUM(work_orders.good_qty)', 'SUM(work_orders.actual_qty)', '生产合格率/良品率百分比（良品数/实际产量*100）'),
('total_downtime',     '总停机时长', 'STATISTICS', 'work_order', 'SUM',   'SUM(work_orders.downtime_minutes)',                                                 NULL,                               NULL, '分钟', 0, 'INTEGER', 'NEGATIVE', NULL, NULL, '生产工单累计停机分钟数'),
('work_order_count',   '工单数量',   'STATISTICS', 'work_order', 'COUNT', 'COUNT(work_orders.id)',                                                             NULL,                               NULL, '单',   0, 'INTEGER', 'NEUTRAL',  NULL, NULL, '生产工单总数'),
('equipment_count',    '设备数量',   'STATISTICS', 'equipment',  'COUNT', 'COUNT(equipments.id)',                                                              NULL,                               NULL, '台',   0, 'INTEGER', 'NEUTRAL',  NULL, NULL, '生产设备台账总数')
ON CONFLICT (metric_code) DO NOTHING;

-- Named Business Filter Rules (filter_scope = 'NAMED')
-- Note: For Row-Level Security (RLS), insert with filter_scope = 'ROW_PERMISSION', e.g.:
-- ('rls_plant_area', '厂区数据隔离', 'workshop', 'plant_area', 'EQ', 'ROW_PERMISSION', 'workshops.plant_area = :user.plantArea', '按登录用户所属厂区隔离数据', FALSE)
INSERT INTO data_agent.dsl_filter (filter_code, filter_name, entity_code, attribute_code, operator_type, filter_scope, expression, description, is_system) VALUES
('abnormal_work_order', '异常工单', 'work_order', 'order_status', 'CUSTOM', 'NAMED', 'work_orders.status = ''DELAYED'' OR work_orders.downtime_minutes >= 60', '延期或非计划停机达到60分钟及以上的异常生产工单', FALSE),
('high_volume_order',   '大批量工单', 'work_order', 'planned_qty',  'GTE',    'NAMED', 'work_orders.planned_qty >= 400',                                          '计划产量大于等于400件的大批量生产工单', FALSE)
ON CONFLICT (filter_code) DO NOTHING;

INSERT INTO data_agent.dsl_dimension (dimension_code, dimension_name, entity_code, attribute_code, dimension_type, physical_column, description) VALUES
('workshop_name',    '车间',     'workshop',        'workshop_name',    'ENUM',      'workshops.workshop_name',   '制造车间名称：冲压车间、焊装车间、总装车间'),
('plant_area',       '厂区',     'workshop',        'plant_area',       'ENUM',      'workshops.plant_area',      '厂区：EAST_PLANT(东厂区)、WEST_PLANT(西厂区)'),
('line_name',        '产线',     'production_line', 'line_name',        'ATTRIBUTE', 'production_lines.line_name','生产线名称'),
('line_type',        '产线类型', 'production_line', 'line_type',        'ENUM',      'production_lines.line_type','工艺类型：STAMPING、WELDING、ASSEMBLY'),
('shift',            '班次',     'work_order',      'shift',            'ENUM',      'work_orders.shift',         '生产班次：DAY(白班)、NIGHT(夜班)'),
('order_status',     '工单状态', 'work_order',      'order_status',     'ENUM',      'work_orders.status',        '工单执行状态：COMPLETED、IN_PROGRESS、DELAYED'),
('product_name',     '产品名称', 'work_order',      'product_name',     'ATTRIBUTE', 'work_orders.product_name',  '生产品名'),
('equipment_status', '设备状态', 'equipment',       'equipment_status', 'ENUM',      'equipments.status',         '设备状态：RUNNING、MAINTENANCE、FAULT')
ON CONFLICT (dimension_code) DO NOTHING;

INSERT INTO data_agent.dsl_dimension_value (dimension_code, value_code, value_name, physical_value, description) VALUES
('workshop_name',    '冲压车间',    '冲压车间',   '冲压车间',   '冲压车间'),
('workshop_name',    '焊装车间',    '焊装车间',   '焊装车间',   '焊装车间'),
('workshop_name',    '总装车间',    '总装车间',   '总装车间',   '总装车间'),
('plant_area',       'EAST_PLANT', '东厂区',     'EAST_PLANT', '东厂区'),
('plant_area',       'WEST_PLANT', '西厂区',     'WEST_PLANT', '西厂区'),
('line_type',        'STAMPING',   '冲压工艺',   'STAMPING',   '冲压工艺产线'),
('line_type',        'WELDING',    '焊装工艺',   'WELDING',    '焊装工艺产线'),
('line_type',        'ASSEMBLY',   '总装工艺',   'ASSEMBLY',   '总装工艺产线'),
('shift',            'DAY',        '白班',       'DAY',        '白班生产'),
('shift',            'NIGHT',      '夜班',       'NIGHT',      '夜班生产'),
('order_status',     'COMPLETED',  '已完工',     'COMPLETED',  '已完成工单'),
('order_status',     'IN_PROGRESS','生产中',     'IN_PROGRESS','进行中工单'),
('order_status',     'DELAYED',    '已延期',     'DELAYED',    '延期/异常工单'),
('equipment_status', 'RUNNING',    '运行中',     'RUNNING',    '正常运行设备'),
('equipment_status', 'MAINTENANCE','维保中',     'MAINTENANCE','计划维保设备'),
('equipment_status', 'FAULT',      '故障',       'FAULT',      '故障停机设备')
ON CONFLICT DO NOTHING;

INSERT INTO data_agent.dsl_metric_dimension (metric_code, dimension_code, relation_type, is_required, description) VALUES
('total_output',     'workshop_name',    'GROUP', FALSE, '按车间统计总产量'),
('total_output',     'line_name',        'GROUP', FALSE, '按产线统计总产量'),
('total_output',     'shift',            'GROUP', FALSE, '按班次统计总产量'),
('total_output',     'product_name',     'GROUP', FALSE, '按产品统计总产量'),
('yield_rate',       'workshop_name',    'GROUP', FALSE, '按车间统计良品率'),
('yield_rate',       'line_name',        'GROUP', FALSE, '按产线统计良品率'),
('yield_rate',       'shift',            'GROUP', FALSE, '按班次统计良品率'),
('total_defect_qty', 'workshop_name',    'GROUP', FALSE, '按车间统计不良品数'),
('total_defect_qty', 'line_name',        'GROUP', FALSE, '按产线统计不良品数'),
('total_downtime',   'workshop_name',    'GROUP', FALSE, '按车间统计停机时长'),
('total_downtime',   'line_name',        'GROUP', FALSE, '按产线统计停机时长'),
('work_order_count', 'workshop_name',    'GROUP', FALSE, '按车间统计工单数'),
('work_order_count', 'order_status',     'GROUP', FALSE, '按状态统计工单数'),
('equipment_count',  'workshop_name',    'GROUP', FALSE, '按车间统计设备数'),
('equipment_count',  'equipment_status', 'GROUP', FALSE, '按状态统计设备数')
ON CONFLICT (metric_code, dimension_code) DO NOTHING;

INSERT INTO data_agent.dsl_synonym (synonym_text, object_type, object_code, standard_name, description) VALUES
('产出量',     'METRIC',    'total_output',     '总产量',     '产量/产出/完工数映射 total_output'),
('总产量',     'METRIC',    'total_output',     '总产量',     '总产出映射 total_output'),
('合格率',     'METRIC',    'yield_rate',       '良品率',     '良率/合格率/直通率映射 yield_rate'),
('良率',       'METRIC',    'yield_rate',       '良品率',     '良品率简称映射 yield_rate'),
('不良数',     'METRIC',    'total_defect_qty', '不良品总数', '次品数/缺陷数映射 total_defect_qty'),
('停机时间',   'METRIC',    'total_downtime',   '总停机时长', '异常停机分钟数映射 total_downtime'),
('工单数',     'METRIC',    'work_order_count', '工单数量',   '生产工单数量映射 work_order_count'),
('设备数',     'METRIC',    'equipment_count',  '设备数量',   '机台数/设备总数映射 equipment_count'),
('车间',       'DIMENSION', 'workshop_name',    '车间',       '制造车间映射 workshop_name'),
('生产线',     'DIMENSION', 'line_name',        '产线',       '产线名称映射 line_name'),
('白班夜班',   'DIMENSION', 'shift',            '班次',       '班次映射 shift'),
('机台状态',   'DIMENSION', 'equipment_status', '设备状态',   '设备运行状态映射 equipment_status')
ON CONFLICT DO NOTHING;

INSERT INTO data_agent.dsl_golden_case (case_code, question, intent, dsl_json, description, source) VALUES
('gc_total_output',
 '总产量是多少？',
 'METRIC_QUERY',
 '{"metric":"total_output","entity":"work_order","dimensions":[],"filters":[]}',
 '单指标全厂总产量汇总',
 'SEED'),
('gc_workshop_compare',
 '按车间对比总产量和良品率',
 'DIMENSION_ANALYSIS',
 '{"metrics":["total_output","yield_rate"],"entity":"work_order","dimensions":["workshop_name"],"orderBy":[{"field":"total_output","direction":"DESC"}]}',
 '跨2跳表(work_order->production_line->workshop)按车间对比多指标',
 'SEED'),
('gc_daily_trend',
 '按天查看总产量和良品率趋势',
 'DIMENSION_ANALYSIS',
 '{"metrics":["total_output","yield_rate"],"entity":"work_order","timeDimension":{"field":"work_order.order_date","granularity":"DAY","alias":"time_bucket"},"orderBy":[{"field":"time_bucket","direction":"ASC"}]}',
 '按天时间粒度趋势查询',
 'SEED'),
('gc_high_downtime_line',
 '哪个产线的停机时长超过50分钟？',
 'DIMENSION_ANALYSIS',
 '{"metric":"total_downtime","entity":"work_order","dimensions":["line_name"],"having":[{"metric":"total_downtime","operator":"GT","value":"50"}],"orderBy":[{"field":"total_downtime","direction":"DESC"}]}',
 '聚合后HAVING阈值筛选',
 'SEED'),
('gc_delayed_wo_detail',
 '列出已延期的生产工单明细',
 'DETAIL_QUERY',
 '{"entity":"work_order","attributes":["order_no","product_name","order_date","planned_qty","actual_qty","downtime_minutes"],"dimensions":["line_name","shift"],"filters":[{"dimension":"order_status","value":"DELAYED"}],"orderBy":[{"field":"downtime_minutes","direction":"DESC"}],"limit":50}',
 '按工单状态过滤的明细列表查询',
 'SEED')
ON CONFLICT (case_code) DO NOTHING;
