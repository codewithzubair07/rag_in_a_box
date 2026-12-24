-- V13: several servers index what waits, each several documents at once (issue #175).

-- First, and in the order in which servers that are running use them, so that this cannot deadlock with their writes
LOCK TABLE document_registry IN SHARE ROW EXCLUSIVE MODE;

ALTER TABLE index_documents
    -- Whether a source's run stored what waits, so that thousands of these do not hold up a change through the API
    ADD COLUMN from_run BOOLEAN NOT NULL DEFAULT false,
    -- The next_attempt_at that a server set when it took the document. If they differ, someone changed the document since.
    -- Servers from before this migration only read and write next_attempt_at
    ADD COLUMN claimed_until TIMESTAMPTZ;

CREATE INDEX idx_index_documents_changes_first ON index_documents(from_run, next_attempt_at) WHERE waiting_since IS NOT NULL;
