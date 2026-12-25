package onecredit;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/** A real PostgreSQL server, run from a folder in this project and reachable from this machine only. */
final class LocalPostgres implements AutoCloseable {
    static final Path HOME = Path.of(".data");

    private final EmbeddedPostgres server;
    private final Path data;

    private LocalPostgres(EmbeddedPostgres server, Path data) {
        this.server = server;
        this.data = data;
    }

    /** Starts on the given data folder and leaves the data there afterwards. */
    static LocalPostgres start(Path data) throws IOException {
        return start(data, false, Map.of());
    }

    /** Starts on an empty folder that is deleted on close. */
    static LocalPostgres temporary(Map<String, String> settings) throws IOException {
        Files.createDirectories(HOME);
        return start(Files.createTempDirectory(HOME, "tmp-"), true, settings);
    }

    private static LocalPostgres start(Path data, boolean deleteAfterwards, Map<String, String> settings)
            throws IOException {
        Path folder = data.toAbsolutePath();
        Files.createDirectories(folder);
        // The library is made for quick tests and does not wait for the disk by default. A ledger
        // has to, so these are switched back on. DatabaseRulesTest asks the server to confirm.
        var builder = EmbeddedPostgres.builder()
                .setDataDirectory(folder)
                .setCleanDataDirectory(deleteAfterwards)
                .setOverrideWorkingDirectory(HOME.resolve("postgres").toAbsolutePath().toFile())
                .setServerConfig("fsync", "on")
                .setServerConfig("synchronous_commit", "on")
                .setServerConfig("full_page_writes", "on")
                .setServerConfig("listen_addresses", "127.0.0.1");
        settings.forEach(builder::setServerConfig);
        return new LocalPostgres(builder.start(), folder);
    }

    /** Creates the database if it does not exist yet and returns its address. */
    String createDatabase(String name) {
        try (Connection c = server.getPostgresDatabase().getConnection();
                Statement s = c.createStatement()) {
            try (var r = s.executeQuery("SELECT 1 FROM pg_database WHERE datname = '" + name + "'")) {
                if (r.next()) return url(name);
            }
            s.execute("CREATE DATABASE " + name);
            return url(name);
        } catch (SQLException e) {
            throw new IllegalStateException("could not create database " + name, e);
        }
    }

    String url(String name) {
        return server.getJdbcUrl("postgres", name);
    }

    /** Kills every server process at once, as a power cut would, leaving the data folder as it is. */
    void kill() throws IOException {
        long pid = Long.parseLong(Files.readAllLines(data.resolve("postmaster.pid")).get(0).strip());
        ProcessHandle main = ProcessHandle.of(pid).orElseThrow();
        List<ProcessHandle> all = main.descendants().toList();
        main.destroyForcibly();
        all.forEach(ProcessHandle::destroyForcibly);
        main.onExit().join();
        all.forEach(p -> p.onExit().join());
        close();
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException | RuntimeException e) {
            // After kill() there is nothing left to stop; this only releases the folder.
        }
    }
}
