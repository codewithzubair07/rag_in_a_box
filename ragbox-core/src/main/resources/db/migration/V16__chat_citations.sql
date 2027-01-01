-- Keep the answer's one-based context numbers; NULL means no citations were recorded.
ALTER TABLE chat_messages ADD COLUMN IF NOT EXISTS citations JSONB;
