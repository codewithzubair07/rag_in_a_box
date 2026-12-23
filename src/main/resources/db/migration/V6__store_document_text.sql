-- V6: store the text of each document (issue #182).

-- text_hash is the content_hash that full_text was stored for. The text is that of the indexed version
-- only while the two are equal: they differ while a write is unfinished, and after a write by a
-- server from before this migration, which does not know these columns.
-- revision is set from the sequence with each text. All are NULL for documents indexed earlier,
-- until they are next written. No defaults, so that the table is not rewritten.
CREATE SEQUENCE document_revision_seq;

ALTER TABLE document_registry
    ADD COLUMN full_text TEXT,
    ADD COLUMN text_hash TEXT,
    ADD COLUMN revision BIGINT;
