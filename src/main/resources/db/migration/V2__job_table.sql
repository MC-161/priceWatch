-- M1: one job row per target. The row, not process memory, is the schedule,
-- so it survives restarts and every instance sees the same state.

CREATE TABLE job (
    target_id    BIGINT      PRIMARY KEY REFERENCES target (id) ON DELETE CASCADE,
    next_due_at  TIMESTAMPTZ NOT NULL DEFAULT now()   -- stored, so "what's due?" is one range scan
);

CREATE INDEX job_due_idx ON job (next_due_at);

-- Targets created before this migration need a job too, or they never poll.
INSERT INTO job (target_id) SELECT id FROM target;
