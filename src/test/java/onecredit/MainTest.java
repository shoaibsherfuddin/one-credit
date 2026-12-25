package onecredit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

    @ParameterizedTest
    @ValueSource(strings = {
        "", // no Java at all
        "echo 'Unrecognized option: --version' >&2; exit 1", // what Java 8 does
        "echo 'openjdk 17.0.2 2022-01-18'"
    })
    void theScriptSaysThatItNeedsAJdk(String java, @TempDir Path home) throws Exception {
        if (!java.isEmpty()) {
            Files.createDirectory(home.resolve("bin"));
            for (String tool : new String[] {"java", "javac"}) {
                Path file = Files.writeString(home.resolve("bin").resolve(tool), "#!/bin/sh\n" + java + "\n");
                assertTrue(file.toFile().setExecutable(true));
            }
        }
        var script = new ProcessBuilder("./one-credit", "help").redirectErrorStream(true);
        script.environment().put("JAVA_HOME", home.toString());
        Process p = script.start();
        String said = new String(p.getInputStream().readAllBytes());
        assertTrue(said.startsWith("error: one-credit needs a JDK, version 21 or later"), said);
        assertEquals(1, p.waitFor());
    }
}
