package onecredit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ServiceTest {
    private static final String PAYMENT =
            "{\"type\":\"payment\",\"payment\":\"p1\",\"account\":\"shop\",\"cents\":1250}";
    private static Database db;
    private static Service service;
    private static HttpClient http;

    @BeforeAll
    static void open() throws IOException {
        db = TestDatabase.open();
        service = Service.start(db, new PostgresLedger(db, Faults.NONE), Faults.NONE, 0);
        http = HttpClient.newHttpClient();
    }

    @AfterAll
    static void close() {
        http.close();
        service.close();
        db.close();
    }

    private static HttpResponse<String> post(String key, String body) throws Exception {
        var request = HttpRequest.newBuilder(service.uri().resolve("/notifications")).POST(BodyPublishers.ofString(body));
        if (key != null) request.header("Idempotency-Key", key);
        return http.send(request.build(), BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(service.uri().resolve(path)).build(), BodyHandlers.ofString());
    }

    @Test
    void repliesTellTheSenderWhatHappenedAndWhetherItWasAReplay() throws Exception {
        assertEquals("{\"status\":\"applied\",\"detail\":\"credited 1250\",\"replayed\":false}", post("k1", PAYMENT).body());
        assertEquals("{\"status\":\"applied\",\"detail\":\"credited 1250\",\"replayed\":true}", post("k1", PAYMENT).body());
        HttpResponse<String> changed = post("k1", PAYMENT.replace("1250", "9999"));
        assertEquals(409, changed.statusCode());
        assertTrue(changed.body().contains("\"status\":\"conflict\""));
        assertEquals("{\"account\":\"shop\",\"cents\":1250}", get("/accounts/shop").body());
        assertTrue(get("/reconciliation").body().contains("\"problems\":[]"));
    }

    @Test
    void aHeldRefundThatIsRejectedLaterShowsUpInReconciliation() throws Exception {
        String refund = "{\"type\":\"refund\",\"refund\":\"r9\",\"payment\":\"p9\",\"cents\":500}";
        String held = "{\"status\":\"held\",\"detail\":\"waiting for payment p9\",\"replayed\":";
        assertEquals(held + "false}", post("r9", refund).body());
        assertTrue(get("/reconciliation").body().contains("\"heldRefunds\":1,\"rejectedAfterHold\":0"));
        post("p9", "{\"type\":\"payment\",\"payment\":\"p9\",\"account\":\"cafe\",\"cents\":100}");
        // Rejected at once, so its sender knows and it is not counted.
        assertTrue(post("r10", refund.replace("r9", "r10")).body().contains("\"status\":\"rejected\""));
        assertEquals(held + "true}", post("r9", refund).body(), "a stored answer never changes");
        String books = get("/reconciliation").body();
        assertTrue(books.contains("\"heldRefunds\":0,\"rejectedAfterHold\":1"), books);
    }

    @Test
    void unusableRequestsAreRefusedWithAReason() throws Exception {
        assertEquals(400, post(null, PAYMENT).statusCode());
        assertEquals(400, post("bad key!", PAYMENT).statusCode());
        assertEquals(400, post("k9", "{}").statusCode());
        assertEquals(413, post("k9", " ".repeat(20_000)).statusCode());
        assertEquals(404, get("/accounts/nobody").statusCode());
        assertEquals(404, get("/nothing").statusCode());
        assertEquals(405, get("/notifications").statusCode());
        assertTrue(post("k9", "{}").body().startsWith("{\"error\":"));
    }

    @Test
    void anUnreachableDatabaseAsksTheSenderToTryAgain() throws Exception {
        Database gone = TestDatabase.open();
        try (Service broken = Service.start(gone, new PostgresLedger(gone, Faults.NONE), Faults.NONE, 0)) {
            gone.close();
            var request = HttpRequest.newBuilder(broken.uri().resolve("/notifications"))
                    .header("Idempotency-Key", "k1").POST(BodyPublishers.ofString(PAYMENT)).build();
            assertEquals(503, http.send(request, BodyHandlers.ofString()).statusCode());
        }
    }
}
