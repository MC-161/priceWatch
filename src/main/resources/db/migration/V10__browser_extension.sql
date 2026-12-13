-- Browsers whose Price Watch extension has been connected with a one-time code. Only a hash of each
-- browser's key is kept, so reading the database doesn't give anyone a working key.
CREATE TABLE extension_link (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    token_hash   TEXT        NOT NULL UNIQUE,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at TIMESTAMPTZ
);
