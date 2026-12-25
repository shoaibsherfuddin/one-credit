package onecredit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The HTTP side. It replies only after {@link Ledger#handle} returned, so after the commit. */
final class Service implements AutoCloseable {
    private static final int MAX_BODY = 16 * 1024;
    private static final int THREADS = 64;
    private static final ObjectMapper JSON = new ObjectMapper();

    static {
        // Without this the server holds small replies back for up to 40 ms.
        System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    private record Reply(int status, Object body) {}

    private static final class Refused extends Exception {
        private static final long serialVersionUID = 1;
        private final int status;

        Refused(int status, String reason) {
            super(reason);
            this.status = status;
        }
    }

    private final HttpServer server;
    private final ExecutorService threads = Executors.newFixedThreadPool(THREADS);
    private final Database db;
    private final Ledger ledger;
    private final Faults faults;

    private Service(HttpServer server, Database db, Ledger ledger, Faults faults) {
        this.server = server;
        this.db = db;
        this.ledger = ledger;
        this.faults = faults;
    }

    static Service start(Database db, Ledger ledger, Faults faults, int port) throws IOException {
        var address = new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
        Service service = new Service(HttpServer.create(address, 256), db, ledger, faults);
        service.server.createContext("/", service::answer);
        service.server.setExecutor(service.threads);
        service.server.start();
        return service;
    }

    URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            Reply reply;
            try {
                reply = route(exchange);
            } catch (Refused e) {
                reply = new Reply(e.status, Map.of("error", e.getMessage()));
            } catch (SQLException e) {
                // Whether or not it was committed, delivering again is safe.
                reply = new Reply(503, Map.of("error", "not confirmed, deliver again"));
            } catch (RuntimeException e) {
                reply = new Reply(500, Map.of("error", "unexpected failure, deliver again"));
            }
            if (reply == null) return;
            byte[] body = JSON.writeValueAsBytes(reply.body());
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (reply.status() == 503) exchange.getResponseHeaders().set("Retry-After", "1");
            exchange.sendResponseHeaders(reply.status(), body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private Reply route(HttpExchange exchange) throws IOException, SQLException, Refused {
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/notifications")) {
            allow(exchange, "POST");
            return receive(exchange);
        }
        if (path.equals("/reconciliation")) {
            allow(exchange, "GET");
            return new Reply(200, Reconciliation.of(db));
        }
        if (path.startsWith("/accounts/")) {
            allow(exchange, "GET");
            return account(path.substring("/accounts/".length()));
        }
        throw new Refused(404, "no such page");
    }

    private static void allow(HttpExchange exchange, String method) throws Refused {
        if (!exchange.getRequestMethod().equals(method)) throw new Refused(405, "use " + method);
    }

    private Reply receive(HttpExchange exchange) throws IOException, SQLException, Refused {
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) throw new Refused(413, "body is larger than " + MAX_BODY + " bytes");
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null || !Notification.ID.matcher(key).matches()) {
            throw new Refused(400, "Idempotency-Key must be 1 to 64 letters, digits, - or _");
        }
        Notification notification;
        try {
            notification = Notification.parse(body);
        } catch (IllegalArgumentException e) {
            throw new Refused(400, e.getMessage());
        }
        Outcome outcome = ledger.handle(key, notification);
        if (faults.loseReply(key)) return null;
        return new Reply(outcome.status() == Outcome.Status.CONFLICT ? 409 : 200, outcome);
    }

    private Reply account(String id) throws SQLException, Refused {
        Long cents = db.query("SELECT id, balance FROM account WHERE id = ?", r -> r.getLong(2), id).get(id);
        if (cents == null) throw new Refused(404, "no such account");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account", id);
        body.put("cents", cents);
        return new Reply(200, body);
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
