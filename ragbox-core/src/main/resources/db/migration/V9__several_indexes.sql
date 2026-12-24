-- V9: rows for more than one search index (issue #183).

-- First, and in the order in which servers that are running use them, so that this cannot deadlock with their writes
LOCK TABLE document_registry IN SHARE ROW EXCLUSIVE MODE;

ALTER TABLE search_indexes
    ADD COLUMN IF NOT EXISTS state_since TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- An administrator's pause of the work on an index that is not active
    ADD COLUMN IF NOT EXISTS paused BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT search_indexes_one_building EXCLUDE (state WITH =) WHERE (state = 'building') DEFERRABLE;

-- document_index and chunk_registry are what servers from before this migration use, for index 1, without naming an index
-- (document_index with ON CONFLICT (document_id)). So they keep their keys and defaults, and become the partition of
-- index 1 of the tables that servers use from now on. The rows of all other indexes are in the default partitions.
CREATE TABLE index_documents (
    document_id TEXT NOT NULL,
    indexed_revision BIGINT,
    waiting_since TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    index_id INTEGER NOT NULL REFERENCES search_indexes(id) ON DELETE CASCADE,
    PRIMARY KEY (index_id, document_id)
) PARTITION BY LIST (index_id);
CREATE INDEX idx_index_documents_waiting ON index_documents(next_attempt_at) WHERE waiting_since IS NOT NULL;
ALTER TABLE document_index DROP CONSTRAINT document_index_index_id_fkey;
ALTER TABLE index_documents ATTACH PARTITION document_index FOR VALUES IN (1);
CREATE TABLE index_documents_other PARTITION OF index_documents DEFAULT;

ALTER TABLE chunk_registry ADD COLUMN index_id INTEGER NOT NULL DEFAULT 1;
CREATE TABLE index_chunks (LIKE chunk_registry INCLUDING DEFAULTS) PARTITION BY LIST (index_id);
ALTER TABLE index_chunks ALTER COLUMN index_id DROP DEFAULT;
ALTER TABLE index_chunks ATTACH PARTITION chunk_registry FOR VALUES IN (1);
CREATE TABLE index_chunks_other PARTITION OF index_chunks DEFAULT;
ALTER TABLE index_chunks_other
    ADD PRIMARY KEY (index_id, document_id, chunk_index),
    ADD FOREIGN KEY (index_id) REFERENCES search_indexes(id) ON DELETE CASCADE;

-- Whichever server writes or deletes a document, of whatever version: it waits in every index but the first, in the same
-- transaction. The statements of the servers do this for index 1. FOR KEY SHARE: an index that is being removed is
-- waited for, and then left out.
CREATE FUNCTION wait_in_other_indexes() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND (NEW.revision, NEW.content_hash, NEW.collection, NEW.readable_by)
        IS NOT DISTINCT FROM (OLD.revision, OLD.content_hash, OLD.collection, OLD.readable_by) THEN
        RETURN NULL;
    END IF;
    INSERT INTO index_documents AS i (index_id, document_id, waiting_since, next_attempt_at)
    SELECT id, COALESCE(NEW.document_id, OLD.document_id), now(), now() FROM search_indexes WHERE id <> 1 FOR KEY SHARE
    ON CONFLICT (index_id, document_id) DO UPDATE SET
        indexed_revision = CASE WHEN TG_OP = 'DELETE' THEN NULL ELSE i.indexed_revision END,
        waiting_since = COALESCE(i.waiting_since, now()), next_attempt_at = now(), attempts = 0, last_error = NULL;
    RETURN NULL;
END $$;
CREATE TRIGGER wait_in_other_indexes AFTER INSERT OR UPDATE OR DELETE ON document_registry
    FOR EACH ROW EXECUTE FUNCTION wait_in_other_indexes();

-- Last: no table can refer to this one any more while its deferred trigger waits
UPDATE search_indexes SET state_since = created_at;
