CREATE TABLE item_galleries (
    item_id INTEGER PRIMARY KEY REFERENCES items(id) ON DELETE CASCADE,
    revision TEXT NOT NULL,
    photos TEXT NOT NULL
) STRICT;
PRAGMA user_version = 8;
