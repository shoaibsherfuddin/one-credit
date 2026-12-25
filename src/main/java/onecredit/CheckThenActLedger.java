package onecredit;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import onecredit.Notification.Payment;

/**
 * The baseline: look whether the key was seen, credit, then remember the key, as three separate
 * steps. It is correct for one delivery at a time, which is why it passes a simple test.
 */
final class CheckThenActLedger implements Ledger {
    private final Database db;

    CheckThenActLedger(Database db) throws SQLException {
        this.db = db;
        db.transaction(c -> {
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS simple_seen (key text PRIMARY KEY)");
                s.execute("CREATE TABLE IF NOT EXISTS simple_account (id text PRIMARY KEY, balance bigint NOT NULL)");
            }
            return null;
        });
    }

    @Override
    public Outcome handle(String key, Notification n) throws SQLException {
        if (!(n instanceof Payment p)) throw new UnsupportedOperationException("the baseline only takes payments");
        if (!db.query("SELECT key FROM simple_seen WHERE key = ?", r -> true, key).isEmpty()) {
            return new Outcome(Outcome.Status.APPLIED, "credited " + p.cents(), true);
        }
        update("INSERT INTO simple_account VALUES (?, ?)"
                + " ON CONFLICT (id) DO UPDATE SET balance = simple_account.balance + excluded.balance",
                p.account(), p.cents());
        update("INSERT INTO simple_seen VALUES (?) ON CONFLICT DO NOTHING", key);
        return Outcome.first(Outcome.Status.APPLIED, "credited " + p.cents());
    }

    private void update(String sql, Object... values) throws SQLException {
        db.transaction(c -> {
            try (PreparedStatement s = Database.prepare(c, sql, values)) {
                return s.executeUpdate();
            }
        });
    }

    @Override
    public Map<String, Long> balances() throws SQLException {
        return db.query("SELECT id, balance FROM simple_account ORDER BY id", r -> r.getLong(2));
    }
}
