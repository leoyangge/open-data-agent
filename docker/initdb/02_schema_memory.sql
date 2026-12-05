-- Open Data Agent: Long-Term Conversation Memory Schema
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'vector') THEN
        CREATE EXTENSION vector;
    END IF;
END
$$;
CREATE SCHEMA IF NOT EXISTS data_agent;

-- Turn-level archive
CREATE TABLE IF NOT EXISTS data_agent.memory_session_archive (
    id                  BIGSERIAL PRIMARY KEY,
    session_id          VARCHAR(64) NOT NULL,
    user_id             VARCHAR(64),
    question            TEXT NOT NULL,
    effective_question  TEXT,
    dsl_json            TEXT,
    answer              TEXT,
    turn_type           VARCHAR(16) NOT NULL DEFAULT 'SQL',
    question_embedding  vector(1024),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_memory_archive_session ON data_agent.memory_session_archive (session_id);
CREATE INDEX IF NOT EXISTS idx_memory_archive_user ON data_agent.memory_session_archive (user_id, created_at);

-- Compressed session summaries (1 row per session, upserted)
CREATE TABLE IF NOT EXISTS data_agent.memory_session_summary (
    id            BIGSERIAL PRIMARY KEY,
    session_id    VARCHAR(64) NOT NULL UNIQUE,
    user_id       VARCHAR(64),
    summary       TEXT NOT NULL,
    turn_count    INT,
    first_turn_at TIMESTAMPTZ,
    last_turn_at  TIMESTAMPTZ,
    summarized_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_memory_summary_user ON data_agent.memory_session_summary (user_id);

-- Long-term user profile (1 row per user, upserted)
CREATE TABLE IF NOT EXISTS data_agent.memory_user_profile (
    user_id      VARCHAR(64) PRIMARY KEY,
    profile_json TEXT NOT NULL,
    summary_seen BIGINT NOT NULL DEFAULT 0,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
