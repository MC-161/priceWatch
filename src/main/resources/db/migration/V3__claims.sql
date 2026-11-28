-- M2: concurrent claiming. A claim is a lease, not a lock: no transaction stays open while
-- the page is fetched, so ownership during the fetch is recorded in the row instead.

ALTER TABLE job
    ADD COLUMN claimed_by       TEXT,          -- which instance holds it; for people reading logs, not for fencing
    ADD COLUMN claim_token      UUID,          -- one value per attempt; complete() must present it
    ADD COLUMN lease_expires_at TIMESTAMPTZ;   -- after this, anyone may claim it again

-- Either all three are set (claimed) or none are (free).
ALTER TABLE job ADD CONSTRAINT claim_all_or_nothing CHECK (
    (claimed_by IS NULL AND claim_token IS NULL AND lease_expires_at IS NULL)
    OR (claimed_by IS NOT NULL AND claim_token IS NOT NULL AND lease_expires_at IS NOT NULL));
