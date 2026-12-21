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
    id                      BIGSERIAL PRIMARY KEY,
    order_no                VARCHAR(32) NOT NULL UNIQUE,
    line_id                 BIGINT NOT NULL REFERENCES demo_factory.production_lines(id),
    product_code            VARCHAR(32) NOT NULL,
    product_name            VARCHAR(128) NOT NULL,
    shift                   VARCHAR(16) NOT NULL,
    order_date              DATE NOT NULL,
    started_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    status                  VARCHAR(32) NOT NULL,
    planned_qty             INT NOT NULL,
    actual_qty              INT NOT NULL,
    good_qty                INT NOT NULL,
    defect_qty              INT NOT NULL,
    downtime_minutes        INT NOT NULL DEFAULT 0,
    planned_runtime_minutes INT NOT NULL DEFAULT 480,
    ideal_cycle_seconds     NUMERIC(8,2) NOT NULL DEFAULT 50.00
);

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
INSERT INTO demo_factory.work_orders (order_no, line_id, product_code, product_name, shift, order_date, started_at, status, planned_qty, actual_qty, good_qty, defect_qty, downtime_minutes, planned_runtime_minutes, ideal_cycle_seconds) VALUES
('WO-20260301', 1, 'PRD-S01', '新能源车门外板', 'DAY',   CURRENT_DATE - 4, (CURRENT_DATE - 4)::TIMESTAMPTZ + INTERVAL '8 hours',  'COMPLETED',   500, 495, 488,  7, 15, 480, 48.00),
('WO-20260302', 1, 'PRD-S01', '新能源车门外板', 'NIGHT', CURRENT_DATE - 4, (CURRENT_DATE - 4)::TIMESTAMPTZ + INTERVAL '20 hours', 'COMPLETED',   480, 470, 460, 10, 25, 480, 48.00),
('WO-20260303', 2, 'PRD-S02', '底盘加强横梁',   'DAY',   CURRENT_DATE - 3, (CURRENT_DATE - 3)::TIMESTAMPTZ + INTERVAL '8 hours',  'COMPLETED',   450, 448, 442,  6, 10, 480, 52.00),
('WO-20260304', 3, 'PRD-W01', '电池包下箱体',   'DAY',   CURRENT_DATE - 3, (CURRENT_DATE - 3)::TIMESTAMPTZ + INTERVAL '9 hours',  'COMPLETED',   360, 355, 341, 14, 40, 480, 65.00),
('WO-20260305', 3, 'PRD-W01', '电池包下箱体',   'NIGHT', CURRENT_DATE - 2, (CURRENT_DATE - 2)::TIMESTAMPTZ + INTERVAL '20 hours', 'DELAYED',     360, 310, 289, 21, 95, 480, 65.00),
('WO-20260306', 4, 'PRD-A01', '智能座舱总成',   'DAY',   CURRENT_DATE - 2, (CURRENT_DATE - 2)::TIMESTAMPTZ + INTERVAL '8 hours',  'COMPLETED',   320, 320, 317,  3,  5, 480, 72.00),
('WO-20260307', 4, 'PRD-A01', '智能座舱总成',   'NIGHT', CURRENT_DATE - 1, (CURRENT_DATE - 1)::TIMESTAMPTZ + INTERVAL '20 hours', 'COMPLETED',   300, 296, 291,  5, 12, 480, 72.00),
('WO-20260308', 5, 'PRD-A02', '电驱模块总成',   'DAY',   CURRENT_DATE - 1, (CURRENT_DATE - 1)::TIMESTAMPTZ + INTERVAL '10 hours', 'DELAYED',     280, 220, 205, 15, 110, 480, 78.00),
('WO-20260309', 1, 'PRD-S01', '新能源车门外板', 'DAY',   CURRENT_DATE,     CURRENT_DATE::TIMESTAMPTZ + INTERVAL '8 hours',        'COMPLETED',   500, 502, 497,  5,  8, 480, 48.00),
('WO-20260310', 2, 'PRD-S02', '底盘加强横梁',   'NIGHT', CURRENT_DATE,     CURRENT_DATE::TIMESTAMPTZ + INTERVAL '14 hours',       'IN_PROGRESS', 440, 380, 372,  8, 20, 480, 52.00)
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
    order_no, line_id, product_code, product_name, shift, order_date, started_at,
    status, planned_qty, actual_qty, good_qty, defect_qty, downtime_minutes,
    planned_runtime_minutes, ideal_cycle_seconds
)
SELECT
    order_no,
    line_id,
    product_code,
    product_name,
    shift,
    order_date,
    order_date::TIMESTAMPTZ
        + CASE WHEN shift = 'DAY' THEN INTERVAL '8 hours' ELSE INTERVAL '20 hours' END
        + ((line_id - 1) * INTERVAL '1 hour') AS started_at,
    status,
    planned_qty,
    actual_qty,
    GREATEST(actual_qty - defect_qty, 0) AS good_qty,
    defect_qty,
    downtime_minutes,
    480 AS planned_runtime_minutes,
    CASE line_id
        WHEN 1 THEN 48.00
        WHEN 2 THEN 52.00
        WHEN 3 THEN 65.00
        WHEN 4 THEN 72.00
        ELSE        78.00
    END AS ideal_cycle_seconds
