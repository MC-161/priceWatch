-- Settings that belong to the whole system rather than one target, shared by every instance.
-- First one: checks_paused, so "Pause checks" survives a restart and applies to all instances.
CREATE TABLE app_setting (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
