-- Open Data Agent v0.2.0: Semantic Metadata Schema (PostgreSQL + pgvector)
-- Note: Default embedding dimension is 1024 (e.g. BAAI/bge-m3).
-- If you use another embedding model (e.g. 768 or 1536 dims), adjust vector(1024) accordingly.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'vector') THEN
        CREATE EXTENSION vector;
    END IF;
END
$$;
CREATE SCHEMA IF NOT EXISTS data_agent;

-- =====================================================================
-- Tier 1: Core Semantic Modeling (Required)
-- =====================================================================

-- 1. Business Entities
CREATE TABLE IF NOT EXISTS data_agent.dsl_entity (
    id                  SERIAL PRIMARY KEY,
    entity_code         VARCHAR(64) NOT NULL,
    entity_name         VARCHAR(128) NOT NULL,
    entity_type         VARCHAR(32) DEFAULT 'ENTITY',
    datasource_code     VARCHAR(64) DEFAULT 'default',
    domain_code         VARCHAR(64) DEFAULT 'default',
    physical_table      VARCHAR(128) NOT NULL,
    primary_key         VARCHAR(64),
    default_time_column VARCHAR(128),
    description         VARCHAR(500),
    embedding           vector(1024),
    is_deleted          BOOLEAN DEFAULT FALSE,
    creator             VARCHAR(64),
    created_dt          BIGINT,
    last_editor         VARCHAR(64),
    last_edited_dt      BIGINT
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_entity_code ON data_agent.dsl_entity (entity_code);
CREATE INDEX IF NOT EXISTS ix_dsl_entity_domain ON data_agent.dsl_entity (domain_code);
CREATE INDEX IF NOT EXISTS idx_dsl_entity_embedding_hnsw ON data_agent.dsl_entity USING hnsw (embedding vector_cosine_ops);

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
CREATE INDEX IF NOT EXISTS idx_dsl_attribute_embedding_hnsw ON data_agent.dsl_attribute USING hnsw (embedding vector_cosine_ops);

-- 3. Entity Relations (JOIN Graph)
CREATE TABLE IF NOT EXISTS data_agent.dsl_relation (
    id             SERIAL PRIMARY KEY,
    relation_code  VARCHAR(64) NOT NULL,
    source_entity  VARCHAR(64) NOT NULL,
    target_entity  VARCHAR(64) NOT NULL,
    relation_type  VARCHAR(32) NOT NULL,
    join_type      VARCHAR(32) DEFAULT 'LEFT JOIN',
    join_condition VARCHAR(500) NOT NULL,
    table_alias    VARCHAR(64),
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

-- 4. Semantic Metrics (replaces dsl_metric_attribute via dependent_entities + supports metric-level filter_expression)
CREATE TABLE IF NOT EXISTS data_agent.dsl_metric (
    id                 SERIAL PRIMARY KEY,
    metric_code        VARCHAR(64) NOT NULL,
    metric_name        VARCHAR(128) NOT NULL,
    metric_type        VARCHAR(32) DEFAULT 'STATISTICS',
    entity_code        VARCHAR(64) NOT NULL,
    aggregation_type   VARCHAR(32),
    expression         VARCHAR(1000) NOT NULL,
    filter_expression  VARCHAR(1000),
    dependent_entities VARCHAR(500),
    unit               VARCHAR(32),
    precision_value    INT,
    result_type        VARCHAR(32) DEFAULT 'NUMBER',
    polarity           VARCHAR(16) DEFAULT 'POSITIVE',
    numerator_expression   VARCHAR(500),
    denominator_expression VARCHAR(500),
    description        VARCHAR(500),
    embedding          vector(1024),
    is_deleted         BOOLEAN DEFAULT FALSE,
    creator            VARCHAR(64),
    created_dt         BIGINT,
    last_editor        VARCHAR(64),
    last_edited_dt     BIGINT
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_metric_code ON data_agent.dsl_metric (metric_code);
CREATE INDEX IF NOT EXISTS ix_dsl_metric_entity_code ON data_agent.dsl_metric (entity_code);
CREATE INDEX IF NOT EXISTS idx_dsl_metric_embedding_hnsw ON data_agent.dsl_metric USING hnsw (embedding vector_cosine_ops);

-- =====================================================================
-- Tier 2: Precision, Routing & Enterprise Governance (Optional / On-Demand)
-- =====================================================================

-- 5. Business DataSources (Multi-DB PostgreSQL routing; single-DB setups can leave empty and use application.yaml default)
CREATE TABLE IF NOT EXISTS data_agent.dsl_datasource (
    id                   SERIAL PRIMARY KEY,
    datasource_code      VARCHAR(64) NOT NULL,
    datasource_name      VARCHAR(128) NOT NULL,
    dialect              VARCHAR(32) NOT NULL DEFAULT 'postgresql',
    jdbc_url             VARCHAR(512) NOT NULL,
    username             VARCHAR(128),
    password             VARCHAR(256),
    driver_class_name    VARCHAR(128),
    read_only            BOOLEAN DEFAULT TRUE,
    max_pool_size        INT DEFAULT 10,
    statement_timeout_ms INT DEFAULT 10000,
    max_rows             INT DEFAULT 500,
    description          VARCHAR(500),
    is_enabled           BOOLEAN DEFAULT TRUE,
    is_deleted           BOOLEAN DEFAULT FALSE,
    creator              VARCHAR(64),
    created_dt           BIGINT,
    last_editor          VARCHAR(64),
    last_edited_dt       BIGINT
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_datasource_code ON data_agent.dsl_datasource (datasource_code);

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
CREATE INDEX IF NOT EXISTS idx_dsl_dimension_embedding_hnsw ON data_agent.dsl_dimension USING hnsw (embedding vector_cosine_ops);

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
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_dim_value ON data_agent.dsl_dimension_value (dimension_code, value_code);
CREATE INDEX IF NOT EXISTS idx_dsl_dim_value_embedding_hnsw ON data_agent.dsl_dimension_value USING hnsw (embedding vector_cosine_ops);

-- 8. Metric-Dimension Compatibility (Governance whitelist & required dimensions)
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

-- 9. Filters: SYSTEM (always applied), NAMED (semantic business rules), ROW_PERMISSION (dynamic :user.<key> RLS)
CREATE TABLE IF NOT EXISTS data_agent.dsl_filter (
    id             SERIAL PRIMARY KEY,
    filter_code    VARCHAR(64) NOT NULL,
    filter_name    VARCHAR(128),
    entity_code    VARCHAR(64) NOT NULL,
    attribute_code VARCHAR(64),
    operator_type  VARCHAR(32),
    filter_scope   VARCHAR(32) DEFAULT 'NAMED',
    expression     VARCHAR(1000) NOT NULL,
    description    VARCHAR(500),
    embedding      vector(1024),
    is_system      BOOLEAN DEFAULT FALSE,
    is_deleted     BOOLEAN DEFAULT FALSE,
    creator        VARCHAR(64),
    created_dt     BIGINT,
    last_editor    VARCHAR(64),
    last_edited_dt BIGINT
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_filter_code ON data_agent.dsl_filter (filter_code);
CREATE INDEX IF NOT EXISTS ix_dsl_filter_entity ON data_agent.dsl_filter (entity_code);
CREATE INDEX IF NOT EXISTS ix_dsl_filter_scope ON data_agent.dsl_filter (filter_scope);
CREATE INDEX IF NOT EXISTS idx_dsl_filter_embedding_hnsw ON data_agent.dsl_filter USING hnsw (embedding vector_cosine_ops);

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
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_synonym ON data_agent.dsl_synonym (synonym_text, object_type, object_code);
CREATE INDEX IF NOT EXISTS idx_dsl_synonym_embedding_hnsw ON data_agent.dsl_synonym USING hnsw (embedding vector_cosine_ops);

-- =====================================================================
-- Tier 3: Continuous Accuracy Flywheel
-- =====================================================================

-- 11. Golden Cases (Verified Question -> SemanticQueryDSL Few-Shot Library, dialect-agnostic)
CREATE TABLE IF NOT EXISTS data_agent.dsl_golden_case (
    id             SERIAL PRIMARY KEY,
    case_code      VARCHAR(64) NOT NULL,
    question       TEXT NOT NULL,
    intent         VARCHAR(32),
    dsl_json       TEXT NOT NULL,
    description    VARCHAR(500),
    source         VARCHAR(32) DEFAULT 'MANUAL',
    embedding      vector(1024),
    is_deleted     BOOLEAN DEFAULT FALSE,
    creator        VARCHAR(64),
    created_dt     BIGINT,
    last_editor    VARCHAR(64),
    last_edited_dt BIGINT
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_dsl_golden_case_code ON data_agent.dsl_golden_case (case_code);
CREATE INDEX IF NOT EXISTS idx_dsl_golden_case_embedding_hnsw ON data_agent.dsl_golden_case USING hnsw (embedding vector_cosine_ops);

-- 12. Bad Cases (Failed / Denied / User-Flagged Queries Pending Human Review & Promotion)
CREATE TABLE IF NOT EXISTS data_agent.dsl_bad_case (
    id             BIGSERIAL PRIMARY KEY,
    session_id     VARCHAR(64),
    question       TEXT NOT NULL,
    intent         VARCHAR(32),
    dsl_json       TEXT,
    generated_sql  TEXT,
    failure_stage  VARCHAR(32) NOT NULL,
    failure_reason TEXT,
    status         VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    corrected_dsl  TEXT,
    reviewed_by    VARCHAR(64),
    reviewed_at    TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_dsl_bad_case_status ON data_agent.dsl_bad_case (status, created_at DESC);
