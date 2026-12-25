package onecredit;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Checks the books against themselves, in one consistent snapshot.
 *
 * @param rejectedAfterHold refunds whose sender was told "held" and that turned out too large for their payment
 */
record Reconciliation(
        List<String> problems, long journals, long heldRefunds, long rejectedAfterHold, long conflicts) {
    private static final List<String> CHECKS = List.of(
            """
            SELECT 'journal ' || journal || ' adds up to ' || sum(amount) FROM posting
            GROUP BY journal HAVING sum(amount) <> 0
            """,
            """
            SELECT coalesce(a.id, p.account) || ': balance ' || coalesce(a.balance, 0)
                   || ', postings ' || coalesce(p.total, 0)
            FROM account a FULL JOIN (
                SELECT account, sum(amount) AS total FROM posting WHERE account <> ':clearing' GROUP BY account
            ) p ON p.account = a.id
            WHERE coalesce(a.balance, 0) <> coalesce(p.total, 0) ORDER BY 1
            """,
            """
            SELECT kind || ' ' || id || ' and its journal disagree' FROM (
                SELECT 'payment' AS kind, id, account, amount FROM payment WHERE account IS NOT NULL
                UNION ALL
                SELECT 'refund', r.id, p.account, -r.amount FROM refund r JOIN payment p ON p.id = r.payment
                WHERE r.state = 'posted'
            ) known
            FULL JOIN (
                SELECT j.kind, j.source AS id, p.account, p.amount FROM journal j
                JOIN posting p ON p.journal = j.id AND p.account <> ':clearing'
            ) posted USING (kind, id, account, amount)
            WHERE known.id IS NULL OR posted.id IS NULL
            """);

    /** The stored answer still says "held", because answers never change. The text is {@link Notification#content}. */
    private static final String REJECTED_AFTER_HOLD = """
            refund r JOIN notification n ON n.content = 'refund ' || r.id || ' for ' || r.payment || ' of ' || r.amount
            WHERE r.state = 'rejected' AND n.status = 'held'
            """;

    static Reconciliation of(Database db) throws SQLException {
        return db.transaction(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            List<String> problems = new ArrayList<>();
            try (Statement s = c.createStatement()) {
                for (String check : CHECKS) {
                    try (ResultSet r = s.executeQuery(check)) {
                        while (r.next()) problems.add(r.getString(1));
                    }
                }
                return new Reconciliation(
                        List.copyOf(problems),
                        count(s, "journal"),
                        count(s, "refund WHERE state = 'held'"),
                        count(s, REJECTED_AFTER_HOLD),
                        count(s, "conflict"));
            }
        });
    }

    private static long count(Statement s, String what) throws SQLException {
        try (ResultSet r = s.executeQuery("SELECT count(*) FROM " + what)) {
            r.next();
            return r.getLong(1);
        }
    }
}
