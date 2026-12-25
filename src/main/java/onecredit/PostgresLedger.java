package onecredit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import onecredit.Notification.Payment;
import onecredit.Notification.Refund;
import onecredit.Outcome.Status;

/**
 * Applies each notification in one transaction: claim the key, move the money, store the answer.
 *
 * <p>Locks are always taken in the same order (key, payment, refund, account), so two deliveries
 * can wait for each other but cannot deadlock.
 */
final class PostgresLedger implements Ledger {
    /** The other side of every movement. The colon keeps it apart from merchant accounts. */
    static final String CLEARING = ":clearing";

    private final Database db;
    private final Faults faults;

    PostgresLedger(Database db, Faults faults) {
        this.db = db;
        this.faults = faults;
    }

    @Override
    public Outcome handle(String key, Notification n) throws SQLException {
        Outcome outcome = db.transaction(c -> {
            Outcome o = claim(c, key, n) ? store(c, key, apply(c, key, n)) : answerAgain(c, key, n);
            faults.at(Faults.Point.BEFORE_COMMIT, key);
            return o;
        });
        faults.at(Faults.Point.AFTER_COMMIT, key);
        return outcome;
    }

    /**
     * Takes the key if it is new. If another transaction holds the same key, this waits: when the
     * other one commits the key is taken, and when it rolls back the key is ours.
     */
    private static boolean claim(Connection c, String key, Notification n) throws SQLException {
        return update(c, "INSERT INTO notification (key, content) VALUES (?, ?) ON CONFLICT DO NOTHING",
                key, n.content()) == 1;
    }

    private static Outcome store(Connection c, String key, Outcome o) throws SQLException {
        update(c, "UPDATE notification SET status = ?, detail = ? WHERE key = ?", o.status().text(), o.detail(), key);
        return o;
    }

    private static Outcome answerAgain(Connection c, String key, Notification n) throws SQLException {
        String known, status, detail;
        try (PreparedStatement s = prepare(c, "SELECT content, status, detail FROM notification WHERE key = ?", key);
                ResultSet r = s.executeQuery()) {
            r.next();
            known = r.getString(1);
            status = r.getString(2);
            detail = r.getString(3);
        }
        if (!known.equals(n.content())) return conflict(c, key, known, n);
        return new Outcome(Status.of(status), detail, true);
    }

