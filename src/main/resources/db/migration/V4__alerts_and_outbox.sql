-- M3: exactly-once alerting. The decision to alert commits in the same transaction as the poll
-- that caused it, as a row in the outbox. Sending happens later, from the outbox, with retries.

-- Hysteresis state per target. ARMED: the next price at or below the threshold fires.
-- FIRED: nothing fires until the price rises past the re-arm band.
CREATE TABLE alert_state (
    target_id   BIGINT PRIMARY KEY REFERENCES target (id) ON DELETE CASCADE,
    state       TEXT   NOT NULL DEFAULT 'ARMED' CHECK (state IN ('ARMED', 'FIRED')),
    crossing_no BIGINT NOT NULL DEFAULT 0      -- goes up by one each time it fires
);

INSERT INTO alert_state (target_id) SELECT id FROM target;

CREATE TABLE outbox (
    id              UUID        PRIMARY KEY DEFAULT gen_random_uuid(),  -- also the ntfy sequence id
    target_id       BIGINT      NOT NULL REFERENCES target (id) ON DELETE CASCADE,
    crossing_no     BIGINT      NOT NULL,
    payload         JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),  -- doubles as the dispatcher's lease
    attempts        INT         NOT NULL DEFAULT 0,
    last_error      TEXT,
    sent_at         TIMESTAMPTZ,
    failed_at       TIMESTAMPTZ,                          -- gave up after max attempts; needs a person
    -- The database refuses two alerts for one crossing, even if the Java is wrong.
    UNIQUE (target_id, crossing_no),
    CHECK (sent_at IS NULL OR failed_at IS NULL)
);

-- The dispatcher's query only ever looks at pending rows, which stay few.
CREATE INDEX outbox_pending_idx ON outbox (next_attempt_at) WHERE sent_at IS NULL AND failed_at IS NULL;
