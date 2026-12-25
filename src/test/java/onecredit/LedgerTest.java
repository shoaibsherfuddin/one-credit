package onecredit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import onecredit.Notification.Payment;
import onecredit.Notification.Refund;
import onecredit.Outcome.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LedgerTest {
    private Database db;
    private PostgresLedger ledger;

    @BeforeEach
    void open() {
        db = TestDatabase.open();
        ledger = new PostgresLedger(db, Faults.NONE);
    }

    @AfterEach
    void booksAreInOrder() throws SQLException {
        assertEquals(List.of(), Reconciliation.of(db).problems());
        db.close();
    }

    private Outcome send(String key, Notification n) throws SQLException {
        return ledger.handle(key, n);
    }

    private long balance(String account) throws SQLException {
        return ledger.balances().getOrDefault(account, 0L);
    }

    /** Runs all tasks at the same moment. */
    private static <T> List<T> together(List<Callable<T>> tasks) throws Exception {
        CyclicBarrier start = new CyclicBarrier(tasks.size());
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> running = new ArrayList<>();
            for (Callable<T> task : tasks) {
                running.add(threads.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> f : running) results.add(f.get());
            return results;
        }
    }

    @Test
    void aPaymentIsCreditedOnceHoweverOftenItIsDelivered() throws SQLException {
        Payment p = new Payment("p1", "shop", 1250);
        assertEquals(new Outcome(Status.APPLIED, "credited 1250", false), send("k1", p));
        assertEquals(new Outcome(Status.APPLIED, "credited 1250", true), send("k1", p));
        assertEquals(1250, balance("shop"));
    }

    @Test
    void theSamePaymentUnderANewKeyIsRecognised() throws SQLException {
        send("k1", new Payment("p1", "shop", 1250));
        assertEquals(Status.DUPLICATE, send("k2", new Payment("p1", "shop", 1250)).status());
        assertEquals(1250, balance("shop"));
    }

    @Test
    void aKnownKeyWithDifferentDataChangesNothingAndIsKeptForReview() throws SQLException {
        send("k1", new Payment("p1", "shop", 1250));
        assertEquals(Status.CONFLICT, send("k1", new Payment("p1", "shop", 9999)).status());
        assertEquals(Status.CONFLICT, send("k1", new Payment("p1", "shop", 9999)).status());
        assertEquals(Status.CONFLICT, send("k1", new Payment("p2", "shop", 1250)).status());
        assertEquals(1250, balance("shop"));
        assertEquals(2, Reconciliation.of(db).conflicts(), "one row for each different content");
        assertTrue(send("k1", new Payment("p1", "shop", 1250)).replayed(), "the original still replays");
    }

    @Test
    void aKnownPaymentWithDifferentDataUnderANewKeyIsAlsoAConflict() throws SQLException {
        send("k1", new Payment("p1", "shop", 1250));
        assertEquals(Status.CONFLICT, send("k2", new Payment("p1", "other", 1250)).status());
        assertEquals(Map.of("shop", 1250L), ledger.balances());
        assertEquals(1, Reconciliation.of(db).conflicts());
    }

    @Test
    void aRefundThatArrivesFirstWaitsForItsPayment() throws SQLException {
        assertEquals(Status.HELD, send("k1", new Refund("r1", "p1", 500)).status());
        assertEquals(Map.of(), ledger.balances());
        assertEquals(1, Reconciliation.of(db).heldRefunds());
        send("k2", new Payment("p1", "shop", 1250));
        assertEquals(750, balance("shop"));
        assertEquals(0, Reconciliation.of(db).heldRefunds());
        send("k1", new Refund("r1", "p1", 500));
        assertEquals(750, balance("shop"));
    }

    @Test
    void refundsCannotExceedThePayment() throws SQLException {
        send("k1", new Payment("p1", "shop", 1000));
        assertEquals(Status.APPLIED, send("k2", new Refund("r1", "p1", 600)).status());
        assertEquals(Status.REJECTED, send("k3", new Refund("r2", "p1", 401)).status());
        assertEquals(Status.APPLIED, send("k4", new Refund("r3", "p1", 400)).status());
        assertEquals(0, balance("shop"));
    }

    @Test
    void heldRefundsAreSettledInTheOrderTheyArrived() throws SQLException {
        send("k1", new Refund("r1", "p1", 700));
        send("k2", new Refund("r2", "p1", 700));
        send("k3", new Payment("p1", "shop", 1000));
        assertEquals(300, balance("shop"));
        assertEquals(Map.of("r1", "posted", "r2", "rejected"), ledger.refunds("p1"));
    }

    @Test
    void aRefundIdUsedForAnotherPaymentIsAConflict() throws SQLException {
        send("k1", new Payment("p1", "shop", 1000));
        send("k2", new Payment("p2", "shop", 1000));
        send("k3", new Refund("r1", "p1", 100));
        assertEquals(Status.CONFLICT, send("k4", new Refund("r1", "p2", 100)).status());
        assertEquals(1900, balance("shop"));
    }

    @Test
    void simultaneousDuplicatesCreditOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            Payment p = new Payment("p" + round, "shop" + round, 100);
            String key = "k" + round;
            List<Callable<Outcome>> copies = new ArrayList<>();
            for (int i = 0; i < 24; i++) copies.add(() -> send(key, p));
            List<Outcome> results = together(copies);
            assertEquals(1, results.stream().filter(o -> !o.replayed()).count());
            assertTrue(results.stream().allMatch(o -> o.status() == Status.APPLIED));
            assertEquals(100, balance("shop" + round));
        }
    }

    @Test
    void aRefundRacingItsPaymentIsNeverLost() throws Exception {
        for (int round = 0; round < 60; round++) {
            String p = "p" + round, r = "r" + round;
            together(List.of(
                    () -> send("kp" + p, new Payment(p, "shop", 100)),
                    () -> send("kr" + p, new Refund(r, p, 100))));
        }
        assertEquals(0, balance("shop"));
        assertEquals(0, Reconciliation.of(db).heldRefunds());
    }

    @Test
    void racingRefundsCannotOverdrawThePayment() throws Exception {
        send("k", new Payment("p1", "shop", 1000));
        List<Callable<Outcome>> refunds = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Refund r = new Refund("r" + i, "p1", 300);
            refunds.add(() -> send("k" + r.refund(), r));
        }
        assertEquals(3, together(refunds).stream().filter(o -> o.status() == Status.APPLIED).count());
        assertEquals(100, balance("shop"));
    }

    @Test
    void aFailureBeforeCommitLeavesNothingBehindAndTheKeyCanBeRetried() throws SQLException {
        Payment p = new Payment("p1", "shop", 1250);
        PostgresLedger failing = new PostgresLedger(db, (point, key) -> {
            if (point == Faults.Point.BEFORE_COMMIT) throw new IllegalStateException("power cut");
        });
        assertThrows(IllegalStateException.class, () -> failing.handle("k1", p));
        assertEquals(Map.of(), ledger.balances());
        assertFalse(send("k1", p).replayed());
        assertEquals(1250, balance("shop"));
    }
}
