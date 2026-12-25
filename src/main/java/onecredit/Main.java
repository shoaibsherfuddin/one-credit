package onecredit;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Command line entry point. */
final class Main {
    private static final String USAGE = """
            usage: one-credit COMMAND

              crash [--at before-commit|after-commit]   kill the service mid-delivery and recover
              serve [--port 8903] [--database-url URL]  run the service, by default on a local PostgreSQL
              experiment [--payments 20000]             compare with a check-then-act handler
            """;

    private Main() {}

    public static void main(String[] args) {
        int status;
        try {
            status = run(args);
        } catch (IllegalArgumentException e) {
            System.err.println("error: " + e.getMessage() + "\n\n" + USAGE);
            status = 2;
        } catch (Exception e) {
            System.err.println("error: " + e.getMessage());
            status = 1;
        }
        System.exit(status);
    }

    private static int run(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException("choose a command");
        List<String> rest = List.of(args).subList(1, args.length);
        return switch (args[0]) {
            case "crash" -> crash(options(rest, Set.of("at")));
            case "serve" -> serve(options(rest, Set.of("port", "database-url", "crash")));
            case "experiment" -> experiment(options(rest, Set.of("payments")));
            case "help", "--help", "-h" -> {
                System.out.print(USAGE);
                yield 0;
            }
            default -> throw new IllegalArgumentException("unknown command: " + args[0]);
        };
    }

    private static Map<String, String> options(List<String> args, Set<String> known) {
        Map<String, String> found = new HashMap<>();
        for (int i = 0; i < args.size(); i += 2) {
            String name = args.get(i).replaceFirst("^--", "");
            if (!args.get(i).startsWith("--") || !known.contains(name)) {
                throw new IllegalArgumentException("unknown option: " + args.get(i));
            }
            if (i + 1 == args.size()) throw new IllegalArgumentException("--" + name + " needs a value");
            found.put(name, args.get(i + 1));
        }
        return found;
    }

    private static int number(Map<String, String> options, String name, int otherwise, int min, int max) {
        try {
            int n = Integer.parseInt(options.getOrDefault(name, String.valueOf(otherwise)));
            if (n >= min && n <= max) return n;
        } catch (NumberFormatException e) {
            // Reported below, like a number out of range.
        }
        throw new IllegalArgumentException("--%s must be a number from %d to %d".formatted(name, min, max));
    }

    private static Faults.Point point(String text) {
        return switch (text) {
            case "before-commit" -> Faults.Point.BEFORE_COMMIT;
            case "after-commit" -> Faults.Point.AFTER_COMMIT;
            default -> throw new IllegalArgumentException("the crash point is before-commit or after-commit");
        };
    }

    private static int crash(Map<String, String> options) throws Exception {
        Faults.Point at = point(options.getOrDefault("at", "after-commit"));
        try (LocalPostgres server = LocalPostgres.temporary()) {
            CrashDemo.Report r = CrashDemo.run(server.createDatabase("ledger"), at, System.out);
            System.out.printf(Locale.ROOT, "%nCredited %s.%n", r.finalBalance() == 1250 ? "once" : "WRONGLY");
            return r.finalBalance() == 1250 ? 0 : 1;
        }
    }

    private static int experiment(Map<String, String> options) throws Exception {
        int payments = number(options, "payments", 20_000, 100, 1_000_000);
        try (LocalPostgres server = LocalPostgres.temporary()) {
            return Experiment.run(server, payments, System.out) ? 0 : 1;
        }
    }

    private static int serve(Map<String, String> options) throws Exception {
        int port = number(options, "port", 8903, 0, 65535);
        Faults faults = Faults.NONE;
        if (options.containsKey("crash")) {
            String[] parts = options.get("crash").split(":", 2);
            if (parts.length < 2) throw new IllegalArgumentException("--crash needs POINT:KEY");
            faults = Faults.crash(point(parts[0]), parts[1], CrashDemo.EXIT_CODE);
        }
        String url = options.get("database-url");
        try (LocalPostgres server = url == null ? LocalPostgres.start(LocalPostgres.HOME.resolve("ledger")) : null;
                Database db = Database.open(url == null ? server.createDatabase("ledger") : url, 16);
                Service service = Service.start(db, new PostgresLedger(db, faults), faults, port)) {
            System.out.println("one-credit is listening on " + service.uri());
            Thread.currentThread().join();
        }
        return 0;
    }
}
