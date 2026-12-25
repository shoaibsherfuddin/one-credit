package onecredit;

import static java.lang.ProcessBuilder.Redirect.DISCARD;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.nio.channels.FileChannel;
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
        // The library is made for quick tests and can lose commits by default. A ledger must not,
        // so these are switched back on. DatabaseRulesTest asks the server to confirm.
        var builder = EmbeddedPostgres.builder()
                .setDataDirectory(folder)
                .setCleanDataDirectory(deleteAfterwards)
                .setOverrideWorkingDirectory(HOME.resolve("postgres").toAbsolutePath().toFile())
                .setServerConfig("fsync", "on")
                .setServerConfig("synchronous_commit", "on")
                .setServerConfig("full_page_writes", "on")
                .setServerConfig("listen_addresses", "127.0.0.1");
        settings.forEach(builder::setServerConfig);
        stopLeftover(folder);
        return new LocalPostgres(builder.start(), folder);
    }

    /**
     * Stops a server that outlived its service, for example after {@code kill -9}. The library locks
     * the folder while a service is using it, so getting that lock means that nobody is. The process
     * must also really be a PostgreSQL on this folder, because an old process ID can be reused.
     */
    private static void stopLeftover(Path folder) throws IOException {
        Path pidFile = folder.resolve("postmaster.pid");
        if (!Files.exists(pidFile)) return;
        try (var file = FileChannel.open(folder.resolve("epg-lock"), CREATE, WRITE); var lock = file.tryLock()) {
            if (lock == null) return; // In use. The library refuses to start.
            long pid = Long.parseLong(Files.readAllLines(pidFile).get(0).strip());
            var process = ProcessHandle.of(pid).map(ProcessHandle::info);
            Path program = process.flatMap(ProcessHandle.Info::command).map(Path::of).orElse(null);
            if (program == null) return; // Gone, or it belongs to another user. PostgreSQL starts anyway.
            List<String> arguments = List.of(process.flatMap(ProcessHandle.Info::arguments).orElse(new String[0]));
            if (!program.endsWith("postgres") || !arguments.contains(folder.toString())) {
                throw new IOException(pidFile + " names process " + pid + ", which does not look like a PostgreSQL"
                        + " on this folder. If it is not one, delete that file and run this again");
            }
            Process stop = new ProcessBuilder(program.resolveSibling("pg_ctl").toString(),
                    "stop", "-D", folder.toString(), "-m", "fast", "-w")
                    .redirectErrorStream(true).redirectOutput(DISCARD).start();
            if (stop.onExit().join().exitValue() != 0) {
                throw new IOException("a PostgreSQL left over from an earlier run did not stop."
                        + " Stop process " + pid + " and run this again");
            }
        }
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
