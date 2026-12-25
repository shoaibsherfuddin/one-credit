package onecredit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

/** One PostgreSQL server for the whole test run. Each test class gets its own empty database. */
final class TestDatabase {
    private static final AtomicInteger COUNT = new AtomicInteger();
    private static final LocalPostgres SERVER = start();

    private TestDatabase() {}

    private static LocalPostgres start() {
        try {
            return LocalPostgres.start(Files.createTempDirectory(Path.of("target"), "pg-"));
        } catch (Exception e) {
            throw new IllegalStateException("could not start PostgreSQL", e);
        }
    }

    static String url() {
        return SERVER.createDatabase("test_" + COUNT.incrementAndGet());
    }

    static Database open() {
        return Database.open(url(), 16);
    }
}