FROM shaped
ON CONFLICT (order_no) DO NOTHING;

-- Equipment Downtime & Fault Events (EAM / MES — ~70 deterministic rows including hourly recent 24h events)
WITH wo_indexed AS (
    SELECT
        wo.id AS work_order_id,
        wo.line_id,
        wo.started_at,
        wo.downtime_minutes,
        ROW_NUMBER() OVER (ORDER BY wo.order_date DESC, wo.id DESC) AS rn
    FROM demo_factory.work_orders wo
    WHERE wo.downtime_minutes >= 15
    LIMIT 60
),
eq_by_line AS (
    SELECT line_id, MIN(id) AS primary_eq_id, MAX(id) AS secondary_eq_id
    FROM demo_factory.equipments
    GROUP BY line_id
)
INSERT INTO demo_factory.downtime_events (
    event_no, equipment_id, line_id, work_order_id, fault_category, fault_code, fault_reason,
    start_time, end_time, duration_minutes, is_planned
)
SELECT
    'DT-HIST-' || LPAD(w.rn::TEXT, 3, '0') AS event_no,
    CASE WHEN w.rn % 2 = 0 THEN e.secondary_eq_id ELSE e.primary_eq_id END AS equipment_id,
    w.line_id,
    w.work_order_id,
    CASE (w.rn % 5)
        WHEN 0 THEN 'MECHANICAL'
        WHEN 1 THEN 'SENSOR'
        WHEN 2 THEN 'ELECTRICAL'
        WHEN 3 THEN 'MATERIAL'
        ELSE        'CHANGEOVER'
    END AS fault_category,
    CASE (w.rn % 5)
        WHEN 0 THEN 'FLT-M01'
        WHEN 1 THEN 'FLT-S02'
        WHEN 2 THEN 'FLT-E03'
        WHEN 3 THEN 'FLT-L04'
        ELSE        'FLT-C05'
    END AS fault_code,
    CASE (w.rn % 5)
        WHEN 0 THEN '伺服传动轴卡滞'
        WHEN 1 THEN '激光焊缝传感器漂移'
        WHEN 2 THEN '变频器过流保护跳闸'
        WHEN 3 THEN 'AGV上料缓存区缺料等待'
        ELSE        '模具快速切换调试'
    END AS fault_reason,
    w.started_at + INTERVAL '1 hour' AS start_time,
    w.started_at + INTERVAL '1 hour' + (w.downtime_minutes * INTERVAL '1 minute') AS end_time,
    w.downtime_minutes AS duration_minutes,
    (w.rn % 5 = 4) AS is_planned
FROM wo_indexed w
JOIN eq_by_line e ON e.line_id = w.line_id
ON CONFLICT (event_no) DO NOTHING;

-- Recent 24-hour granular downtime events for hourly MES monitoring & fillMissingBuckets queries
INSERT INTO demo_factory.downtime_events (
    event_no, equipment_id, line_id, work_order_id, fault_category, fault_code, fault_reason,
    start_time, end_time, duration_minutes, is_planned
)
SELECT
    'DT-24H-' || LPAD(gs::TEXT, 2, '0') AS event_no,
    CASE (gs % 4)
        WHEN 0 THEN 5
        WHEN 1 THEN 4
        WHEN 2 THEN 8
        ELSE        1
    END AS equipment_id,
    CASE (gs % 4)
        WHEN 0 THEN 3
        WHEN 1 THEN 3
        WHEN 2 THEN 5
        ELSE        1
    END AS line_id,
    NULL AS work_order_id,
    CASE (gs % 4)
        WHEN 0 THEN 'SENSOR'
        WHEN 1 THEN 'ELECTRICAL'
        WHEN 2 THEN 'MECHANICAL'
        ELSE        'CHANGEOVER'
    END AS fault_category,
    CASE (gs % 4)
        WHEN 0 THEN 'FLT-S02'
        WHEN 1 THEN 'FLT-E03'
        WHEN 2 THEN 'FLT-M01'
        ELSE        'FLT-C05'
    END AS fault_code,
    CASE (gs % 4)
        WHEN 0 THEN '激光焊缝传感器漂移'
        WHEN 1 THEN '焊接控制器过流保护'
        WHEN 2 THEN '终检工位夹具定位偏移'
        ELSE        '计划换型校准'
    END AS fault_reason,
    DATE_TRUNC('hour', now()) - ((gs * 2) * INTERVAL '1 hour') AS start_time,
    DATE_TRUNC('hour', now()) - ((gs * 2) * INTERVAL '1 hour') + ((18 + gs * 5) * INTERVAL '1 minute') AS end_time,
    18 + gs * 5 AS duration_minutes,
    (gs % 4 = 3) AS is_planned
FROM generate_series(1, 10) AS gs
ON CONFLICT (event_no) DO NOTHING;

