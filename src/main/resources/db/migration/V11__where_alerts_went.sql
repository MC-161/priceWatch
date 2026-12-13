-- Where a sent alert went: 'phone', 'computer', 'computer+phone', or 'log' when nothing is set up and
-- it was only written down. NULL for alerts sent before this column existed.
ALTER TABLE outbox ADD COLUMN sent_to TEXT;
