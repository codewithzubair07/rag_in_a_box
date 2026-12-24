-- V12: session ids are stored as hashes (hex SHA-256, 64 characters, as PgSessionRegistry computes it).
-- The browsers keep their ids, so everyone stays signed in.
UPDATE oauth_sessions SET session_id = encode(sha256(convert_to(session_id, 'UTF8')), 'hex');
