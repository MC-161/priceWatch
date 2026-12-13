-- UI: a name people recognise in the list, instead of a URL. Optional: the UI falls back to the host.
ALTER TABLE target ADD COLUMN name TEXT CHECK (name IS NULL OR length(name) BETWEEN 1 AND 120);

-- The watchlist shows each target's latest good price. Without this, finding it walks back
-- through every failed poll first: the LIMIT trap from V1's index, for a target that's been failing.
CREATE INDEX poll_ok_idx ON poll (target_id, polled_at DESC) WHERE status = 'OK';
