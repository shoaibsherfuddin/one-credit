package onecredit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MainTest {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String line) {
        return Main.execute(line.isEmpty() ? new String[0] : line.split(" "), new PrintStream(out), new PrintStream(err));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "nope", "crash --at noon", "crash --when now", "crash --at", "serve --port x", "serve --port 70000",
        "serve --crash after-commit", "experiment --payments 5", "experiment --wal-sync never"
    })
    void mistakesAreExplainedAndExitWithTwo(String line) {
        assertEquals(2, run(line));
        assertTrue(err.toString().startsWith("error: ") && err.toString().contains("usage:"));
    }

    @Test
    void crashDemoShowsEveryStepAndExitsWithZero() {
        assertEquals(0, run("crash"), err::toString);
        assertTrue(out.toString().contains("The process died after commit"));
        assertTrue(out.toString().endsWith("Credited once.\n"));
    }
}
