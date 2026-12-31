-- V14: why documents failed in an ingestion run (issue #97): some of them, as [{"document": ..., "error": ...}].
-- NULL if the run did not reach its end, or a server from before this migration wrote it
ALTER TABLE ingestion_runs ADD COLUMN IF NOT EXISTS failures JSONB;
