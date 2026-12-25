package onecredit;

import java.sql.SQLException;
import java.util.Map;

interface Ledger {
    /** Returns only once the outcome is durable. If it throws, the caller must deliver again. */
    Outcome handle(String key, Notification notification) throws SQLException;

    Map<String, Long> balances() throws SQLException;
}
