-- V7: which stored revision of each document is indexed, and what is still to be done (issue #182).

-- Written with the document, in one transaction. waiting_since is set while the vectors and chunks are not those
-- of document_registry.revision, and also while a deleted document still has some: then it has no registry entry.
-- A document without a row here was last written by an earlier version.
-- A table of its own, as each index will need its own such rows.
CREATE TABLE IF NOT EXISTS document_index (
    document_id TEXT PRIMARY KEY,
    indexed_revision BIGINT,
    waiting_since TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT
);

CREATE INDEX IF NOT EXISTS idx_document_index_waiting ON document_index(next_attempt_at) WHERE waiting_since IS NOT NULL;