-- Quality Inspection & Defect Reason Records (QMS — Pareto root-cause dataset)
WITH wo_defects AS (
    SELECT
        wo.id AS work_order_id,
        wo.line_id,
        wo.started_at,
        wo.defect_qty,
        ROW_NUMBER() OVER (ORDER BY wo.order_date DESC, wo.id DESC) AS rn
    FROM demo_factory.work_orders wo
    WHERE wo.defect_qty > 0
    LIMIT 80
),
eq_by_line AS (
    SELECT line_id, MIN(id) AS primary_eq_id, MAX(id) AS secondary_eq_id
    FROM demo_factory.equipments
    GROUP BY line_id
)
INSERT INTO demo_factory.defect_records (
    record_no, work_order_id, equipment_id, defect_category, defect_code, defect_reason,
    defect_qty, inspected_at, disposition
)
SELECT
    'DF-' || LPAD(w.rn::TEXT, 4, '0') AS record_no,
    w.work_order_id,
    CASE WHEN w.line_id = 3 THEN e.secondary_eq_id ELSE e.primary_eq_id END AS equipment_id,
    CASE
        WHEN w.line_id = 3 THEN CASE WHEN w.rn % 3 = 0 THEN 'ALIGNMENT' ELSE 'WELD_SPATTER' END
        WHEN w.line_id IN (1, 2) THEN CASE WHEN w.rn % 2 = 0 THEN 'SURFACE_SCRATCH' ELSE 'DIMENSIONAL' END
        ELSE CASE WHEN w.rn % 2 = 0 THEN 'TORQUE_FAIL' ELSE 'ALIGNMENT' END
    END AS defect_category,
    CASE
        WHEN w.line_id = 3 THEN CASE WHEN w.rn % 3 = 0 THEN 'DEF-A05' ELSE 'DEF-W01' END
        WHEN w.line_id IN (1, 2) THEN CASE WHEN w.rn % 2 = 0 THEN 'DEF-S03' ELSE 'DEF-D02' END
        ELSE CASE WHEN w.rn % 2 = 0 THEN 'DEF-T04' ELSE 'DEF-A05' END
    END AS defect_code,
    CASE
        WHEN w.line_id = 3 THEN CASE WHEN w.rn % 3 = 0 THEN '箱体焊装定位偏移' ELSE '焊渣飞溅超标' END
        WHEN w.line_id IN (1, 2) THEN CASE WHEN w.rn % 2 = 0 THEN '冲压板件表面划伤' ELSE '冲压件关键尺寸超差' END
        ELSE CASE WHEN w.rn % 2 = 0 THEN '总装螺栓扭矩不合格' ELSE '电驱模块装配间隙偏移' END
    END AS defect_reason,
    w.defect_qty,
    w.started_at + INTERVAL '6 hours' AS inspected_at,
    CASE
        WHEN w.defect_qty >= 15 THEN 'SCRAP'
        WHEN w.rn % 5 = 0 THEN 'CONCESSION'
        ELSE 'REWORK'
    END AS disposition
