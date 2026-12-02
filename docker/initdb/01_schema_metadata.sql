-- Open Data Agent: Semantic Metadata Schema (PostgreSQL + pgvector)
CREATE EXTENSION IF NOT EXISTS vector;
CREATE SCHEMA IF NOT EXISTS data_agent;

-- 1. Business Entities
CREATE TABLE IF NOT EXISTS data_agent.dsl_entity (
    id             SERIAL PRIMARY KEY,
    entity_code    VARCHAR(64) NOT NULL,
    entity_name    VARCHAR(128) NOT NULL,
    entity_type    VARCHAR(32) DEFAULT 'ENTITY',
    physical_table VARCHAR(128) NOT NULL,
    primary_key    VARCHAR(64),
    description    VARCHAR(500),
    embedding      vector(1024),
    is_deleted     BOOLEAN DEFAULT FALSE,
    creator        VARCHAR(64),
    created_dt     BIGINT,
    last_editor    VARCHAR(64),
    last_edited_dt BIGINT
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_entity_code ON data_agent.dsl_entity (entity_code);

-- 2. Entity Attributes
CREATE TABLE IF NOT EXISTS data_agent.dsl_attribute (
    id              SERIAL PRIMARY KEY,
    entity_code     VARCHAR(64) NOT NULL,
    attribute_code  VARCHAR(64) NOT NULL,
    attribute_name  VARCHAR(128) NOT NULL,
    physical_column VARCHAR(128) NOT NULL,
    data_type       VARCHAR(32),
    attribute_type  VARCHAR(32) DEFAULT 'ATTRIBUTE',
    description     VARCHAR(500),
    embedding       vector(1024),
    is_queryable    BOOLEAN DEFAULT TRUE,
    is_aggregatable BOOLEAN DEFAULT FALSE,
    is_deleted      BOOLEAN DEFAULT FALSE,
    creator         VARCHAR(64),
    created_dt      BIGINT,
    last_editor     VARCHAR(64),
    last_edited_dt  BIGINT
);
CREATE INDEX IF NOT EXISTS ix_dsl_attribute_entity_code ON data_agent.dsl_attribute (entity_code);
CREATE INDEX IF NOT EXISTS ix_dsl_attribute_code ON data_agent.dsl_attribute (attribute_code);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_attribute ON data_agent.dsl_attribute (entity_code, attribute_code);

-- 3. Entity Relations (JOIN Graph)
CREATE TABLE IF NOT EXISTS data_agent.dsl_relation (
    id             SERIAL PRIMARY KEY,
    relation_code  VARCHAR(64) NOT NULL,
    source_entity  VARCHAR(64) NOT NULL,
    target_entity  VARCHAR(64) NOT NULL,
    relation_type  VARCHAR(32) NOT NULL,
    join_type      VARCHAR(32) DEFAULT 'LEFT JOIN',
    join_condition VARCHAR(500) NOT NULL,
    priority       INT DEFAULT 0,
    description    VARCHAR(500),
    is_deleted     BOOLEAN DEFAULT FALSE,
    creator        VARCHAR(64),
    created_dt     BIGINT,
    last_editor    VARCHAR(64),
    last_edited_dt BIGINT
);
CREATE INDEX IF NOT EXISTS ix_dsl_relation_source ON data_agent.dsl_relation (source_entity);
CREATE INDEX IF NOT EXISTS ix_dsl_relation_target ON data_agent.dsl_relation (target_entity);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_relation_code ON data_agent.dsl_relation (relation_code);

-- 4. Semantic Metrics
CREATE TABLE IF NOT EXISTS data_agent.dsl_metric (
    id               SERIAL PRIMARY KEY,
    metric_code      VARCHAR(64) NOT NULL,
    metric_name      VARCHAR(128) NOT NULL,
    metric_type      VARCHAR(32) DEFAULT 'STATISTICS',
    entity_code      VARCHAR(64) NOT NULL,
    aggregation_type VARCHAR(32),
    expression       VARCHAR(1000) NOT NULL,
    unit             VARCHAR(32),
    precision_value  INT,
    result_type      VARCHAR(32) DEFAULT 'NUMBER',
    description      VARCHAR(500),
    embedding        vector(1024),
    is_deleted       BOOLEAN DEFAULT FALSE,
    creator          VARCHAR(64),
    created_dt       BIGINT,
    last_editor      VARCHAR(64),
    last_edited_dt   BIGINT
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_metric_code ON data_agent.dsl_metric (metric_code);
CREATE INDEX IF NOT EXISTS ix_dsl_metric_entity_code ON data_agent.dsl_metric (entity_code);

-- 5. Metric Attribute Dependencies
CREATE TABLE IF NOT EXISTS data_agent.dsl_metric_attribute (
    id             SERIAL PRIMARY KEY,
    metric_code    VARCHAR(64) NOT NULL,
    entity_code    VARCHAR(64) NOT NULL,
    attribute_code VARCHAR(64) NOT NULL,
    role_type      VARCHAR(32) DEFAULT 'MEASURE',
    description    VARCHAR(500),
    is_deleted     BOOLEAN DEFAULT FALSE,
    creator        VARCHAR(64),
    created_dt     BIGINT,
    last_editor    VARCHAR(64),
    last_edited_dt BIGINT
);
CREATE INDEX IF NOT EXISTS ix_dsl_metric_attr_metric ON data_agent.dsl_metric_attribute (metric_code);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_metric_attribute ON data_agent.dsl_metric_attribute (metric_code, attribute_code);

-- 6. Dimensions
CREATE TABLE IF NOT EXISTS data_agent.dsl_dimension (
    id              SERIAL PRIMARY KEY,
    dimension_code  VARCHAR(64) NOT NULL,
    dimension_name  VARCHAR(128) NOT NULL,
    entity_code     VARCHAR(64) NOT NULL,
    attribute_code  VARCHAR(64),
    dimension_type  VARCHAR(32) DEFAULT 'ATTRIBUTE',
    physical_column VARCHAR(128) NOT NULL,
    description     VARCHAR(500),
    embedding       vector(1024),
    is_queryable    BOOLEAN DEFAULT TRUE,
    is_deleted      BOOLEAN DEFAULT FALSE,
    creator         VARCHAR(64),
    created_dt      BIGINT,
    last_editor     VARCHAR(64),
    last_edited_dt  BIGINT
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_dimension_code ON data_agent.dsl_dimension (dimension_code);
CREATE INDEX IF NOT EXISTS ix_dsl_dimension_entity ON data_agent.dsl_dimension (entity_code);

-- 7. Dimension Enum Values
CREATE TABLE IF NOT EXISTS data_agent.dsl_dimension_value (
    id             SERIAL PRIMARY KEY,
    dimension_code VARCHAR(64) NOT NULL,
    value_code     VARCHAR(64) NOT NULL,
    value_name     VARCHAR(128) NOT NULL,
    physical_value VARCHAR(128) NOT NULL,
    description    VARCHAR(500),
    embedding      vector(1024),
    is_deleted     BOOLEAN DEFAULT FALSE,
    creator        VARCHAR(64),
    created_dt     BIGINT,
    last_editor    VARCHAR(64),
    last_edited_dt BIGINT
);
CREATE INDEX IF NOT EXISTS ix_dsl_dim_value_dim ON data_agent.dsl_dimension_value (dimension_code);
CREATE INDEX IF NOT EXISTS ix_dsl_dim_value_code ON data_agent.dsl_dimension_value (value_code);

-- 8. Metric-Dimension Compatibility
CREATE TABLE IF NOT EXISTS data_agent.dsl_metric_dimension (
    id             SERIAL PRIMARY KEY,
    metric_code    VARCHAR(64) NOT NULL,
    dimension_code VARCHAR(64) NOT NULL,
    relation_type  VARCHAR(32) DEFAULT 'GROUP',
    description    VARCHAR(500),
    is_required    BOOLEAN DEFAULT FALSE,
    is_deleted     BOOLEAN DEFAULT FALSE,
    creator        VARCHAR(64),
    created_dt     BIGINT,
    last_editor    VARCHAR(64),
    last_edited_dt BIGINT
);
CREATE INDEX IF NOT EXISTS ix_dsl_metric_dim_metric ON data_agent.dsl_metric_dimension (metric_code);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_metric_dimension ON data_agent.dsl_metric_dimension (metric_code, dimension_code);

-- 9. System / Preset Business Filters
CREATE TABLE IF NOT EXISTS data_agent.dsl_filter (
    id             SERIAL PRIMARY KEY,
    filter_code    VARCHAR(64) NOT NULL,
    filter_name    VARCHAR(128),
    entity_code    VARCHAR(64) NOT NULL,
    attribute_code VARCHAR(64),
    operator_type  VARCHAR(32),
    expression     VARCHAR(1000) NOT NULL,
    description    VARCHAR(500),
    is_system      BOOLEAN DEFAULT FALSE,
    is_deleted     BOOLEAN DEFAULT FALSE,
    creator        VARCHAR(64),
    created_dt     BIGINT,
    last_editor    VARCHAR(64),
    last_edited_dt BIGINT
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_filter_code ON data_agent.dsl_filter (filter_code);
CREATE INDEX IF NOT EXISTS ix_dsl_filter_entity ON data_agent.dsl_filter (entity_code);

-- 10. Business Synonyms
CREATE TABLE IF NOT EXISTS data_agent.dsl_synonym (
    id             SERIAL PRIMARY KEY,
    synonym_text   VARCHAR(128) NOT NULL,
    object_type    VARCHAR(32) NOT NULL,
    object_code    VARCHAR(64) NOT NULL,
    standard_name  VARCHAR(128),
    description    VARCHAR(500),
    embedding      vector(1024),
    is_deleted     BOOLEAN DEFAULT FALSE,
    creator        VARCHAR(64),
    created_dt     BIGINT,
    last_editor    VARCHAR(64),
    last_edited_dt BIGINT
);
CREATE INDEX IF NOT EXISTS ix_dsl_synonym_text ON data_agent.dsl_synonym (synonym_text);
CREATE INDEX IF NOT EXISTS ix_dsl_synonym_obj ON data_agent.dsl_synonym (object_code);
