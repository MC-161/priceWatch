-- M4: per-source backoff and circuit breaker, shared by every instance. Kept in the database
-- rather than in each JVM, so one instance learning a site is down stops all of them.

ALTER TABLE target ADD COLUMN host TEXT;
UPDATE target SET host = lower(substring(url FROM '^[a-zA-Z]+://([^/:?#]+)'));
ALTER TABLE target ALTER COLUMN host SET NOT NULL;
CREATE INDEX target_host_idx ON target (host);

CREATE TABLE source (
    host                 TEXT        PRIMARY KEY,
    -- CLOSED: polling normally. OPEN: refused until open_until. HALF_OPEN: one probe in flight,
    -- and open_until is the probe's deadline, so a probe that crashed can't block the host forever.
    breaker              TEXT        NOT NULL DEFAULT 'CLOSED' CHECK (breaker IN ('CLOSED', 'OPEN', 'HALF_OPEN')),
    consecutive_failures INT         NOT NULL DEFAULT 0,
    open_until           TIMESTAMPTZ,
    next_allowed_at      TIMESTAMPTZ NOT NULL DEFAULT now(),  -- backoff: no claims for this host before then
    CHECK ((breaker = 'CLOSED') = (open_until IS NULL))
);

INSERT INTO source (host) SELECT DISTINCT host FROM target;