FROM wo_defects w
JOIN eq_by_line e ON e.line_id = w.line_id
ON CONFLICT (record_no) DO NOTHING;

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
('workshop',        '车间',         'ENTITY', 'default', 'manufacturing', 'workshops',        'id', NULL,           '制造车间主数据，包含车间名称、所属厂区与负责人'),
('production_line', '产线',         'ENTITY', 'default', 'manufacturing', 'production_lines', 'id', NULL,           '生产线信息，归属于车间，包含产线类型与运行状态'),
('equipment',       '设备',         'ENTITY', 'default', 'manufacturing', 'equipments',       'id', NULL,           '生产设备台账，归属于产线，包含设备类型、状态与额定产能'),
('work_order',      '生产工单',     'ENTITY', 'default', 'manufacturing', 'work_orders',      'id', 'order_date',   '车间生产工单执行记录，包含计划产量、实际产量、良品数、不良数、停机时长、计划稼动时长与标准节拍'),
('downtime_event',  '设备停机事件', 'ENTITY', 'default', 'manufacturing', 'downtime_events',  'id', 'start_time',   '设备停机与故障事件流水，关联具体设备与产线，用于设备停机时长、停机次数、故障分类与MTTR分析'),
('defect_record',   '质量不良记录', 'ENTITY', 'default', 'manufacturing', 'defect_records',   'id', 'inspected_at', '质量检验不良原因明细记录，关联工单与设备，用于不良原因柏拉图与返工/报废处置分析')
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
('work_order',      'defect_qty',              '不良数',         'defect_qty',              'int',         'MEASURE',   TRUE,  TRUE,  '工单不良缺陷数量'),
('work_order',      'downtime_minutes',        '停机时长(分)',   'downtime_minutes',        'int',         'MEASURE',   TRUE,  TRUE,  '工单生产期间非计划停机分钟数'),
('work_order',      'planned_runtime_minutes', '计划稼动时长',   'planned_runtime_minutes', 'int',         'MEASURE',   TRUE,  TRUE,  '工单班次计划可用运行分钟数（默认480分钟）'),
('work_order',      'ideal_cycle_seconds',     '标准节拍(秒)',   'ideal_cycle_seconds',     'numeric',     'MEASURE',   TRUE,  TRUE,  '单件产品理论标准加工节拍（秒/件）'),
('work_order',      'started_at',              '开工时间',       'started_at',              'timestamptz', 'ATTRIBUTE', TRUE,  FALSE, '工单实际开工时间戳（支持按小时趋势分析）'),
('downtime_event',  'event_no',                '停机事件编号',   'event_no',                'varchar',     'ATTRIBUTE', TRUE,  FALSE, '唯一设备停机事件编号'),
('downtime_event',  'fault_category',          '故障分类',       'fault_category',          'varchar',     'ATTRIBUTE', TRUE,  FALSE, '故障大类（MECHANICAL、ELECTRICAL、SENSOR、MATERIAL、CHANGEOVER）'),
('downtime_event',  'fault_code',              '故障代码',       'fault_code',              'varchar',     'ATTRIBUTE', TRUE,  FALSE, '标准化设备故障代码'),
('downtime_event',  'fault_reason',            '故障原因',       'fault_reason',            'varchar',     'ATTRIBUTE', TRUE,  FALSE, '设备停机故障详细原因描述'),
('downtime_event',  'start_time',              '停机开始时间',   'start_time',              'timestamptz', 'ATTRIBUTE', TRUE,  FALSE, '停机事件开始时间戳'),
('downtime_event',  'end_time',                '停机结束时间',   'end_time',                'timestamptz', 'ATTRIBUTE', TRUE,  FALSE, '停机事件恢复时间戳'),
('downtime_event',  'duration_minutes',        '停机持续分钟',   'duration_minutes',        'int',         'MEASURE',   TRUE,  TRUE,  '单次设备停机持续分钟数'),
('downtime_event',  'is_planned',              '是否计划停机',   'is_planned',              'boolean',     'ATTRIBUTE', TRUE,  FALSE, '是否计划内换型/维保停机（false为非计划故障停机）'),
('defect_record',   'record_no',               '质检不良单号',   'record_no',               'varchar',     'ATTRIBUTE', TRUE,  FALSE, '唯一质量不良检验记录编号'),
('defect_record',   'defect_category',         '不良分类',       'defect_category',         'varchar',     'ATTRIBUTE', TRUE,  FALSE, '质量不良大类（WELD_SPATTER、DIMENSIONAL、SURFACE_SCRATCH、TORQUE_FAIL、ALIGNMENT）'),
('defect_record',   'defect_code',             '不良代码',       'defect_code',             'varchar',     'ATTRIBUTE', TRUE,  FALSE, '标准化质量缺陷代码'),
('defect_record',   'defect_reason',           '不良原因',       'defect_reason',           'varchar',     'ATTRIBUTE', TRUE,  FALSE, '具体质量缺陷原因说明'),
('defect_record',   'inspected_defect_qty',    '质检不良数量',   'defect_qty',              'int',         'MEASURE',   TRUE,  TRUE,  '本次质检记录的不良品数量'),
('defect_record',   'inspected_at',            '检验时间',       'inspected_at',            'timestamptz', 'ATTRIBUTE', TRUE,  FALSE, '质量检验发生时间戳'),
('defect_record',   'disposition',             '处置方式',       'disposition',             'varchar',     'ATTRIBUTE', TRUE,  FALSE, '不良品处置方式（REWORK返工、SCRAP报废、CONCESSION让步接收）')
ON CONFLICT (entity_code, attribute_code) DO NOTHING;

INSERT INTO data_agent.dsl_relation (relation_code, source_entity, target_entity, relation_type, join_type, join_condition, priority, description) VALUES
('rel_line_workshop',      'production_line', 'workshop',        'MANY_TO_ONE', 'LEFT JOIN', 'production_lines.workshop_id = workshops.id',  10, '每条产线归属于一个车间'),
('rel_equipment_line',     'equipment',       'production_line', 'MANY_TO_ONE', 'LEFT JOIN', 'equipments.line_id = production_lines.id',     10, '每台设备归属于一条产线'),
('rel_work_order_line',    'work_order',      'production_line', 'MANY_TO_ONE', 'LEFT JOIN', 'work_orders.line_id = production_lines.id',    10, '每张生产工单在一条产线上执行'),
('rel_downtime_equipment', 'downtime_event',  'equipment',       'MANY_TO_ONE', 'LEFT JOIN', 'downtime_events.equipment_id = equipments.id', 10, '每次停机事件归属于具体生产设备'),
('rel_downtime_line',      'downtime_event',  'production_line', 'MANY_TO_ONE', 'LEFT JOIN', 'downtime_events.line_id = production_lines.id',20, '每次停机事件关联所属产线'),
('rel_defect_work_order',  'defect_record',   'work_order',      'MANY_TO_ONE', 'LEFT JOIN', 'defect_records.work_order_id = work_orders.id',10, '每条质检不良记录归属于生产工单'),
('rel_defect_equipment',   'defect_record',   'equipment',       'MANY_TO_ONE', 'LEFT JOIN', 'defect_records.equipment_id = equipments.id',  10, '每条质检不良记录关联责任设备')
ON CONFLICT (relation_code) DO NOTHING;

