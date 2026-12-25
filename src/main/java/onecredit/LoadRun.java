package onecredit;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import onecredit.Notification.Payment;
import onecredit.Notification.Refund;
import onecredit.Workload.Delivery;

/** Sends a workload over HTTP from several senders at once, then compares balances with the reference. */
final class LoadRun {
    private static final int ATTEMPTS = 12;

    record Wrong(String account, long expected, long actual) {}

    /** Latency is per delivery, in milliseconds, and includes its retries. */
    record Result(int deliveries, double seconds, double p50, double p95, double p99,
            int lostReplies, int conflicts, List<Wrong> wrongAccounts) {
        double perSecond() {
            return deliveries / seconds;
        }
    }

    private final HttpClient http;
    private final URI target;
    private final AtomicInteger lost = new AtomicInteger();
    private final AtomicInteger conflicts = new AtomicInteger();

    private LoadRun(HttpClient http, URI target) {
        this.http = http;
        this.target = target;
    }

    /** @param losePercent share of keys whose first reply is thrown away after the commit */
    static Result over(Database db, Ledger ledger, Workload w, int senders, int losePercent)
            throws IOException, InterruptedException, SQLException {
        Set<String> alreadyLost = ConcurrentHashMap.newKeySet();
        Faults faults = new Faults() {
            @Override
            public void at(Point point, String key) {}

            @Override
            public boolean loseReply(String key) {
                return Math.floorMod(key.hashCode(), 100) < losePercent && alreadyLost.add(key);
            }
        };
        try (Service service = Service.start(db, ledger, faults, 0);
                HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(5)).build()) {
            LoadRun run = new LoadRun(http, service.uri().resolve("/notifications"));
            List<Delivery> changed = w.conflicting();
            List<Delivery> first = new ArrayList<>(w.deliveries());
            first.removeAll(Set.copyOf(changed));
            long start = System.nanoTime();
            double[] times = run.send(first, senders);
            double seconds = (System.nanoTime() - start) / 1e9;
            run.send(changed, senders);
            Arrays.sort(times);
            return new Result(first.size(), seconds, at(times, 0.50), at(times, 0.95), at(times, 0.99),
                    run.lost.get(), run.conflicts.get(), compare(w.expectedBalances(), ledger.balances()));
        }
    }

    private static double at(double[] sorted, double share) {
        return sorted[(int) Math.min(sorted.length - 1, Math.floor(share * sorted.length))];
    }

    private double[] send(List<Delivery> deliveries, int senders) throws InterruptedException {
        double[] times = new double[deliveries.size()];
        AtomicInteger next = new AtomicInteger();
        try (var threads = Executors.newFixedThreadPool(senders)) {
            List<Future<?>> running = new ArrayList<>();
            for (int s = 0; s < senders; s++) {
                running.add(threads.submit(() -> {
                    for (int i = next.getAndIncrement(); i < times.length; i = next.getAndIncrement()) {
                        long start = System.nanoTime();
                        deliver(deliveries.get(i));
                        times[i] = (System.nanoTime() - start) / 1e6;
                    }
                    return null;
                }));
            }
            for (Future<?> f : running) f.get();
        } catch (ExecutionException e) {
            throw new IllegalStateException("a delivery failed", e.getCause());
        }
        return times;
    }

    /** Delivers until there is a definite answer, waiting longer after each failure. */
    private void deliver(Delivery d) throws InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(20))
                .header("Idempotency-Key", d.key())
                .POST(BodyPublishers.ofString(json(d.notification())))
                .build();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            try {
                int status = http.send(request, BodyHandlers.ofString()).statusCode();
                if (status == 409) conflicts.incrementAndGet();
                if (status == 200 || status == 409) return;
                if (status < 500) throw new IllegalStateException("refused with status " + status);
            } catch (IOException e) {
                lost.incrementAndGet();
            }
            Thread.sleep(ThreadLocalRandom.current().nextLong(1, Math.min(1000, 4L << attempt)));
        }
        throw new IllegalStateException("no answer for " + d.key() + " after " + ATTEMPTS + " attempts");
    }

    static String json(Notification n) {
        return switch (n) {
            case Payment p -> "{\"type\":\"payment\",\"payment\":\"%s\",\"account\":\"%s\",\"cents\":%d}"
                    .formatted(p.payment(), p.account(), p.cents());
            case Refund r -> "{\"type\":\"refund\",\"refund\":\"%s\",\"payment\":\"%s\",\"cents\":%d}"
                    .formatted(r.refund(), r.payment(), r.cents());
        };
    }

    private static List<Wrong> compare(Map<String, Long> expected, Map<String, Long> actual) {
        Set<String> accounts = new TreeSet<>(expected.keySet());
        accounts.addAll(actual.keySet());
        List<Wrong> wrong = new ArrayList<>();
        for (String a : accounts) {
            long e = expected.getOrDefault(a, 0L), b = actual.getOrDefault(a, 0L);
            if (e != b) wrong.add(new Wrong(a, e, b));
        }
        return wrong;
    }
}
