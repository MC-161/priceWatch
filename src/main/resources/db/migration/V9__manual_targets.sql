-- Some shops refuse every automated request (Argos, Currys). Those products can still be tracked:
-- the person types the price and everything after that (history, threshold, alerts) is the same.
-- A manual target has no job row, so nothing ever fetches its page. interval_seconds becomes how
-- often to remind the person to look.
ALTER TABLE target ADD COLUMN manual BOOLEAN NOT NULL DEFAULT false;