INSERT INTO data_agent.dsl_metric (metric_code, metric_name, metric_type, entity_code, aggregation_type, expression, filter_expression, dependent_entities, unit, precision_value, result_type, polarity, numerator_expression, denominator_expression, description) VALUES
('total_output',          '总产量',         'STATISTICS', 'work_order',     'SUM',   'SUM(work_orders.actual_qty)',                                                                                                                          NULL,                                 NULL, '件',   0, 'INTEGER', 'POSITIVE', NULL, NULL, '生产工单实际总产量汇总'),
('completed_output',      '已完工产量',     'STATISTICS', 'work_order',     'SUM',   'SUM(work_orders.actual_qty)',                                                                                                                          'work_orders.status = ''COMPLETED''', NULL, '件',   0, 'INTEGER', 'POSITIVE', NULL, NULL, '仅统计已完工状态生产工单的实际产量（指标级口径过滤示例）'),
('good_output',           '良品产量',       'STATISTICS', 'work_order',     'SUM',   'SUM(work_orders.good_qty)',                                                                                                                            NULL,                                 NULL, '件',   0, 'INTEGER', 'POSITIVE', NULL, NULL, '生产工单合格良品总数量'),
('total_defect_qty',      '不良品总数',     'STATISTICS', 'work_order',     'SUM',   'SUM(work_orders.defect_qty)',                                                                                                                          NULL,                                 NULL, '件',   0, 'INTEGER', 'NEGATIVE', NULL, NULL, '生产工单不良品/缺陷总数量'),
('yield_rate',            '良品率',         'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(work_orders.good_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)',                                                                 NULL,                                 NULL, '%',    2, 'NUMBER',  'POSITIVE', 'SUM(work_orders.good_qty)', 'SUM(work_orders.actual_qty)', '生产合格率/良品率百分比（良品数/实际产量*100）'),
('total_downtime',        '总停机时长',     'STATISTICS', 'work_order',     'SUM',   'SUM(work_orders.downtime_minutes)',                                                                                                                    NULL,                                 NULL, '分钟', 0, 'INTEGER', 'NEGATIVE', NULL, NULL, '生产工单累计停机分钟数'),
('work_order_count',      '工单数量',       'STATISTICS', 'work_order',     'COUNT', 'COUNT(work_orders.id)',                                                                                                                                NULL,                                 NULL, '单',   0, 'INTEGER', 'NEUTRAL',  NULL, NULL, '生产工单总数'),
('equipment_count',       '设备数量',       'STATISTICS', 'equipment',      'COUNT', 'COUNT(equipments.id)',                                                                                                                                 NULL,                                 NULL, '台',   0, 'INTEGER', 'NEUTRAL',  NULL, NULL, '生产设备台账总数'),
('oee',                   '设备综合效率OEE','STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(work_orders.good_qty * work_orders.ideal_cycle_seconds) * 100.0 / NULLIF(SUM(work_orders.planned_runtime_minutes) * 60.0, 0), 2)',           NULL,                                 NULL, '%',    2, 'NUMBER',  'POSITIVE', 'SUM(work_orders.good_qty * work_orders.ideal_cycle_seconds)', 'SUM(work_orders.planned_runtime_minutes) * 60.0', '设备综合效率 OEE = 时间开动率 × 性能开动率 × 良品率（良品标准工时 / 计划稼动总时长 × 100%）'),
('availability_rate',     '时间开动率',     'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0)) * 100.0 / NULLIF(SUM(work_orders.planned_runtime_minutes), 0), 2)', NULL, NULL, '%',    2, 'NUMBER',  'POSITIVE', 'SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0))', 'SUM(work_orders.planned_runtime_minutes)', '时间开动率/稼动率 = (计划稼动时长 - 停机时长) / 计划稼动时长 × 100%'),
('performance_rate',      '性能开动率',     'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(work_orders.actual_qty * work_orders.ideal_cycle_seconds) * 100.0 / NULLIF(SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0)) * 60.0, 0), 2)', NULL, NULL, '%', 2, 'NUMBER', 'POSITIVE', 'SUM(work_orders.actual_qty * work_orders.ideal_cycle_seconds)', 'SUM(GREATEST(work_orders.planned_runtime_minutes - work_orders.downtime_minutes, 0)) * 60.0', '性能开动率 = 实际产量标准工时 / 实际运行净时长 × 100%'),
('plan_achievement_rate', '计划达成率',     'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(work_orders.actual_qty) * 100.0 / NULLIF(SUM(work_orders.planned_qty), 0), 2)',                                                              NULL,                                 NULL, '%',    2, 'NUMBER',  'POSITIVE', 'SUM(work_orders.actual_qty)', 'SUM(work_orders.planned_qty)', '生产计划达成率/完工率 = 实际产量 / 计划产量 × 100%'),
('defect_rate',           '不良率',         'STATISTICS', 'work_order',     'RATIO', 'ROUND(SUM(work_orders.defect_qty) * 100.0 / NULLIF(SUM(work_orders.actual_qty), 0), 2)',                                                               NULL,                                 NULL, '%',    2, 'NUMBER',  'NEGATIVE', 'SUM(work_orders.defect_qty)', 'SUM(work_orders.actual_qty)', '生产不良率/废品率 = 不良数 / 实际产量 × 100%'),
('equipment_downtime',    '设备停机时长',   'STATISTICS', 'downtime_event', 'SUM',   'SUM(downtime_events.duration_minutes)',                                                                                                                NULL,                                 NULL, '分钟', 0, 'INTEGER', 'NEGATIVE', NULL, NULL, '按设备停机事件统计的累计停机持续分钟数（支持按设备、故障分类、小时下钻）'),
('downtime_count',        '停机次数',       'STATISTICS', 'downtime_event', 'COUNT', 'COUNT(downtime_events.id)',                                                                                                                            NULL,                                 NULL, '次',   0, 'INTEGER', 'NEGATIVE', NULL, NULL, '设备停机故障发生总次数'),
('mttr_minutes',          '平均修复时间MTTR','STATISTICS','downtime_event', 'RATIO', 'ROUND(SUM(downtime_events.duration_minutes) * 1.0 / NULLIF(COUNT(downtime_events.id), 0), 2)',                                                         NULL,                                 NULL, '分钟', 2, 'NUMBER',  'NEGATIVE', 'SUM(downtime_events.duration_minutes)', 'COUNT(downtime_events.id)', '平均故障修复时间 MTTR = 累计停机时长 / 停机次数（分钟/次）'),
('defect_record_qty',     '质检不良数',     'STATISTICS', 'defect_record',  'SUM',   'SUM(defect_records.defect_qty)',                                                                                                                       NULL,                                 NULL, '件',   0, 'INTEGER', 'NEGATIVE', NULL, NULL, '质量检验明细表统计的不良品总数（支持按不良分类、原因柏拉图、处置方式和设备下钻）')
ON CONFLICT (metric_code) DO NOTHING;

