package edu.campus.circulation.repository;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Commits the receipt and the business write on the same database connection. */
public final class WebActionReceipts {
    public enum Result { APPLIED, REPLAYED, CONFLICT }

    private final DatabaseManager database;

    public WebActionReceipts(DatabaseManager database) {
        this.database = database;
    }

    public Result findPriorResult(String requestId, String payloadHash) {
        return database.executeWithConnection(connection -> findPriorResult(connection, requestId, payloadHash, Instant.now()));
    }

    public Result execute(String requestId, String payloadHash, Runnable action) {
        return database.inWriteTransaction(() -> database.executeWithConnection(connection -> {
            Instant now = Instant.now();
            try (var delete = connection.prepareStatement("DELETE FROM web_action_receipts WHERE expires_at <= ?")) {
                delete.setLong(1, now.getEpochSecond());
                delete.executeUpdate();
            }
            Result prior = findPriorResult(connection, requestId, payloadHash, now);
            if (prior != null) return prior;
            action.run();
            try (var insert = connection.prepareStatement("""
                    INSERT INTO web_action_receipts (request_id, payload_hash, expires_at) VALUES (?, ?, ?)
                    """)) {
                insert.setString(1, requestId);
                insert.setString(2, payloadHash);
                insert.setLong(3, now.plus(1, ChronoUnit.DAYS).getEpochSecond());
                insert.executeUpdate();
            }
            return Result.APPLIED;
        }));
    }

    private static Result findPriorResult(Connection connection, String requestId, String payloadHash, Instant now)
            throws SQLException {
        try (var lookup = connection.prepareStatement(
                "SELECT payload_hash FROM web_action_receipts WHERE request_id = ? AND expires_at > ?")) {
            lookup.setString(1, requestId);
            lookup.setLong(2, now.getEpochSecond());
            try (var prior = lookup.executeQuery()) {
                if (!prior.next()) return null;
                return payloadHash.equals(prior.getString(1)) ? Result.REPLAYED : Result.CONFLICT;
            }
        }
    }

    public void checkReadable() {
        database.executeWithConnection(connection -> {
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT request_id FROM web_action_receipts LIMIT 1")) {
                rows.next();
            }
            return null;
        });
    }
}
