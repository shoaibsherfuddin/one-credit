package onecredit;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import onecredit.Notification.Payment;
import onecredit.Notification.Refund;

/**
 * Fictional events and the untidy way they get delivered.
 *
 * @param events what happened, each once
 * @param deliveries what is sent: duplicated, reordered, and sometimes with changed data
 */
record Workload(List<Notification> events, List<Delivery> deliveries) {
    record Delivery(String key, Notification notification) {}

    private record Placed(double position, Delivery delivery) {}

    /** The same seed always gives the same workload. Without `messy` it only repeats payments. */
    static Workload generate(long seed, int payments, int accounts, boolean messy) {
        SplittableRandom random = new SplittableRandom(seed);
        List<Notification> events = new ArrayList<>();
        List<Placed> placed = new ArrayList<>();
        List<Delivery> changed = new ArrayList<>();
        for (int i = 0; i < payments; i++) {
            Payment p = new Payment("pay-" + i, "shop-" + random.nextInt(accounts), random.nextLong(100, 50_000));
            deliver(random, events, placed, p, "evt-pay-" + i, i);
            if (!messy) continue;
            if (random.nextInt(100) < 25) {
                long part = random.nextLong(1, p.cents());
                refund(random, events, placed, i, "a", p.payment(), part);
                if (random.nextInt(100) < 30) refund(random, events, placed, i, "b", p.payment(), p.cents() - part);
            }
            // Larger than the whole payment, so it is refused in whatever order things arrive.
            if (random.nextInt(100) < 2) refund(random, events, placed, i, "c", p.payment(), p.cents() + 1);
            if (random.nextInt(100) < 1) refund(random, events, placed, i, "d", "pay-unknown-" + i, 100);
            if (random.nextInt(100) < 2) {
                changed.add(new Delivery("evt-pay-" + i, new Payment(p.payment(), p.account(), p.cents() + 1)));
            }
        }
        placed.sort(Comparator.comparingDouble(Placed::position));
        List<Delivery> deliveries = new ArrayList<>();
        for (Placed one : placed) deliveries.add(one.delivery());
        deliveries.addAll(changed);
        return new Workload(List.copyOf(events), List.copyOf(deliveries));
    }

    private static void refund(SplittableRandom random, List<Notification> events, List<Placed> placed,
            int i, String suffix, String payment, long cents) {
        String id = "ref-" + i + suffix;
        deliver(random, events, placed, new Refund(id, payment, cents), "evt-" + id, i + random.nextDouble(-20, 100));
    }

    /** One in four events is delivered two to four times, half of those at the same moment. */
    private static void deliver(SplittableRandom random, List<Notification> events, List<Placed> placed,
            Notification n, String key, double position) {
        events.add(n);
        Delivery delivery = new Delivery(key, n);
        placed.add(new Placed(position, delivery));
        if (random.nextInt(4) != 0) return;
        double spread = random.nextBoolean() ? 0 : 50;
        for (int copies = random.nextInt(1, 4); copies > 0; copies--) {
            placed.add(new Placed(position + spread * random.nextDouble(), delivery));
        }
    }

    /** Deliveries that reuse a key with different data. They are sent after the originals. */
    List<Delivery> conflicting() {
        Set<Notification> real = new HashSet<>(events);
        return deliveries.stream().filter(d -> !real.contains(d.notification())).toList();
    }

    int conflictingDeliveries() {
        return conflicting().size();
    }

    int refundsBeforePayment() {
        Set<String> paid = new HashSet<>();
        Set<String> early = new HashSet<>();
        for (Delivery d : deliveries) {
            if (d.notification() instanceof Payment p) paid.add(p.payment());
            if (d.notification() instanceof Refund r && !paid.contains(r.payment())) early.add(r.refund());
        }
        return early.size();
    }

    /**
     * The reference: balances worked out from the events alone. It shares no code with the ledger
     * and never looks at the database or at the deliveries.
     */
    Map<String, Long> expectedBalances() {
        Map<String, Payment> payments = new HashMap<>();
        Map<String, Long> balances = new TreeMap<>();
        for (Notification n : events) {
            if (n instanceof Payment p) {
                payments.put(p.payment(), p);
                balances.merge(p.account(), p.cents(), Long::sum);
            }
        }
        for (Notification n : events) {
            if (n instanceof Refund r && payments.get(r.payment()) instanceof Payment p && r.cents() <= p.cents()) {
                balances.merge(p.account(), -r.cents(), Long::sum);
            }
        }
        return balances;
    }

    /** Refunds whose payment never happens. */
    long expectedHeld() {
        Set<String> paid = new HashSet<>();
        for (Notification n : events) if (n instanceof Payment p) paid.add(p.payment());
        return events.stream().filter(n -> n instanceof Refund r && !paid.contains(r.payment())).count();
    }
}
