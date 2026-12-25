package onecredit;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/** The answer to a delivery. A redelivery gets the first answer again, marked as a replay. */
record Outcome(Status status, String detail, boolean replayed) {
    enum Status {
        /** Money moved. */
        APPLIED,
        /** A refund is waiting for its payment. */
        HELD,
        /** Understood and refused, for example a refund larger than the payment. */
        REJECTED,
        /** The same payment or refund was already recorded under another key. */
        DUPLICATE,
        /** A known key or ID with different data. Nothing changed; a person has to look. */
        CONFLICT;

        @JsonValue
        String text() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Status of(String text) {
            return valueOf(text.toUpperCase(Locale.ROOT));
        }
    }

    static Outcome first(Status status, String detail) {
        return new Outcome(status, detail, false);
    }
}
