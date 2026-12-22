-- V5: deleting a user deletes the access tokens they created (issue #97).

-- The foreign key had no ON DELETE rule, so such a user could not be deleted. Replaced whatever it
-- is called: V1 left its name to PostgreSQL.
DO $$
DECLARE
    fk TEXT;
BEGIN
    FOR fk IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_attribute a ON a.attrelid = c.conrelid AND c.conkey = ARRAY[a.attnum]
        WHERE c.contype = 'f' AND c.conrelid = 'access_tokens'::regclass AND a.attname = 'created_by'
    LOOP
        EXECUTE format('ALTER TABLE access_tokens DROP CONSTRAINT %I', fk);
    END LOOP;
END $$;

ALTER TABLE access_tokens
    ADD CONSTRAINT access_tokens_created_by_fkey FOREIGN KEY (created_by) REFERENCES users(id) ON DELETE CASCADE;