-- Named Business Filter Rules (filter_scope = 'NAMED')
-- Note: For Row-Level Security (RLS), insert with filter_scope = 'ROW_PERMISSION', e.g.:
-- ('rls_plant_area', '厂区数据隔离', 'workshop', 'plant_area', 'EQ', 'ROW_PERMISSION', 'workshops.plant_area = :user.plantArea', '按登录用户所属厂区隔离数据', FALSE)
INSERT INTO data_agent.dsl_filter (filter_code, filter_name, entity_code, attribute_code, operator_type, filter_scope, expression, description, is_system) VALUES
('abnormal_work_order', '异常工单',   'work_order',     'order_status', 'CUSTOM', 'NAMED', 'work_orders.status = ''DELAYED'' OR work_orders.downtime_minutes >= 60', '延期或非计划停机达到60分钟及以上的异常生产工单', FALSE),
('high_volume_order',   '大批量工单', 'work_order',     'planned_qty',  'GTE',    'NAMED', 'work_orders.planned_qty >= 400',                                          '计划产量大于等于400件的大批量生产工单', FALSE),
('unplanned_downtime',  '非计划停机', 'downtime_event', 'is_planned',   'EQ',     'NAMED', 'downtime_events.is_planned = false',                                      '排除计划换模维保后的非计划设备故障停机事件', FALSE),
('scrap_defect',        '报废不良',   'defect_record',  'disposition',  'EQ',     'NAMED', 'defect_records.disposition = ''SCRAP''',                                  '处置方式为直接报废的严重质量缺陷记录', FALSE)
ON CONFLICT (filter_code) DO NOTHING;

