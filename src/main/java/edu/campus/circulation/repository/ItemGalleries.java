package edu.campus.circulation.repository;

import com.google.gson.JsonParser;
import com.google.gson.JsonArray;
import java.util.UUID;

public final class ItemGalleries {
    private final DatabaseManager database;

    public ItemGalleries(DatabaseManager database) { this.database = database; }

    public JsonArray read(long id) {
        return database.executeWithConnection(connection -> {
            try (var query = connection.prepareStatement("SELECT photos FROM item_galleries WHERE item_id=?")) {
                query.setLong(1, id);
                try (var rows = query.executeQuery()) {
                    return rows.next() ? JsonParser.parseString(rows.getString(1)).getAsJsonArray() : new JsonArray();
                }
            }
        });
    }

    public void save(long id, JsonArray photos) {
        database.executeWithConnection(connection -> {
            try (var query = connection.prepareStatement(
                    "INSERT OR REPLACE INTO item_galleries(item_id,revision,photos) VALUES (?,?,?)")) {
                query.setLong(1, id);
                query.setString(2, UUID.randomUUID().toString());
                query.setString(3, photos.toString());
                query.executeUpdate();
            }
            return null;
        });
    }
}
