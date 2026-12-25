package onecredit;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

/** A connection pool on a database that has the schema. */
final class Database implements AutoCloseable {
    @FunctionalInterface
    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    @FunctionalInterface
    interface Column<T> {
        T read(ResultSet r) throws SQLException;
    }

    private final HikariDataSource pool;

    private Database(HikariDataSource pool) {
        this.pool = pool;
    }

    static Database open(String url, int connections) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setMaximumPoolSize(connections);
        config.setAutoCommit(false);
        config.setConnectionTimeout(5_000);
        // A delivery stuck behind another one gives up, and the sender is told to try again.
        config.addDataSourceProperty("options", "-c lock_timeout=5000 -c statement_timeout=10000");
        Database db = new Database(new HikariDataSource(config));
        try {
            db.createSchema();
        } catch (SQLException | RuntimeException e) {
            db.close();
            throw new IllegalStateException("could not prepare the database: " + e.getMessage(), e);
        }
        return db;
    }

    private void createSchema() throws SQLException {
        transaction(c -> {
            try (Statement s = c.createStatement()) {
                s.execute("SELECT pg_advisory_xact_lock(1)"); // Two services may start at once.
                try (ResultSet r = s.executeQuery("SELECT to_regclass('notification') IS NULL")) {
                    r.next();
                    if (!r.getBoolean(1)) return null;
                }
                s.execute(schema());
            }
            return null;
        });
    }

    private static String schema() {
        try (var in = Database.class.getResourceAsStream("schema.sql")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A connection with autocommit off. The caller commits. */
    Connection connect() throws SQLException {
        return pool.getConnection();
    }

    /** Commits if the work returns and rolls back if it throws. */
    <T> T transaction(Work<T> work) throws SQLException {
        try (Connection c = connect()) {
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    c.rollback();
                } catch (SQLException also) {
                    e.addSuppressed(also);
                }
                throw e;
            }
        }
    }

    /** Rows by the text in their first column. */
    <T> Map<String, T> query(String sql, Column<T> value, Object... parameters) throws SQLException {
        return transaction(c -> {
            Map<String, T> rows = new LinkedHashMap<>();
            try (PreparedStatement s = prepare(c, sql, parameters);
                    ResultSet r = s.executeQuery()) {
                while (r.next()) rows.put(r.getString(1), value.read(r));
            }
            return rows;
        });
    }

    String setting(String name) throws SQLException {
        return query("SELECT name, setting FROM pg_settings WHERE name = ?", r -> r.getString(2), name).get(name);
    }

    static PreparedStatement prepare(Connection c, String sql, Object... values) throws SQLException {
        PreparedStatement s = c.prepareStatement(sql);
        for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
        return s;
    }

    @Override
    public void close() {
        pool.close();
    }
}
