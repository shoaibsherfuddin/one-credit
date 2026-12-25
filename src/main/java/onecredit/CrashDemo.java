package onecredit;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import onecredit.Notification.Payment;

/** Kills a service process in the middle of a delivery, starts another one and delivers again. */
final class CrashDemo {
    static final int EXIT_CODE = 86;
    private static final String KEY = "evt-1";
    private static final Payment PAYMENT = new Payment("pay-1", "shop", 1250);

    record Report(boolean replyLost, int exitCode, long balanceAfterCrash, boolean replayed, long finalBalance) {}

    /** A service in its own process, so that it can really die. */
    private record Child(Process process, URI uri) {
        static Child start(String databaseUrl, String... options) throws IOException {
            List<String> command = new ArrayList<>(List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), "onecredit.Main",
                    "serve", "--port", "0", "--database-url", databaseUrl));
            command.addAll(List.of(options));
            Process p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            var out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line = out.readLine();
            if (line == null) throw new IOException("the service did not start");
            return new Child(p, URI.create(line.substring(line.indexOf("http")) + "/notifications"));
        }
    }

    private CrashDemo() {}

    static Report run(String databaseUrl, Faults.Point point) throws Exception {
        return run(databaseUrl, point, new PrintStream(OutputStream.nullOutputStream()));
    }

    static Report run(String databaseUrl, Faults.Point point, PrintStream out) throws Exception {
        String where = point.name().toLowerCase(Locale.ROOT).replace('_', '-');
        try (Database db = Database.open(databaseUrl, 2); HttpClient http = HttpClient.newHttpClient()) {
            Child doomed = Child.start(databaseUrl, "--crash", where + ":" + KEY);
            out.printf("1. Service running as process %d. Delivering %s: %s%n",
                    doomed.process().pid(), KEY, PAYMENT.content());
            boolean lost = false;
            try {
                deliver(http, doomed.uri());
            } catch (IOException e) {
                lost = true;
            }
            if (!doomed.process().waitFor(10, TimeUnit.SECONDS)) doomed.process().destroyForcibly();
            int exit = doomed.process().waitFor();
            out.printf("2. The process died %s (exit %d). The sender got no reply.%n", where.replace('-', ' '), exit);
            long between = balance(db);
            out.printf("3. Balance in the database: %d%n", between);

            Child healthy = Child.start(databaseUrl);
            try {
                String reply = deliver(http, healthy.uri());
                out.printf("4. New process %d. Delivering %s again: %s%n", healthy.process().pid(), KEY, reply);
                long end = balance(db);
                out.printf("5. Balance in the database: %d. Problems found: %s%n",
                        end, Reconciliation.of(db).problems());
                return new Report(lost, exit, between, reply.contains("\"replayed\":true"), end);
            } finally {
                healthy.process().destroy();
                healthy.process().waitFor();
            }
        }
    }

    private static String deliver(HttpClient http, URI uri) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(uri).header("Idempotency-Key", KEY)
                .POST(BodyPublishers.ofString(LoadRun.json(PAYMENT))).build(), BodyHandlers.ofString()).body();
    }

    private static long balance(Database db) throws SQLException {
        return new PostgresLedger(db, Faults.NONE).balances().getOrDefault(PAYMENT.account(), 0L);
    }
}
