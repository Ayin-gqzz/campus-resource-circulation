BEGIN IMMEDIATE;
CREATE TABLE web_action_receipts (
    request_id TEXT PRIMARY KEY NOT NULL CHECK (length(request_id) = 32),
    payload_hash TEXT NOT NULL CHECK (length(payload_hash) = 64),
    expires_at INTEGER NOT NULL
);
CREATE INDEX web_action_receipts_expiration ON web_action_receipts (expires_at);
PRAGMA user_version = 7;
COMMIT;