INSERT INTO data_agent.dsl_dimension (dimension_code, dimension_name, entity_code, attribute_code, dimension_type, physical_column, description) VALUES
('workshop_name',    '车间',     'workshop',        'workshop_name',    'ENUM',      'workshops.workshop_name',         '制造车间名称：冲压车间、焊装车间、总装车间'),
('plant_area',       '厂区',     'workshop',        'plant_area',       'ENUM',      'workshops.plant_area',            '厂区：EAST_PLANT(东厂区)、WEST_PLANT(西厂区)'),
('line_name',        '产线',     'production_line', 'line_name',        'ATTRIBUTE', 'production_lines.line_name',      '生产线名称'),
('line_type',        '产线类型', 'production_line', 'line_type',        'ENUM',      'production_lines.line_type',      '工艺类型：STAMPING、WELDING、ASSEMBLY'),
('shift',            '班次',     'work_order',      'shift',            'ENUM',      'work_orders.shift',               '生产班次：DAY(白班)、NIGHT(夜班)'),
('order_status',     '工单状态', 'work_order',      'order_status',     'ENUM',      'work_orders.status',              '工单执行状态：COMPLETED、IN_PROGRESS、DELAYED'),
('product_name',     '产品名称', 'work_order',      'product_name',     'ATTRIBUTE', 'work_orders.product_name',        '生产品名'),
('equipment_status', '设备状态', 'equipment',       'equipment_status', 'ENUM',      'equipments.status',               '设备状态：RUNNING、MAINTENANCE、FAULT'),
('equipment_name',   '设备名称', 'equipment',       'equipment_name',   'ATTRIBUTE', 'equipments.equipment_name',       '具体生产设备/机台名称'),
('equipment_type',   '设备类型', 'equipment',       'equipment_type',   'ENUM',      'equipments.equipment_type',       '设备工艺类别：PRESS、ROBOT、WELDER、SENSOR、AGV、TORQUE、VISION'),
('fault_category',   '故障分类', 'downtime_event',  'fault_category',   'ENUM',      'downtime_events.fault_category',  '设备故障大类：MECHANICAL、ELECTRICAL、SENSOR、MATERIAL、CHANGEOVER'),
('fault_reason',     '故障原因', 'downtime_event',  'fault_reason',     'ATTRIBUTE', 'downtime_events.fault_reason',    '设备停机具体故障原因'),
('defect_category',  '不良分类', 'defect_record',   'defect_category',  'ENUM',      'defect_records.defect_category',  '质量缺陷大类：WELD_SPATTER、DIMENSIONAL、SURFACE_SCRATCH、TORQUE_FAIL、ALIGNMENT'),
('defect_reason',    '不良原因', 'defect_record',   'defect_reason',    'ATTRIBUTE', 'defect_records.defect_reason',    '具体质量不良原因描述'),
('disposition',      '处置方式', 'defect_record',   'disposition',      'ENUM',      'defect_records.disposition',      '不良品处置方式：REWORK、SCRAP、CONCESSION')
ON CONFLICT (dimension_code) DO NOTHING;

INSERT INTO data_agent.dsl_dimension_value (dimension_code, value_code, value_name, physical_value, description) VALUES
('workshop_name',    '冲压车间',        '冲压车间',   '冲压车间',        '冲压车间'),
('workshop_name',    '焊装车间',        '焊装车间',   '焊装车间',        '焊装车间'),
('workshop_name',    '总装车间',        '总装车间',   '总装车间',        '总装车间'),
('plant_area',       'EAST_PLANT',      '东厂区',     'EAST_PLANT',      '东厂区'),
('plant_area',       'WEST_PLANT',      '西厂区',     'WEST_PLANT',      '西厂区'),
('line_type',        'STAMPING',        '冲压工艺',   'STAMPING',        '冲压工艺产线'),
('line_type',        'WELDING',         '焊装工艺',   'WELDING',         '焊装工艺产线'),
('line_type',        'ASSEMBLY',        '总装工艺',   'ASSEMBLY',        '总装工艺产线'),
('shift',            'DAY',             '白班',       'DAY',             '白班生产'),
('shift',            'NIGHT',           '夜班',       'NIGHT',           '夜班生产'),
('order_status',     'COMPLETED',       '已完工',     'COMPLETED',       '已完成工单'),
('order_status',     'IN_PROGRESS',     '生产中',     'IN_PROGRESS',     '进行中工单'),
('order_status',     'DELAYED',         '已延期',     'DELAYED',         '延期/异常工单'),
('equipment_status', 'RUNNING',         '运行中',     'RUNNING',         '正常运行设备'),
('equipment_status', 'MAINTENANCE',     '维保中',     'MAINTENANCE',     '计划维保设备'),
('equipment_status', 'FAULT',           '故障',       'FAULT',           '故障停机设备'),
('fault_category',   'MECHANICAL',      '机械故障',   'MECHANICAL',      '机械传动与夹具类故障'),
('fault_category',   'ELECTRICAL',      '电气故障',   'ELECTRICAL',      '电气与变频控制类故障'),
('fault_category',   'SENSOR',          '传感器异常', 'SENSOR',          '视觉/激光传感器检测异常'),
('fault_category',   'MATERIAL',        '缺料等待',   'MATERIAL',        '物流上料等待停机'),
('fault_category',   'CHANGEOVER',      '换模换型',   'CHANGEOVER',      '计划换模换型调试'),
('defect_category',  'WELD_SPATTER',    '焊渣飞溅',   'WELD_SPATTER',    '焊接飞溅缺陷'),
('defect_category',  'DIMENSIONAL',     '尺寸超差',   'DIMENSIONAL',     '关键尺寸公差超标'),
('defect_category',  'SURFACE_SCRATCH', '表面划伤',   'SURFACE_SCRATCH', '冲压件外观表面划伤'),
('defect_category',  'TORQUE_FAIL',     '扭矩不合格', 'TORQUE_FAIL',     '拧紧枪扭矩检测不达标'),
('defect_category',  'ALIGNMENT',       '装配偏移',   'ALIGNMENT',       '定位或装配间隙偏移'),
('disposition',      'REWORK',          '返工',       'REWORK',          '返工修复处理'),
('disposition',      'SCRAP',           '报废',       'SCRAP',           '直接报废处理'),
('disposition',      'CONCESSION',      '让步接收',   'CONCESSION',      '评审让步接收')
ON CONFLICT DO NOTHING;

