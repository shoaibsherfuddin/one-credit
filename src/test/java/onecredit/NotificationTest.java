package onecredit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NotificationTest {
    private static Notification parse(String json) {
        return Notification.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void readsAPaymentAndARefund() {
        assertEquals(
                new Notification.Payment("p1", "shop", 1250),
                parse("{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":1250}"));
        assertEquals(
                new Notification.Refund("r1", "p1", 500),
                parse("{\"type\":\"refund\",\"refund\":\"r1\",\"payment\":\"p1\",\"cents\":500}"));
    }

    @Test
    void layoutAndFieldOrderDoNotChangeTheContent() {
        assertEquals(
                parse("{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":5}").content(),
                parse("{ \"cents\" : 5, \"account\":\"shop\",\n\"payment\":\"p1\", \"type\":\"payment\" }").content());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "null", "[]", "not json",
        "{\"type\":\"gift\"}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\"}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":0}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":-5}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":12.5}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":\"12\"}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":99999999999999999999}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\":clearing\",\"cents\":5}",
        "{\"type\":\"payment\",\"payment\":\"p 1\",\"account\":\"shop\",\"cents\":5}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":5,\"cents\":6}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":5,\"currency\":\"EUR\"}",
        "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":5} {}"
    })
    void anythingUnclearIsRefusedInsteadOfGuessed(String json) {
        assertThrows(IllegalArgumentException.class, () -> parse(json));
    }
}
