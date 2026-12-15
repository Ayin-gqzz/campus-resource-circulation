package edu.campus.circulation.repository;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.Supplier;

public final class DatabaseManager {
    private final String jdbcUrl;
    private final ThreadLocal<Connection> transactionConnection = new ThreadLocal<>();

    public DatabaseManager(String jdbcUrl) {
        this.jdbcUrl = jdbcUrl;
    }

    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    private Connection openConnection() throws SQLException {
        Connection connection = DriverManager.getConnection(jdbcUrl);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA busy_timeout = 5000");
        } catch (SQLException exception) {
            connection.close();
            throw exception;
        }
        return connection;
    }

    public void initialize() {
        inWriteTransaction(() -> executeWithConnection(connection -> {
            try (Statement statement = connection.createStatement()) {
                int version;
                try (ResultSet result = statement.executeQuery("PRAGMA user_version")) {
                    version = result.next() ? result.getInt(1) : 0;
                }
                if (version < 0 || version > 10) {
                    throw new DataAccessException("Unsupported database version: " + version);
                }
                if (version == 0) {
                    executeSchema(statement, "001_initial.sql");
                }
                if (version < 2) {
                    executeSchema(statement, "002_meetup_locations.sql");
                }
                if (version < 3) {
                    executeSchema(statement, "003_exchange_negotiations.sql");
                }
                if (version < 4) {
                    executeSchema(statement, "004_notifications.sql");
                }
                if (version < 5) {
                    executeSchema(statement, "005_meetup_time.sql");
                }
                if (version < 6) {
                    executeSchema(statement, "006_inventory.sql");
                }
                // Both branches shipped a v7 schema. Only the map branch already stored building codes.
                boolean legacyMapSchema = false;
                if (version == 7) {
                    try (ResultSet columns = statement.executeQuery(
                            "SELECT 1 FROM pragma_table_info('items') WHERE name = 'building_code'")) {
                        legacyMapSchema = columns.next();
                    }
                }
                if (version < 7 || legacyMapSchema) {
                    executeSchema(statement, "007_web_action_receipts.sql");
                }
                if (version < 8) {
                    executeSchema(statement, "008_item_galleries.sql");
                }
                if (legacyMapSchema) {
                    statement.execute("PRAGMA user_version = 9");
                } else if (version < 9) {
                    executeSchema(statement, "009_item_building.sql");
                }
                if (version < 10) {
                    executeSchema(statement, "010_exchange_audit.sql");
                }
            }
            return null;
        }));
    }

    private void executeSchema(Statement statement, String filename) throws SQLException {
        for (String entry : loadSchema(filename).split(";")) {
            String sql = entry.strip();
            // The scripts also support standalone execution in the SQLite CLI.
            if (!sql.isEmpty() && !sql.equals("PRAGMA foreign_keys = ON")
                    && !sql.equals("BEGIN IMMEDIATE") && !sql.equals("COMMIT")) {
                statement.execute(sql);
            }
        }
    }

    private String loadSchema(String filename) {
        try (InputStream resource = DatabaseManager.class.getResourceAsStream("/database/" + filename)) {
            if (resource != null) {
                return new String(resource.readAllBytes(), StandardCharsets.UTF_8);
            }
            return Files.readString(Path.of("database", filename), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new DataAccessException("Cannot load database/" + filename, exception);
        }
    }

    /** Reuses an active transaction connection, or opens and closes a new connection. */
    public <T> T executeWithConnection(SqlFunction<T> work) {
        Connection active = transactionConnection.get();
        if (active != null) {
            try {
                return work.apply(active);
            } catch (SQLException exception) {
                throw SqlExceptions.translate(exception);
            }
        }
        try (Connection connection = openConnection()) {
            return work.apply(connection);
        } catch (SQLException exception) {
            throw SqlExceptions.translate(exception);
        }
    }

    public <T> T inWriteTransaction(Supplier<T> work) {
        if (transactionConnection.get() != null) {
            return work.get();
        }
        try (Connection connection = openConnection(); Statement statement = connection.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            transactionConnection.set(connection);
            try {
                T result = work.get();
                statement.execute("COMMIT");
                return result;
            } catch (RuntimeException | Error failure) {
                rollback(connection, failure);
                throw failure;
            } finally {
                transactionConnection.remove();
            }
        } catch (SQLException exception) {
            throw SqlExceptions.translate(exception);
        }
    }

    public void inWriteTransaction(Runnable work) {
        inWriteTransaction(() -> {
            work.run();
            return null;
        });
    }

    private static void rollback(Connection connection, Throwable failure) {
        try (Statement statement = connection.createStatement()) {
            statement.execute("ROLLBACK");
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }
}
