package com.jujin.jeno.cli;

import com.jujin.jeno.resolve.LockFile;
import com.jujin.jeno.resolve.ResolvedGraph;
import com.jujin.jeno.store.ArtifactStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The built-in runner (node:test's shape): compile src/test/java against the
 * closure plus jeno itself, run every @JenoTest, one line per failure, exit 1 on
 * any failure.
 */
class TestRunnerTest {

    @TempDir
    Path dir;

    @org.junit.jupiter.api.BeforeEach
    void isolateProjectLocks() {
        ProjectLock.useRoot(dir.resolve(".locks"));
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProjectLocks() {
        ProjectLock.useUserRoot();
    }

    @Test
    void failuresFailAndPassesPass(@TempDir Path storeDir) throws Exception {
        project();
        Files.writeString(dir.resolve("src/test/java/demo/Tests.java"), """
            package demo;

            import com.jujin.jeno.test.JenoTest;
            import com.jujin.jeno.test.JenoAssert;
            import com.jujin.jeno.test.JenoBeforeEach;

            public class Tests {
                @JenoBeforeEach
                void setUp() { JenoAssert.true_(true); }

                @JenoTest
                void passes() { JenoAssert.equals("a", "a"); }

                @JenoTest
                void fails() { JenoAssert.equals(1, 2); }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(1, exit, "a failing @JenoTest fails the command");
    }

    @Test
    void aCleanSuiteExitsZero(@TempDir Path storeDir) throws Exception {
        project();
        Files.writeString(dir.resolve("src/test/java/demo/Tests.java"), """
            package demo;

            import com.jujin.jeno.test.JenoTest;
            import com.jujin.jeno.test.JenoAssert;

            public class Tests {
                @JenoTest
                void one() { JenoAssert.true_(true); }

                @JenoTest
                void two() { JenoAssert.false_(false); }

                @JenoTest
                void three() { JenoAssert.notNull("x"); }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(0, exit, "three passing tests exit zero");
    }

    @Test
    void jupiterTestsRunThroughThePlatform(@TempDir Path storeDir) throws Exception {
        project();
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("src/test/java/demo/JupiterTests.java"), """
            package demo;

            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

            public class JupiterTests {
                @Test
                void passes() { assertEquals(1, 1); }

                @Test
                void fails() { assertEquals(1, 2); }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(1, exit, "a failing Jupiter test fails the command");
    }

    @Test
    void jupiterPassingSuiteExitsZero(@TempDir Path storeDir) throws Exception {
        project();
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("src/test/java/demo/JupiterTests.java"), """
            package demo;

            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

            public class JupiterTests {
                @Test
                void passes() { assertEquals(1, 1); }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(0, exit, "a passing Jupiter suite exits zero");
    }

    @Test
    void noTestSourcesIsQuietlyZero(@TempDir Path storeDir) throws Exception {
        project();
        lock();
        assertEquals(0, new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of()),
                "a project without src/test/java has nothing to run");
    }

    @Test
    void missingMainClassesSaysBuildFirstInsteadOfAJavacError(@TempDir Path storeDir)
            throws Exception {
        project();
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.writeString(dir.resolve("src/main/java/demo/Main.java"), """
            package demo;

            public class Main {
            }
            """);
        Files.writeString(dir.resolve("src/test/java/demo/MainTest.java"), """
            package demo;

            import com.jujin.jeno.test.JenoTest;

            public class MainTest {
                @JenoTest
                void usesMain() {
                    new Main();
                }
            }
            """);
        lock();

        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        PrintStream original = System.err;
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        } finally {
            System.setErr(original);
        }

        String message = errors.toString(StandardCharsets.UTF_8);
        assertEquals(1, exit);
        assertTrue(message.contains("Jeno: target/classes is missing — run jeno build first"),
                "the next action, like package/bundle/publish/run give: " + message);
        assertFalse(message.contains("符号") || message.contains("symbol"),
                "no javac symbol error instead of the instruction: " + message);
    }

    @Test
    void aPureTestProjectNeedsNoMainClasses(@TempDir Path storeDir) throws Exception {
        project();  // src/test/java only — nothing to build
        Files.writeString(dir.resolve("src/test/java/demo/Tests.java"), """
            package demo;

            import com.jujin.jeno.test.JenoTest;

            public class Tests {
                @JenoTest
                void ok() {
                }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(0, exit, "without main sources, target/classes is not required");
    }

    @Test
    void aBuiltProjectRunsItsTests(@TempDir Path storeDir) throws Exception {
        project();
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.writeString(dir.resolve("src/main/java/demo/Main.java"), """
            package demo;

            public class Main {
                public static int answer() {
                    return 42;
                }
            }
            """);
        Files.writeString(dir.resolve("src/test/java/demo/Tests.java"), """
            package demo;

            import com.jujin.jeno.test.JenoAssert;
            import com.jujin.jeno.test.JenoTest;

            public class Tests {
                @JenoTest
                void usesMain() {
                    JenoAssert.equals(42, Main.answer());
                }
            }
            """);
        lock();

        ArtifactStore store = new ArtifactStore(storeDir);
        assertEquals(0, new BuildCommand(store, dir).execute(List.of()));
        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(store, dir).execute(List.of());
        }
        assertEquals(0, exit, "a built project tests green");
    }

    @Test
    void testJvmArgsAndEnvReachTheForkedJvm(@TempDir Path storeDir) throws Exception {
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            jvmArgs = ["-Ddemo.marker=from-jvm-args"]

            [test.env]
            JENO_TEST_MARKER = "from-env"
            """);
        Files.writeString(dir.resolve("src/test/java/demo/RuntimeTest.java"), """
            package demo;

            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.assertEquals;

            public class RuntimeTest {
                @Test
                void seesConfiguredJvmArgsAndEnv() {
                    assertEquals("from-jvm-args", System.getProperty("demo.marker"));
                    assertEquals("from-env", System.getenv("JENO_TEST_MARKER"));
                }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(0, exit, "jvmArgs and env are applied to the fork");
    }

    @Test
    void excludedTagsSkipMatchingJupiterTests(@TempDir Path storeDir) throws Exception {
        project();
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            excludeTags = ["network"]
            """);
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("src/test/java/demo/UnitTests.java"), """
            package demo;

            import org.junit.jupiter.api.Tag;
            import org.junit.jupiter.api.Test;

            public class UnitTests {
                @Test
                @Tag("unit")
                void passes() {}
            }
            """);
        Files.writeString(dir.resolve("src/test/java/demo/NetworkTests.java"), """
            package demo;

            import org.junit.jupiter.api.Tag;
            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.fail;

            public class NetworkTests {
                @Test
                @Tag("network")
                void mustNotRun() {
                    fail("network-tagged test was not excluded");
                }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(0, exit, "the network-tagged failing test must be skipped");
        assertFalse(Files.exists(dir.resolve("target/test-results/TEST-demo.NetworkTests.xml")),
                "excluded tests produce no report");
        assertTrue(Files.exists(dir.resolve("target/test-results/TEST-demo.UnitTests.xml")));
    }

    @Test
    void includedTagsSelectOnlyMatchingJupiterTests(@TempDir Path storeDir) throws Exception {
        project();
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            includeTags = ["unit"]
            """);
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("src/test/java/demo/UnitTests.java"), """
            package demo;

            import org.junit.jupiter.api.Tag;
            import org.junit.jupiter.api.Test;

            public class UnitTests {
                @Test
                @Tag("unit")
                void passes() {}
            }
            """);
        Files.writeString(dir.resolve("src/test/java/demo/UnmarkedTests.java"), """
            package demo;

            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.fail;

            public class UnmarkedTests {
                @Test
                void mustNotRun() {
                    fail("untagged test must not run when includeTags is set");
                }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(0, exit, "untagged tests are excluded by includeTags");
        assertTrue(Files.exists(dir.resolve("target/test-results/TEST-demo.UnitTests.xml")));
        assertFalse(Files.exists(dir.resolve("target/test-results/TEST-demo.UnmarkedTests.xml")));
    }

    @Test
    void rerunFailingRetriesFlakyJenoAndJupiterTests(@TempDir Path storeDir) throws Exception {
        project();
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            rerunFailing = 1
            """);
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("src/test/java/demo/FlakyJupiter.java"), """
            package demo;

            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.fail;

            public class FlakyJupiter {
                static int attempts;

                @Test
                void flaky() {
                    if (++attempts < 2) {
                        fail("first attempt fails");
                    }
                }
            }
            """);
        Files.writeString(dir.resolve("src/test/java/demo/FlakyJeno.java"), """
            package demo;

            import com.jujin.jeno.test.JenoTest;

            public class FlakyJeno {
                static int attempts;

                @JenoTest
                void flaky() {
                    if (++attempts < 2) {
                        throw new AssertionError("first attempt fails");
                    }
                }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(0, exit, "both runners retry a failing test once and see it pass");
        String jupiterXml = Files.readString(
                dir.resolve("target/test-results/TEST-demo.FlakyJupiter.xml"));
        assertTrue(jupiterXml.contains("tests=\"1\"") && jupiterXml.contains("failures=\"0\""),
                "a retried pass is recorded once: " + jupiterXml);
        String jenoXml = Files.readString(
                dir.resolve("target/test-results/TEST-demo.FlakyJeno.xml"));
        assertTrue(jenoXml.contains("failures=\"0\""), jenoXml);
    }

    @Test
    void rerunFailingExhaustedStillFailsAndCountsOnce(@TempDir Path storeDir) throws Exception {
        project();
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            rerunFailing = 1
            """);
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("src/test/java/demo/AlwaysFails.java"), """
            package demo;

            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.fail;

            public class AlwaysFails {
                static int attempts;

                @Test
                void neverPasses() {
                    attempts++;
                    fail("still broken after " + attempts);
                }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        }

        assertEquals(1, exit, "exhausting retries still fails the run");
        String xml = Files.readString(
                dir.resolve("target/test-results/TEST-demo.AlwaysFails.xml"));
        assertTrue(xml.contains("tests=\"1\"") && xml.contains("failures=\"1\""),
                "the retried failure replaces its earlier entry: " + xml);
    }

    @Test
    void testOptionsFilterClassesMethodsAndTags(@TempDir Path storeDir) throws Exception {
        project();
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("src/test/java/demo/GoodTests.java"), """
            package demo;

            import org.junit.jupiter.api.Tag;
            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.fail;

            public class GoodTests {
                @Test
                void one() {}

                @Test
                void two() {
                    fail("this method is excluded by the CLI pattern");
                }
            }
            """);
        Files.writeString(dir.resolve("src/test/java/demo/OtherTests.java"), """
            package demo;

            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.fail;

            public class OtherTests {
                @Test
                void bad() {
                    fail("this class is not selected");
                }
            }
            """);
        Files.writeString(dir.resolve("src/test/java/demo/TaggedTests.java"), """
            package demo;

            import org.junit.jupiter.api.Tag;
            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.fail;

            public class TaggedTests {
                @Test
                @Tag("unit")
                void unitPasses() {}

                @Test
                @Tag("slow")
                void slowFails() {
                    fail("slow tests are not selected");
                }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            ArtifactStore store = new ArtifactStore(storeDir);
            exit = new TestCommand(store, dir).execute(
                    List.of("--test", "demo.GoodTests#one"));
            assertEquals(0, exit, "Class#method selects only that Jupiter test");
            String xml = Files.readString(
                    dir.resolve("target/test-results/TEST-demo.GoodTests.xml"));
            assertTrue(xml.contains("tests=\"1\"") && xml.contains("failures=\"0\""), xml);
            assertFalse(Files.exists(
                    dir.resolve("target/test-results/TEST-demo.OtherTests.xml")));

            exit = new TestCommand(store, dir).execute(
                    List.of("--test", "demo.GoodTests", "--exclude-test", "demo.GoodTests#two"));
            assertEquals(0, exit, "--exclude-test removes one method of a selected class");

            exit = new TestCommand(store, dir).execute(
                    List.of("--test", "demo.TaggedTests", "--tag", "unit"));
            assertEquals(0, exit, "--tag narrows the run to the matching tag");

            assertEquals(2, new TestCommand(store, dir).execute(List.of("--bogus")),
                    "an unknown test option is a usage error");
        }
    }

    @Test
    void cliRerunFailingOverridesTheDefault(@TempDir Path storeDir) throws Exception {
        project();
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("src/test/java/demo/Flaky.java"), """
            package demo;

            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.fail;

            public class Flaky {
                static int attempts;

                @Test
                void flaky() {
                    if (++attempts < 2) {
                        fail("first attempt fails");
                    }
                }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir)
                    .execute(List.of("--rerun-failing", "1", "--test", "demo.Flaky"));
        }
        assertEquals(0, exit, "the CLI retry count applies without a jeno.toml setting");
    }

    @Test
    void testPatternForAnOuterClassKeepsItsNestedJupiterTests(@TempDir Path storeDir)
            throws Exception {
        project();
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("src/test/java/demo/OuterTests.java"), """
            package demo;

            import org.junit.jupiter.api.Nested;
            import org.junit.jupiter.api.Test;

            public class OuterTests {
                @Nested
                class Inner {
                    @Test
                    void nestedPasses() {}
                }
            }
            """);
        lock();

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(new ArtifactStore(storeDir), dir)
                    .execute(List.of("--test", "demo.OuterTests"));
        }
        assertEquals(0, exit, "the outer class pattern keeps the nested test class");
        try (var results = Files.list(dir.resolve("target/test-results"))) {
            List<Path> reports = results.filter(path -> path.toString().endsWith(".xml"))
                    .toList();
            assertEquals(1, reports.size(), "one nested test report: " + reports);
            String xml = Files.readString(reports.getFirst());
            assertTrue(xml.contains("nestedPasses"), "the nested test ran: " + xml);
        }
    }

    @Test
    void testFiltersMatchForwardSlashPathsOnEveryPlatform() {
        TestCommand.Filter filter = new TestCommand.Filter(
                List.of("src/test/java/demo/*"), List.of("**/Skip*"));
        assertTrue(filter.keeps("src\\test\\java\\demo\\Tests.java"),
                "Windows path separators normalize before glob matching");
        assertTrue(filter.keeps("src/test/java/demo/Tests.java"));
        assertFalse(filter.keeps("src/test/java/demo/SkipTests.java"));
    }

    @Test
    void aMissingManifestMeansNoFilters() {
        // the one case that stays silent: lock/build already say jeno.toml is missing
        assertTrue(TestCommand.Filter.from(dir).keeps("anything.java"));
    }

    @Test
    void aManifestThatCannotBeReadIsAnErrorNotAnEmptyFilter() throws IOException {
        Files.createDirectory(dir.resolve("jeno.toml"));  // exists, but is not a file

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> TestCommand.Filter.from(dir));

        assertTrue(error.getMessage().contains("cannot read"),
                "a broken manifest must not silently run every test, got: "
                        + error.getMessage());
    }

    @Test
    void twoRunsInTheSameProjectDoNotOverlap(@TempDir Path storeDir) throws Exception {
        project();
        Path marker = dir.resolve("marker.txt");
        Files.writeString(dir.resolve("src/test/java/demo/Tests.java"), """
            package demo;

            import com.jujin.jeno.test.JenoTest;

            public class Tests {
                @JenoTest
                void ok() throws Exception {
                    String marker = System.getProperty("probe.marker");
                    try (var out = new java.io.FileOutputStream(marker, true)) {
                        out.write((System.currentTimeMillis() + " start\\n").getBytes());
                        out.flush();
                        Thread.sleep(1200);
                        out.write((System.currentTimeMillis() + " end\\n").getBytes());
                    }
                }
            }
            """);
        lock();

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");
        try (var central = VendoredToolchain.start()) {
            String base = System.getProperty("jeno.central.base");
            Process first = run(dir, java, classpath, base, marker, dir.resolve("first.log"));
            Process second = run(dir, java, classpath, base, marker, dir.resolve("second.log"));

            int firstExit = first.waitFor();
            int secondExit = second.waitFor();
            assertEquals(0, firstExit, "first run exit " + firstExit + ":\n"
                    + read(dir.resolve("first.log")));
            assertEquals(0, secondExit, "second run exit " + secondExit + ":\n"
                    + read(dir.resolve("second.log")));
        }

        // two runs, each writing a start/end pair; serialized runs never overlap
        List<long[]> intervals = new ArrayList<>();
        long start = -1;
        for (String line : Files.readAllLines(marker)) {
            String[] parts = line.strip().split(" ");
            long at = Long.parseLong(parts[0]);
            if (parts[1].equals("start")) {
                start = at;
            } else {
                intervals.add(new long[]{start, at});
            }
        }
        assertEquals(2, intervals.size(), "both runs reached the fork: " + Files.readString(marker));
        long[] a = intervals.get(0);
        long[] b = intervals.get(1);
        assertTrue(a[1] <= b[0] || b[1] <= a[0],
                "the runs must not execute at the same time: " + Files.readString(marker));
    }

    private static Process run(Path projectDir, String java, String classpath, String centralBase,
                               Path marker, Path log) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath,
                "-Djeno.central.base=" + centralBase,
                // a scratch home: the child's store and lock files stay out of
                // the real ~/.jeno
                "-Duser.home=" + projectDir.resolve(".home"),
                "com.jujin.jeno.cli.Jeno", "test");
        builder.directory(projectDir.toFile());
        builder.environment().put("JAVA_TOOL_OPTIONS", "-Dprobe.marker=" + marker.toAbsolutePath());
        return builder.redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
    }

    private static String read(Path log) throws IOException {
        return Files.exists(log) ? Files.readString(log) : "(no log)";
    }

    private void project() throws IOException {
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "0.1.0"
            """);
    }

    @Test
    void projectOwnedJunitWithoutLauncherExplainsTheMissingRuntime(@TempDir Path storeDir)
            throws Exception {
        project();
        Files.writeString(dir.resolve("src/test/java/demo/JupiterTests.java"), """
            package demo;

            import org.junit.jupiter.api.Test;

            public class JupiterTests {
                @Test
                void ok() {}
            }
            """);
        lockWithoutLauncher(storeDir);

        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exit = new TestCommand(new ArtifactStore(storeDir), dir)
                    .execute(List.of("--json"));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }

        String message = err.toString(StandardCharsets.UTF_8);
        assertEquals(1, exit, out.toString(StandardCharsets.UTF_8) + message);
        assertTrue(message.contains("JUnit Jupiter tests need a complete JUnit runtime"),
                message);
        assertTrue(message.contains("junit-platform-launcher"), message);
        assertTrue(message.contains("junit-jupiter-engine"), message);
        assertTrue(message.contains("[deps-dev]"), message);
        assertTrue(message.contains("jeno lock"), message);
        assertFalse(message.contains("NoClassDefFoundError"), message);
    }

    @Test
    void jenoTestOnlySuiteStillRunsWithoutJunitLauncher(@TempDir Path storeDir)
            throws Exception {
        project();
        Files.writeString(dir.resolve("src/test/java/demo/Tests.java"), """
            package demo;

            import com.jujin.jeno.test.JenoTest;

            public class Tests {
                @JenoTest
                void ok() {}
            }
            """);
        lockWithoutLauncher(storeDir);

        assertEquals(0, new TestCommand(new ArtifactStore(storeDir), dir).execute(List.of()),
                "a project that only uses @JenoTest does not need the JUnit Platform launcher");
    }

    /**
     * Pins the JUnit compile/engine jars from vendor but deliberately omits
     * junit-platform-launcher, matching a project that only declared the
     * junit-jupiter aggregator in [deps-dev].
     */
    private void lockWithoutLauncher(Path storeDir) throws IOException {
        String[][] jars = {
                {"org.apiguardian:apiguardian-api", "1.1.2",
                        "org/apiguardian/apiguardian-api/1.1.2/apiguardian-api-1.1.2.jar"},
                {"org.opentest4j:opentest4j", "1.3.0",
                        "org/opentest4j/opentest4j/1.3.0/opentest4j-1.3.0.jar"},
                {"org.junit.jupiter:junit-jupiter-api", "6.1.3",
                        "org/junit/jupiter/junit-jupiter-api/6.1.3/junit-jupiter-api-6.1.3.jar"},
                {"org.junit.jupiter:junit-jupiter-engine", "6.1.3",
                        "org/junit/jupiter/junit-jupiter-engine/6.1.3/junit-jupiter-engine-6.1.3.jar"},
                {"org.junit.platform:junit-platform-commons", "6.1.3",
                        "org/junit/platform/junit-platform-commons/6.1.3/junit-platform-commons-6.1.3.jar"},
                {"org.junit.platform:junit-platform-engine", "6.1.3",
                        "org/junit/platform/junit-platform-engine/6.1.3/junit-platform-engine-6.1.3.jar"}
        };
        Files.createDirectories(storeDir);
        StringBuilder lock = new StringBuilder();
        for (String[] entry : jars) {
            Path jar = Path.of("vendor").resolve(entry[2]);
            String sha = ArtifactStore.sha256(jar);
            Path stored = storeDir.resolve(sha + ".jar");
            if (!Files.exists(stored)) {
                Files.copy(jar, stored);
            }
            lock.append("""
                [[artifacts]]
                id = "%s"
                version = "%s"
                source = "central"
                url = "https://repo.maven.apache.org/maven2/%s"
                sha256 = "%s"
                depth = 1
                scope = "dev"

                """.formatted(entry[0], entry[1], entry[2], sha));
        }
        Files.writeString(dir.resolve("jeno.lock"), lock.toString());
    }

    @Test
    void shippedToolchainIsSkippedWhenTheClosureDeclaresJUnit(@TempDir Path storeDir)
            throws Exception {
        Path runtime = dir.resolve("dist/lib/jeno.jar");
        Path shipped = dir.resolve("dist/lib/toolchain");
        Files.createDirectories(shipped);
        Path shippedJar = shipped.resolve("junit-jupiter-api-6.1.3.jar");
        Files.writeString(runtime, "launcher");
        Files.writeString(shippedJar, "toolchain");
        lock();

        TestCommand command = new TestCommand(new ArtifactStore(storeDir), dir, runtime);
        assertEquals(List.of(shippedJar), command.toolchainPaths(),
                "a distribution ships its toolchain when the closure has none");

        Files.writeString(dir.resolve("jeno.lock"), """
            [[artifacts]]
            id = "org.junit.jupiter:junit-jupiter-api"
            version = "6.1.3"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/org/junit/jupiter/junit-jupiter-api/6.1.3/junit-jupiter-api-6.1.3.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("c".repeat(64)));

        assertTrue(command.toolchainPaths().isEmpty(),
                "one id, one version: do not add a second JUnit API beside the locked one");
    }

    private void lock() throws IOException {
        Files.writeString(dir.resolve("jeno.lock"),
                LockFile.serialize(new ResolvedGraph(List.of(), List.of(), Map.of()),
                        url -> "e".repeat(64)));
    }
}
