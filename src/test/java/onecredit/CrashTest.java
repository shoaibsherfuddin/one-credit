package onecredit;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
