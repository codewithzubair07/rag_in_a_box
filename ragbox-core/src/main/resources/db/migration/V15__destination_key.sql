-- The key that the servers of one database share to name an embedding destination without revealing its address
CREATE TABLE IF NOT EXISTS destination_key (
  only_row BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (only_row),
  key TEXT NOT NULL
);

INSERT INTO destination_key (key) VALUES (gen_random_uuid()::text || gen_random_uuid()::text) ON CONFLICT DO NOTHING;