INSERT INTO data_agent.dsl_metric_dimension (metric_code, dimension_code, relation_type, is_required, description) VALUES
('total_output',          'workshop_name',    'GROUP', FALSE, '按车间统计总产量'),
('total_output',          'line_name',        'GROUP', FALSE, '按产线统计总产量'),
('total_output',          'shift',            'GROUP', FALSE, '按班次统计总产量'),
('total_output',          'product_name',     'GROUP', FALSE, '按产品统计总产量'),
('yield_rate',            'workshop_name',    'GROUP', FALSE, '按车间统计良品率'),
('yield_rate',            'line_name',        'GROUP', FALSE, '按产线统计良品率'),
('yield_rate',            'shift',            'GROUP', FALSE, '按班次统计良品率'),
('total_defect_qty',      'workshop_name',    'GROUP', FALSE, '按车间统计不良品数'),
('total_defect_qty',      'line_name',        'GROUP', FALSE, '按产线统计不良品数'),
('total_downtime',        'workshop_name',    'GROUP', FALSE, '按车间统计停机时长'),
('total_downtime',        'line_name',        'GROUP', FALSE, '按产线统计停机时长'),
('work_order_count',      'workshop_name',    'GROUP', FALSE, '按车间统计工单数'),
('work_order_count',      'order_status',     'GROUP', FALSE, '按状态统计工单数'),
('equipment_count',       'workshop_name',    'GROUP', FALSE, '按车间统计设备数'),
('equipment_count',       'equipment_status', 'GROUP', FALSE, '按状态统计设备数'),
('oee',                   'workshop_name',    'GROUP', FALSE, '按车间统计OEE'),
('oee',                   'line_name',        'GROUP', FALSE, '按产线统计OEE'),
('oee',                   'shift',            'GROUP', FALSE, '按班次统计OEE'),
('availability_rate',     'workshop_name',    'GROUP', FALSE, '按车间统计时间开动率'),
('availability_rate',     'line_name',        'GROUP', FALSE, '按产线统计时间开动率'),
('plan_achievement_rate', 'workshop_name',    'GROUP', FALSE, '按车间统计计划达成率'),
('plan_achievement_rate', 'line_name',        'GROUP', FALSE, '按产线统计计划达成率'),
('defect_rate',           'workshop_name',    'GROUP', FALSE, '按车间统计不良率'),
('defect_rate',           'line_name',        'GROUP', FALSE, '按产线统计不良率'),
('equipment_downtime',    'equipment_name',   'GROUP', FALSE, '按设备统计停机时长'),
('equipment_downtime',    'fault_category',   'GROUP', FALSE, '按故障分类统计停机时长'),
('equipment_downtime',    'workshop_name',    'GROUP', FALSE, '按车间统计设备停机时长'),
('mttr_minutes',          'equipment_name',   'GROUP', FALSE, '按设备统计平均修复时间MTTR'),
('mttr_minutes',          'fault_category',   'GROUP', FALSE, '按故障分类统计MTTR'),
('defect_record_qty',     'defect_category',  'GROUP', FALSE, '按不良分类做柏拉图统计'),
('defect_record_qty',     'disposition',      'GROUP', FALSE, '按处置方式统计质检不良数'),
('defect_record_qty',     'equipment_name',   'GROUP', FALSE, '按设备统计质检不良数')
ON CONFLICT (metric_code, dimension_code) DO NOTHING;

INSERT INTO data_agent.dsl_synonym (synonym_text, object_type, object_code, standard_name, description) VALUES
('产出量',       'METRIC',    'total_output',          '总产量',           '产量/产出/完工数映射 total_output'),
('总产量',       'METRIC',    'total_output',          '总产量',           '总产出映射 total_output'),
('合格率',       'METRIC',    'yield_rate',            '良品率',           '良率/合格率/直通率映射 yield_rate'),
('良率',         'METRIC',    'yield_rate',            '良品率',           '良品率简称映射 yield_rate'),
('不良数',       'METRIC',    'total_defect_qty',      '不良品总数',       '次品数/缺陷数映射 total_defect_qty'),
('停机时间',     'METRIC',    'total_downtime',        '总停机时长',       '异常停机分钟数映射 total_downtime'),
('工单数',       'METRIC',    'work_order_count',      '工单数量',         '生产工单数量映射 work_order_count'),
('设备数',       'METRIC',    'equipment_count',       '设备数量',         '机台数/设备总数映射 equipment_count'),
('车间',         'DIMENSION', 'workshop_name',         '车间',             '制造车间映射 workshop_name'),
('生产线',       'DIMENSION', 'line_name',             '产线',             '产线名称映射 line_name'),
('白班夜班',     'DIMENSION', 'shift',                 '班次',             '班次映射 shift'),
('机台状态',     'DIMENSION', 'equipment_status',      '设备状态',         '设备运行状态映射 equipment_status'),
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
 'SEED'),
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
