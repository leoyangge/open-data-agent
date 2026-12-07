-- Open Data Agent v0.4.0 Idempotent Schema Upgrade (PostgreSQL)
-- Safe to run on existing v0.2.0 / v0.3.0 databases without dropping volumes.

ALTER TABLE data_agent.dsl_metric
    ADD COLUMN IF NOT EXISTS polarity VARCHAR(16) DEFAULT 'POSITIVE';

ALTER TABLE data_agent.dsl_metric
    ADD COLUMN IF NOT EXISTS numerator_expression VARCHAR(500);

ALTER TABLE data_agent.dsl_metric
    ADD COLUMN IF NOT EXISTS denominator_expression VARCHAR(500);

-- Backfill smart manufacturing demo metrics (no-op if custom metrics are used)
UPDATE data_agent.dsl_metric SET polarity = 'POSITIVE'
WHERE metric_code IN ('total_output', 'completed_output', 'good_output', 'yield_rate')
  AND (polarity IS NULL OR polarity = '');

UPDATE data_agent.dsl_metric SET polarity = 'NEGATIVE'
WHERE metric_code IN ('total_defect_qty', 'total_downtime');

UPDATE data_agent.dsl_metric SET polarity = 'NEUTRAL'
WHERE metric_code IN ('work_order_count', 'equipment_count');

UPDATE data_agent.dsl_metric
SET numerator_expression = 'SUM(work_orders.good_qty)',
    denominator_expression = 'SUM(work_orders.actual_qty)'
WHERE metric_code = 'yield_rate'
  AND numerator_expression IS NULL
  AND denominator_expression IS NULL;
