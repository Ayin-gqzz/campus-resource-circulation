BEGIN IMMEDIATE;
CREATE TABLE exchange_audit_log (
    id INTEGER PRIMARY KEY,
    exchange_id INTEGER NOT NULL REFERENCES exchanges(id),
    actor_id INTEGER REFERENCES users(id),
    action TEXT NOT NULL CHECK (action IN ('IMPORTED', 'REQUEST', 'ACCEPT', 'REJECT', 'AUTO_REJECT',
        'WITHDRAW', 'CANCEL', 'COMPLETE')),
    previous_status TEXT,
    current_status TEXT NOT NULL,
    quantity INTEGER NOT NULL,
    unit_price_cents INTEGER,
    occurred_at TEXT NOT NULL
) STRICT;
CREATE INDEX exchange_audit_by_exchange ON exchange_audit_log(exchange_id, id);
INSERT INTO exchange_audit_log
    (exchange_id, actor_id, action, previous_status, current_status, quantity, unit_price_cents, occurred_at)
SELECT e.id, NULL, 'IMPORTED', NULL, e.status, e.quantity, t.price_cents,
       strftime('%Y-%m-%dT%H:%M:%fZ', 'now')
FROM exchanges e LEFT JOIN exchange_terms t ON t.exchange_id = e.id;
PRAGMA user_version = 10;
COMMIT;
