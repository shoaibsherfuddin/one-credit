package onecredit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import onecredit.Notification.Payment;
import org.junit.jupiter.api.Test;

/** The acceptance scenario, with a service process that really dies. */
class CrashTest {
    @Test
    void crashAfterCommitThenRedeliveryCreditsOnce() throws Exception {
        CrashDemo.Report r = CrashDemo.run(TestDatabase.url(), Faults.Point.AFTER_COMMIT);
        assertEquals(new CrashDemo.Report(true, CrashDemo.EXIT_CODE, 1250, true, 1250), r);
    }

    @Test
    void crashBeforeCommitThenRedeliveryAlsoCreditsOnce() throws Exception {
        CrashDemo.Report r = CrashDemo.run(TestDatabase.url(), Faults.Point.BEFORE_COMMIT);
        assertEquals(new CrashDemo.Report(true, CrashDemo.EXIT_CODE, 0, false, 1250), r);
    }

    @Test
    void anAcknowledgedCreditSurvivesTheDatabaseBeingKilled() throws Exception {
        Path folder = Files.createTempDirectory(Path.of("target"), "pg-");
        LocalPostgres server = LocalPostgres.start(folder);
        try (Database db = Database.open(server.createDatabase("books"), 4)) {
            new PostgresLedger(db, Faults.NONE).handle("k1", new Payment("p1", "shop", 1250));
            server.kill();
        }
        try (LocalPostgres again = LocalPostgres.start(folder);
                Database db = Database.open(again.url("books"), 4)) {
            PostgresLedger ledger = new PostgresLedger(db, Faults.NONE);
            assertEquals(Map.of("shop", 1250L), ledger.balances());
            assertEquals(true, ledger.handle("k1", new Payment("p1", "shop", 1250)).replayed());
        }
    }

    @Test
    void anOldProcessIdThatNowBelongsToAnotherProgramIsLeftAlone() throws Exception {
        Path folder = Files.createTempDirectory(Path.of("target"), "pg-");
        LocalPostgres.start(folder).close();
        Process other = new ProcessBuilder("sleep", "60").start();
        try {
            Files.writeString(folder.resolve("postmaster.pid"), other.pid() + "\n");
            String reason = assertThrows(IOException.class, () -> LocalPostgres.start(folder)).getMessage();
            assertTrue(reason.contains("names process " + other.pid()), reason);
            assertTrue(other.isAlive());
        } finally {
            other.destroy();
        }
    }

    /** {@code one-credit serve} as its own process, with its data under the given folder. */
    private static Process serve(Path folder) throws IOException {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), "onecredit.Main", "serve", "--port", "0")
                .directory(folder.toFile()).redirectErrorStream(true).start();
    }

    @Test
    void theNextServiceReplacesADatabaseLeftBehindButNotOneInUse() throws Exception {
        Path folder = Files.createTempDirectory(Path.of("target"), "serve-");
        // Share the unpacked PostgreSQL. Unpacking it again takes most of the time.
        Path programs = Files.createDirectories(LocalPostgres.HOME.resolve("postgres")).toAbsolutePath();
        Files.createSymbolicLink(Files.createDirectory(folder.resolve(".data")).resolve("postgres"), programs);
        Process killed = serve(folder);
        assertTrue(killed.inputReader().readLine().startsWith("one-credit is listening"));
        killed.destroyForcibly().waitFor();

        Process next = serve(folder);
        try {
            String line = next.inputReader().readLine();
            assertTrue(line.startsWith("one-credit is listening"), line);

            Process second = serve(folder);
            String refusal = second.inputReader().readLine();
            assertTrue(refusal.startsWith("error: could not lock"), refusal);
            assertEquals(1, second.waitFor());
            try (var body = URI.create(line.substring(line.indexOf("http")) + "/reconciliation").toURL().openStream()) {
                assertTrue(new String(body.readAllBytes()).contains("\"problems\":[]"), "the first still works");
            }
        } finally {
            next.destroy();
            next.waitFor();
        }
    }
}
