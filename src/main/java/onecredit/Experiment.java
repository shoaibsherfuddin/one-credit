package onecredit;

import java.io.PrintStream;
import java.util.List;

/** Runs the same seeded workloads through both ledgers and prints the comparison. */
final class Experiment {
    private static final int CONNECTIONS = 16;

    private Experiment() {}

    /** Returns whether the ledger matched the reference everywhere. */
    static boolean run(LocalPostgres server, int payments, PrintStream out) throws Exception {
        // Java compiles code while it runs, so the first requests of a process are slow.
        measure(server, "warmup", Workload.generate(99, Math.min(payments, 3000), 200, true), 32, 0, true);
        measure(server, "warmup_simple", Workload.generate(99, Math.min(payments, 3000), 200, false), 32, 0, false);

        Workload repeats = Workload.generate(1, payments, 200, false);
        out.printf("Payments only, one in four delivered more than once. %d payments, %d deliveries, 200 accounts.%n",
                repeats.events().size(), repeats.deliveries().size());
        header(out);
        boolean ok = true;
        for (int senders : List.of(1, 8, 32)) {
            row(out, "check, then act", senders, measure(server, "simple_" + senders, repeats, senders, 0, false));
            ok &= row(out, "one-credit", senders, measure(server, "ledger_" + senders, repeats, senders, 0, true));
        }

        Workload messy = Workload.generate(2, payments, 200, true);
        out.printf("%nEverything at once: %d events, %d deliveries, %d refunds sent before their payment, %d without one,"
                        + " %d reused keys, 2%% of replies lost.%n",
                messy.events().size(), messy.deliveries().size(), messy.refundsBeforePayment(),
                messy.expectedHeld(), messy.conflictingDeliveries());
        header(out);
        ok &= row(out, "one-credit", 32, measure(server, "messy", messy, 32, 2, true));

        Workload oneAccount = Workload.generate(3, payments, 1, false);
        out.printf("%nEvery payment to the same account.%n");
        header(out);
        ok &= row(out, "one-credit", 32, measure(server, "hot", oneAccount, 32, 0, true));
        return ok;
    }

    private static LoadRun.Result measure(LocalPostgres server, String name, Workload w, int senders, int lose,
            boolean real) throws Exception {
        try (Database db = Database.open(server.createDatabase("run_" + name), CONNECTIONS)) {
            Ledger ledger = real ? new PostgresLedger(db, Faults.NONE) : new CheckThenActLedger(db);
            LoadRun.Result r = LoadRun.over(db, ledger, w, senders, lose);
            Reconciliation books = Reconciliation.of(db);
            if (real && !(books.problems().isEmpty() && books.heldRefunds() == w.expectedHeld())) {
                throw new IllegalStateException("the books do not add up: " + books);
            }
            return r;
        }
    }

    private static void header(PrintStream out) {
        out.println("| Handler | Senders | Deliveries/s | p50 ms | p95 ms | p99 ms | Wrong accounts | Cents too many |");
        out.println("| --- | --- | --- | --- | --- | --- | --- | --- |");
    }

    private static boolean row(PrintStream out, String name, int senders, LoadRun.Result r) {
        long extra = r.wrongAccounts().stream().mapToLong(a -> a.actual() - a.expected()).sum();
        out.printf("| %s | %d | %,.0f | %.1f | %.1f | %.1f | %d | %,d |%n", name, senders, r.perSecond(),
                r.p50(), r.p95(), r.p99(), r.wrongAccounts().size(), extra);
        return r.wrongAccounts().isEmpty();
    }
}
