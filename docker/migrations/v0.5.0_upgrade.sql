-- Open Data Agent v0.5.0 Idempotent Schema Upgrade (PostgreSQL + pgvector)
-- Safe to run repeatedly on existing v0.2.0 / v0.3.0 / v0.4.0 databases without data loss.

-- =====================================================================
-- 1. pgvector HNSW Indexes (Cosine Distance <=>)
--    Accelerates vector recall across all 8 semantic tables + long-term memory summary.
-- =====================================================================
CREATE INDEX IF NOT EXISTS idx_dsl_entity_embedding_hnsw
    ON data_agent.dsl_entity USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_dsl_attribute_embedding_hnsw
    ON data_agent.dsl_attribute USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_dsl_metric_embedding_hnsw
    ON data_agent.dsl_metric USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_dsl_dimension_embedding_hnsw
    ON data_agent.dsl_dimension USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_dsl_dim_value_embedding_hnsw
    ON data_agent.dsl_dimension_value USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_dsl_filter_embedding_hnsw
    ON data_agent.dsl_filter USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_dsl_synonym_embedding_hnsw
    ON data_agent.dsl_synonym USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_dsl_golden_case_embedding_hnsw
    ON data_agent.dsl_golden_case USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_memory_summary_embedding_hnsw
    ON data_agent.memory_session_summary USING hnsw (summary_embedding vector_cosine_ops);

-- =====================================================================
-- 2. Reference SQL Template: Switching Embedding Vector Dimension
--    Default dimension is vector(1024) for BAAI/bge-m3.
--    If your deployment uses a 768-dim (e.g. nomic-embed-text, bge-base)
--    or 1536-dim (e.g. OpenAI text-embedding-3-small) model:
--      1) Run the commented ALTER statements below (replace <DIM> with 768, 1024, or 1536).
--      2) Trigger POST /api/v1/metadata/reindex?force=true to regenerate all embeddings.
-- =====================================================================
/*
-- Example: Switch from vector(1024) to vector(1536) (or vector(768)):
-- Replace 1536 with your target model dimension (768 / 1024 / 1536).

DROP INDEX IF EXISTS data_agent.idx_dsl_entity_embedding_hnsw;
DROP INDEX IF EXISTS data_agent.idx_dsl_attribute_embedding_hnsw;
DROP INDEX IF EXISTS data_agent.idx_dsl_metric_embedding_hnsw;
DROP INDEX IF EXISTS data_agent.idx_dsl_dimension_embedding_hnsw;
DROP INDEX IF EXISTS data_agent.idx_dsl_dim_value_embedding_hnsw;
DROP INDEX IF EXISTS data_agent.idx_dsl_filter_embedding_hnsw;
DROP INDEX IF EXISTS data_agent.idx_dsl_synonym_embedding_hnsw;
DROP INDEX IF EXISTS data_agent.idx_dsl_golden_case_embedding_hnsw;
DROP INDEX IF EXISTS data_agent.idx_memory_summary_embedding_hnsw;

ALTER TABLE data_agent.dsl_entity             ALTER COLUMN embedding         TYPE vector(1536) USING NULL;
ALTER TABLE data_agent.dsl_attribute          ALTER COLUMN embedding         TYPE vector(1536) USING NULL;
ALTER TABLE data_agent.dsl_metric             ALTER COLUMN embedding         TYPE vector(1536) USING NULL;
ALTER TABLE data_agent.dsl_dimension          ALTER COLUMN embedding         TYPE vector(1536) USING NULL;
ALTER TABLE data_agent.dsl_dimension_value    ALTER COLUMN embedding         TYPE vector(1536) USING NULL;
ALTER TABLE data_agent.dsl_filter             ALTER COLUMN embedding         TYPE vector(1536) USING NULL;
ALTER TABLE data_agent.dsl_synonym            ALTER COLUMN embedding         TYPE vector(1536) USING NULL;
ALTER TABLE data_agent.dsl_golden_case        ALTER COLUMN embedding         TYPE vector(1536) USING NULL;
ALTER TABLE data_agent.memory_session_summary ALTER COLUMN summary_embedding TYPE vector(1536) USING NULL;

CREATE INDEX IF NOT EXISTS idx_dsl_entity_embedding_hnsw      ON data_agent.dsl_entity USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_dsl_attribute_embedding_hnsw   ON data_agent.dsl_attribute USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_dsl_metric_embedding_hnsw      ON data_agent.dsl_metric USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_dsl_dimension_embedding_hnsw   ON data_agent.dsl_dimension USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_dsl_dim_value_embedding_hnsw   ON data_agent.dsl_dimension_value USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_dsl_filter_embedding_hnsw      ON data_agent.dsl_filter USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_dsl_synonym_embedding_hnsw     ON data_agent.dsl_synonym USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_dsl_golden_case_embedding_hnsw ON data_agent.dsl_golden_case USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_memory_summary_embedding_hnsw  ON data_agent.memory_session_summary USING hnsw (summary_embedding vector_cosine_ops);
*/
