package com.jujin.jeno.cli;

import com.jujin.jeno.resolve.LockFile;
import com.jujin.jeno.resolve.ResolvedGraph;
import com.jujin.jeno.store.ArtifactStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The native `jeno coverage` command: test run, JaCoCo report, XML counters and gate. */
class CoverageCommandTest {

    @TempDir
    Path dir;

    private Path agent;
    private Path cli;

    @BeforeEach
    void setUp() {
        ProjectLock.useRoot(dir.resolve(".locks"));
        agent = Path.of("tools/jacoco/org.jacoco.agent-0.8.16-runtime.jar")
                .toAbsolutePath().normalize();
        cli = Path.of("tools/jacoco/org.jacoco.cli-0.8.16-nodeps.jar")
                .toAbsolutePath().normalize();
    }

    @AfterEach
    void tearDown() {
        ProjectLock.useUserRoot();
    }

    @Test
    void runsTestsGeneratesReportsAndEnforcesTheGate(@TempDir Path storeDir) throws Exception {
        writeProject(0, 0);
        ArtifactStore store = new ArtifactStore(storeDir);
        assertEquals(0, new BuildCommand(store, dir).execute(List.of()));

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new CoverageCommand(store, dir).execute(List.of());
        }

        assertEquals(0, exit, "coverage runs tests, generates the report and passes the gate");
        assertTrue(Files.isRegularFile(dir.resolve("target/coverage/jacoco.xml")));
        assertTrue(Files.isRegularFile(dir.resolve("target/coverage/jacoco.csv")));
        assertTrue(Files.isDirectory(dir.resolve("target/coverage/html")));
        String xml = Files.readString(dir.resolve("target/coverage/jacoco.xml"));
        assertTrue(xml.contains("type=\"LINE\"") && xml.contains("type=\"BRANCH\""), xml);

        // a threshold above the measured coverage fails the command with exit 1
        writeProject(100, 100);
        int failing;
        try (var central = VendoredToolchain.start()) {
            failing = new CoverageCommand(store, dir).execute(List.of("--skip-tests"));
        }
        assertEquals(1, failing, "the gate rejects coverage below the configured thresholds");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream original = System.out;
        int jsonExit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            jsonExit = new CoverageCommand(store, dir).execute(List.of("--skip-tests", "--json"));
        } finally {
            System.setOut(original);
        }
        assertEquals(1, jsonExit);
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                out.toString(StandardCharsets.UTF_8));
        var result = json.getArray("modules").getObject(0).getObject("result");
        assertEquals(false, result.getBoolean("passed"));
        assertTrue(result.getObject("lines").getDouble("percent") >= 0);
    }

    private void writeProject(int minLines, int minBranches) throws Exception {
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "0.1.0"

            [coverage]
            agent = "%s"
            cli = "%s"
            minLines = %d
            minBranches = %d
            """.formatted(TestToml.escape(agent.toString()), TestToml.escape(cli.toString()),
                minLines, minBranches));
        Files.writeString(dir.resolve("src/main/java/demo/Calc.java"), """
            package demo;

            public final class Calc {
                public static int positive(int value) {
                    if (value > 0) {
                        return value;
                    }
                    return -1;
                }

                public static int neverCalled() {
                    return 7;
                }
            }
            """);
        Files.writeString(dir.resolve("src/test/java/demo/CalcTest.java"), """
            package demo;

            import com.jujin.jeno.test.JenoAssert;
            import com.jujin.jeno.test.JenoTest;

            public class CalcTest {
                @JenoTest
                void positiveValueIsReturned() {
                    JenoAssert.equals(3, Calc.positive(3));
                }
            }
            """);
        Files.writeString(dir.resolve("jeno.lock"),
                LockFile.serialize(new ResolvedGraph(List.of(), List.of(), Map.of()),
                        url -> "e".repeat(64)));
    }
}
