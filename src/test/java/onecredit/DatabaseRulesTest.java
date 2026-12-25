package onecredit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import onecredit.Notification.Payment;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** What PostgreSQL refuses even if the Java code were wrong. */
class DatabaseRulesTest {
    private static Database db;

    @BeforeAll
    static void open() throws SQLException {
        db = TestDatabase.open();
        new PostgresLedger(db, Faults.NONE).handle("k1", new Payment("p1", "shop", 100));
    }

    @AfterAll
    static void close() {
        db.close();
    }

    private static void run(String... statements) throws SQLException {
        try (Connection c = db.connect()) {
            try (var s = c.createStatement()) {
                for (String sql : statements) s.execute(sql);
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "WITH j AS (INSERT INTO journal (kind, source) VALUES ('payment', 'p1') RETURNING id)"
                + " INSERT INTO posting SELECT id, side.* FROM j, (VALUES ('shop', 100), (':clearing', -100)) side",
        "INSERT INTO journal (kind, source) VALUES ('payment', 'no postings')",
        "WITH j AS (INSERT INTO journal (kind, source) VALUES ('payment', 'x') RETURNING id)"
                + " INSERT INTO posting SELECT id, 'shop', 100 FROM j",
        "INSERT INTO posting SELECT id, 'thief', 999999 FROM journal WHERE source = 'p1'",
        "WITH j AS (INSERT INTO journal (kind, source) VALUES ('payment', 'x') RETURNING id)"
                + " INSERT INTO posting SELECT id, side.* FROM j, (VALUES ('a', 100), (':clearing', -100)) side;"
                + " SET CONSTRAINTS ALL IMMEDIATE; SET CONSTRAINTS ALL DEFERRED;"
                + " INSERT INTO posting SELECT id, 'thief', 999999 FROM journal WHERE source = 'x'",
        "UPDATE posting SET amount = 1",
        "DELETE FROM posting",
        "TRUNCATE journal CASCADE",
        "INSERT INTO refund (id, payment, amount, state) VALUES ('r', 'p1', -5, 'posted')"
    })
    void badWritesAreRefused(String sql) {
        assertThrows(SQLException.class, () -> run(sql));
    }

    @Test
    void aCompleteNewJournalIsAccepted() {
        assertDoesNotThrow(() -> run("""
                WITH j AS (INSERT INTO journal (kind, source) VALUES ('payment', 'p2') RETURNING id)
                INSERT INTO posting SELECT id, side.* FROM j, (VALUES ('a', 100), (':clearing', -100)) side
                """, "INSERT INTO payment VALUES ('p2', 'a', 100)", "INSERT INTO account VALUES ('a', 100)"));
    }

    @Test
    void reconciliationNoticesABalanceThatWasEditedByHand() throws SQLException {
        run("UPDATE account SET balance = balance + 7 WHERE id = 'shop'");
        assertEquals(List.of("shop: balance 107, postings 100"), Reconciliation.of(db).problems());
        run("UPDATE account SET balance = balance - 7 WHERE id = 'shop'");
        assertEquals(List.of(), Reconciliation.of(db).problems());
    }

    @Test
    void theServerReallyWaitsForItsLog() throws SQLException {
        for (String setting : List.of("fsync", "synchronous_commit", "full_page_writes")) {
            assertEquals("on", db.setting(setting), setting);
        }
    }
}
