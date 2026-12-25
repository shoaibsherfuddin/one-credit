package onecredit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import onecredit.Notification.Payment;
import onecredit.Notification.Refund;
import onecredit.Workload.Delivery;
import org.junit.jupiter.api.Test;

class WorkloadTest {
    @Test
    void theReferenceCountsEachEventOnceWhateverTheDeliveries() {
        Payment p = new Payment("p1", "shop", 1000);
        Refund r = new Refund("r1", "p1", 300), tooBig = new Refund("r2", "p1", 5000), orphan = new Refund("r3", "p9", 10);
        Workload w = new Workload(
                List.of(p, r, tooBig, orphan),
                List.of(new Delivery("b", r), new Delivery("a", p), new Delivery("a", p), new Delivery("d", orphan)));
        assertEquals(Map.of("shop", 700L), w.expectedBalances());
        assertEquals(1, w.expectedHeld());
    }

    @Test
    void aSeedAlwaysGivesTheSameWorkloadAndItContainsTheHardCases() {
        Workload w = Workload.generate(7, 500, 20, true);
        assertEquals(w, Workload.generate(7, 500, 20, true));
        assertTrue(w.deliveries().size() > w.events().size(), "duplicates");
        assertTrue(w.conflictingDeliveries() > 0, "reused keys");
        assertTrue(w.refundsBeforePayment() > 0, "refunds first");
        assertTrue(w.expectedHeld() > 0, "refunds without a payment");
    }

    @Test
    void aMessyWorkloadOverHttpEndsWithExactlyTheReferenceBalances() throws Exception {
        try (Database db = TestDatabase.open()) {
            Workload w = Workload.generate(1, 400, 10, true);
            LoadRun.Result r = LoadRun.over(db, new PostgresLedger(db, Faults.NONE), w, 24, 5);
            assertEquals(List.of(), r.wrongAccounts());
            assertEquals(w.expectedHeld(), Reconciliation.of(db).heldRefunds());
            assertEquals(List.of(), Reconciliation.of(db).problems());
            assertTrue(r.lostReplies() > 0 && r.conflicts() > 0);
        }
    }

    @Test
    void checkingFirstAndWritingLaterCreditsSomePaymentsTwice() throws Exception {
        try (Database db = TestDatabase.open()) {
            Workload w = Workload.generate(1, 400, 10, false);
            LoadRun.Result r = LoadRun.over(db, new CheckThenActLedger(db), w, 24, 0);
            assertTrue(r.wrongAccounts().size() > 0);
            assertTrue(r.wrongAccounts().stream().allMatch(a -> a.actual() > a.expected()));
        }
    }
}