    private static Outcome conflict(Connection c, String key, String known, Notification n) throws SQLException {
        update(c, "INSERT INTO conflict (key, known, received) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                key, known, n.content());
        return Outcome.first(Status.CONFLICT, "already recorded as: " + known);
    }

    private static Outcome apply(Connection c, String key, Notification n) throws SQLException {
        return switch (n) {
            case Payment p -> applyPayment(c, key, p);
            case Refund r -> applyRefund(c, key, r);
        };
    }

    private static Outcome applyPayment(Connection c, String key, Payment p) throws SQLException {
        Payment known = lockPayment(c, p.payment());
        if (known != null) {
            return known.equals(p)
                    ? Outcome.first(Status.DUPLICATE, "payment already recorded")
                    : conflict(c, key, known.content(), p);
        }
        update(c, "UPDATE payment SET account = ?, amount = ? WHERE id = ?", p.account(), p.cents(), p.payment());
        post(c, "payment", p.payment(), p.account(), p.cents());
        Map<String, Long> held = new LinkedHashMap<>();
        try (PreparedStatement s = prepare(c,
                        "SELECT id, amount FROM refund WHERE payment = ? AND state = 'held' ORDER BY seq", p.payment());
                ResultSet r = s.executeQuery()) {
            while (r.next()) held.put(r.getString(1), r.getLong(2));
        }
        for (var refund : held.entrySet()) settle(c, new Refund(refund.getKey(), p.payment(), refund.getValue()), p);
        return Outcome.first(Status.APPLIED, "credited " + p.cents());
    }

    private static Outcome applyRefund(Connection c, String key, Refund r) throws SQLException {
        Payment payment = lockPayment(c, r.payment());
        int added = update(c,
                "INSERT INTO refund (id, payment, amount, state) VALUES (?, ?, ?, 'held') ON CONFLICT DO NOTHING",
                r.refund(), r.payment(), r.cents());
        if (added == 0) {
            Refund known = knownRefund(c, r.refund());
            return known.equals(r)
                    ? Outcome.first(Status.DUPLICATE, "refund already recorded")
                    : conflict(c, key, known.content(), r);
        }
        return payment == null
                ? Outcome.first(Status.HELD, "waiting for payment " + r.payment())
                : settle(c, r, payment);
    }

    /** Locks the payment's row, creating it if needed. Null means the payment has not arrived. */
    private static Payment lockPayment(Connection c, String id) throws SQLException {
        update(c, "INSERT INTO payment (id) VALUES (?) ON CONFLICT DO NOTHING", id);
        try (PreparedStatement s = prepare(c, "SELECT account, amount FROM payment WHERE id = ? FOR UPDATE", id);
                ResultSet r = s.executeQuery()) {
            r.next();
            String account = r.getString(1);
            return account == null ? null : new Payment(id, account, r.getLong(2));
        }
    }

    private static Refund knownRefund(Connection c, String id) throws SQLException {
        try (PreparedStatement s = prepare(c, "SELECT payment, amount FROM refund WHERE id = ?", id);
                ResultSet r = s.executeQuery()) {
            r.next();
            return new Refund(id, r.getString(1), r.getLong(2));
        }
    }

    /** Posts a held refund, or rejects it if the payment has too little left. */
    private static Outcome settle(Connection c, Refund refund, Payment payment) throws SQLException {
        long left;
        try (PreparedStatement s = prepare(c,
                        "SELECT coalesce(sum(amount), 0) FROM refund WHERE payment = ? AND state = 'posted'",
                        payment.payment());
                ResultSet r = s.executeQuery()) {
            r.next();
            left = payment.cents() - r.getLong(1);
        }
        boolean fits = refund.cents() <= left;
        update(c, "UPDATE refund SET state = ? WHERE id = ?", fits ? "posted" : "rejected", refund.refund());
        if (!fits) return Outcome.first(Status.REJECTED, "only " + left + " left to refund");
        post(c, "refund", refund.refund(), payment.account(), -refund.cents());
        return Outcome.first(Status.APPLIED, "refunded " + refund.cents());
    }

    /** Writes one balanced journal and moves the account's balance with it. */
    private static void post(Connection c, String kind, String source, String account, long cents)
            throws SQLException {
        update(c, """
                WITH j AS (INSERT INTO journal (kind, source) VALUES (?, ?) RETURNING id)
                INSERT INTO posting (journal, account, amount)
                SELECT j.id, side.account, side.amount FROM j, (VALUES (?, ?), (?, ?)) AS side (account, amount)
                """, kind, source, account, cents, CLEARING, -cents);
        // The clearing side has no stored balance: one row that every payment updates would make
        // them all wait in line. Its balance is the sum of its postings.
        update(c, """
                INSERT INTO account (id, balance) VALUES (?, ?)
                ON CONFLICT (id) DO UPDATE SET balance = account.balance + excluded.balance
                """, account, cents);
    }

    @Override
    public Map<String, Long> balances() throws SQLException {
        return db.query("SELECT id, balance FROM account ORDER BY id", r -> r.getLong(2));
    }

    /** The state of every refund for one payment. */
    Map<String, String> refunds(String payment) throws SQLException {
        return db.query("SELECT id, state FROM refund WHERE payment = ? ORDER BY seq", r -> r.getString(2), payment);
    }

    private static PreparedStatement prepare(Connection c, String sql, Object... values) throws SQLException {
        return Database.prepare(c, sql, values);
    }

    private static int update(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement s = prepare(c, sql, values)) {
            return s.executeUpdate();
        }
    }
}
