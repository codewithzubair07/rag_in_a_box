-- V11: when each ingestion source runs next, and what was asked of it (issue #174). One row for each source.
CREATE TABLE IF NOT EXISTS ingestion_schedules (
    source TEXT PRIMARY KEY,
    -- From the configuration of the server that started last
    configured_schedule TEXT NOT NULL DEFAULT 'off',
    configured_time_zone TEXT NOT NULL DEFAULT 'UTC',
    -- Set through the API; it applies instead of the configured one. NULL: not set
    changed_schedule TEXT,
    changed_time_zone TEXT,
    paused BOOLEAN NOT NULL DEFAULT false,
    -- The last due time, or when the source was first seen: what intervals are counted from
    counted_from TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- NULL: none, as the source is paused or has no schedule
    next_due_at TIMESTAMPTZ,
    -- The trigger of a run that has to begin, on whichever server can. The run that begins clears it
    waiting TEXT
);

-- The server that runs it stops it
ALTER TABLE ingestion_runs ADD COLUMN IF NOT EXISTS cancel_requested BOOLEAN NOT NULL DEFAULT false;
