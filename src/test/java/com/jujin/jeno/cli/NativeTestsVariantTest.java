package com.jujin.jeno.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.jeno.project.ProjectException;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.project.Requirement;
import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.resolve.Resolver;
import com.jujin.jeno.resolve.ResolvedGraph;
import com.jujin.jeno.resolve.Scope;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.Paths;
import com.jujin.jeno.store.StoreDescriptorSource;
import com.jujin.jeno.store.StorePomSource;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Native {@code :tests} companions end to end: package --test-jar produces the
 * jar, publish --test-jar writes it beside the main triple, and a consumer
 * declares {@code "<coordinate>:tests"} in [deps-dev] to get both the tests
 * jar and the implicit main jar on the test classpath.
 */
class NativeTestsVariantTest {

    @TempDir
    Path root;

    private ArtifactStore store;

    @BeforeEach
    void setUp() {
        ProjectLock.useRoot(root.resolve(".locks"));
        Paths.useForTesting(root.resolve("store"), root.resolve("sources"), root.resolve(".locks"));
        ArtifactLocations.useProjectRoot(root);
        store = new ArtifactStore(Paths.store());
    }

    @AfterEach
    void tearDown() {
        ProjectLock.useUserRoot();
        Paths.resetForTesting();
        ArtifactLocations.useProjectRoot(Path.of("").toAbsolutePath());
    }

    @Test
    void nativeTestsRequestsParseOnlyInDepsDev() {
        Requirement gh = ProjectReader.parseRequirement("widget:tests", "gh:acme/widget@v1.2.0");
        assertEquals("widget:tests", gh.id());
        assertEquals("tests", gh.classifier());
        assertTrue(gh.nativeTests());
        assertEquals("widget", gh.nativeCoordinate());
        assertEquals("widget", gh.mainCompanion().id());
        assertNull(gh.mainCompanion().classifier());

        Requirement grouped = ProjectReader.parseRequirement(
                "jujin8/widget:tests", "https://repo.example/@1.2.0");
        assertTrue(grouped.nativeTests());
        assertEquals("jujin8/widget", grouped.nativeCoordinate());

        // plain Maven group:artifact keys still parse as before
        Requirement maven = ProjectReader.parseRequirement("widget:tests", "1.2.3");
        assertEquals("widget:tests", maven.id());
        assertFalse(maven.nativeTests());
        assertNull(maven.classifier());

        ProjectException inDeps = org.junit.jupiter.api.Assertions.assertThrows(
                ProjectException.class, () -> ProjectReader.parse("""
                        [project]
                        name = "app"
                        version = "0.1.0"

                        [deps]
                        "widget:tests" = "gh:acme/widget@v1.2.0"
                        """));
        assertTrue(inDeps.getMessage().contains("[deps-dev]"), inDeps.getMessage());

        ProjectException badKey = org.junit.jupiter.api.Assertions.assertThrows(
                ProjectException.class, () -> ProjectReader.parseRequirement(
                        ":tests", "gh:acme/widget@v1.2.0"));
        assertTrue(badKey.getMessage().contains("group/name"), badKey.getMessage());

        ProjectException doubleColon = org.junit.jupiter.api.Assertions.assertThrows(
                ProjectException.class, () -> ProjectReader.parseRequirement(
                        "a:b:tests", "gh:acme/widget@v1.2.0"));
        assertTrue(doubleColon.getMessage().contains("group/name"), doubleColon.getMessage());
    }

    @Test
    void descriptorCannotDeclareNativeTestsVariant() {
        ProjectException error = org.junit.jupiter.api.Assertions.assertThrows(
                ProjectException.class, () -> com.jujin.jeno.project.DescriptorReader.parse("""
                        [project]
                        name = "widget"
                        version = "1.0.0"

                        [deps]
                        "widget:tests" = "gh:acme/widget@v1.0.0"
                        """, "widget", "1.0.0"));
        assertTrue(error.getMessage().contains("test-only"), error.getMessage());
        assertTrue(error.getMessage().contains("[deps-dev]"), error.getMessage());
    }

    @Test
    void resolverAddsNativeTestsJarAndImplicitMainCompanionFromGitHub() {
        String descriptor = """
                [project]
                name = "widget"
                group = "jujin8"
                version = "1.0.0"
                summary = "Widget helpers"
                """;
        String base = "https://github.com/acme/widget/releases/download/v1.0.0/";
        com.jujin.jeno.project.DescriptorSource descriptors = url ->
                url.startsWith(base) && url.endsWith("widget-1.0.0.jeno.toml") ? descriptor : null;
        ResolvedGraph graph = Resolver.resolve(ProjectReader.parse("""
                [project]
                name = "app"
                version = "0.1.0"

                [deps-dev]
                "jujin8/widget:tests" = "gh:acme/widget@v1.0.0"
                """), (g, a, v, baseUrl) -> null, descriptors);

        ResolvedGraph.ResolvedArtifact tests = graph.artifacts().stream()
                .filter(a -> a.id().equals("jujin8/widget:tests")).findFirst().orElseThrow();
        assertEquals("https://github.com/acme/widget/releases/download/v1.0.0/widget-1.0.0-tests.jar",
                tests.jarUrl());
        assertEquals("https://github.com/acme/widget/releases/download/v1.0.0/widget-1.0.0.jeno.toml",
                tests.metadataUrl());
        assertEquals(Scope.DEV, tests.scope());
        assertTrue(tests.declared());
        assertEquals(1, tests.depth());

        ResolvedGraph.ResolvedArtifact main = graph.artifacts().stream()
                .filter(a -> a.id().equals("jujin8/widget")).findFirst().orElseThrow();
        assertEquals("https://github.com/acme/widget/releases/download/v1.0.0/widget-1.0.0.jar",
                main.jarUrl());
        assertEquals(Scope.DEV, main.scope());
        assertFalse(main.declared(), "the main companion is implicit");
        assertEquals(1, main.depth(), "the companion sits beside the tests dependency, not below it");
        assertEquals(List.of("jujin8/widget"), graph.edges().get("jujin8/widget:tests"));
    }

    @Test
    void publishTestJarWritesCompanionAndConsumerRunsTestsAgainstIt() throws Exception {
        Path producer = root.resolve("producer");
        Files.createDirectories(producer.resolve("src/main/java/widget"));
        Files.createDirectories(producer.resolve("src/test/java/widget"));
        Files.writeString(producer.resolve("jeno.toml"), """
                [project]
                name = "widget"
                group = "jujin8"
                version = "0.1.0"
                summary = "Widget helpers"
                """);
        Files.writeString(producer.resolve("src/main/java/widget/Widget.java"),
                "package widget; public final class Widget { public static String value() { return \"main\"; } }");
        Files.writeString(producer.resolve("src/test/java/widget/TestSupport.java"),
                "package widget; public final class TestSupport { public static String msg() { return \"help:\" + Widget.value(); } }");

        LockService locks = new LockService(store, new StorePomSource(store),
                new StoreDescriptorSource(store));
        locks.refresh(producer);
        assertEquals(0, new BuildCommand(store, producer).execute(List.of()));
        try (var central = VendoredToolchain.start()) {
            assertEquals(0, new PackageCommand(store, producer).execute(List.of("--test-jar")),
                    "package --test-jar builds the main jar and the tests jar");
        }
        Path vendor = root.resolve("vendor");

        // without --test-jar the companion is not published and none of its files exist
        Result missing = run(producer, "--test-jar", "local:" + vendor);
        assertEquals(0, missing.exit(), missing.out() + missing.err());
        assertTrue(Files.exists(vendor.resolve("jujin8/widget/0.1.0/widget-0.1.0-tests.jar")));
        assertTrue(Files.exists(vendor.resolve("jujin8/widget/0.1.0/widget-0.1.0-tests.sha256")));
        String testsSha = Files.readString(
                vendor.resolve("jujin8/widget/0.1.0/widget-0.1.0-tests.sha256")).strip();
        assertEquals(ArtifactStore.sha256(
                        vendor.resolve("jujin8/widget/0.1.0/widget-0.1.0-tests.jar")), testsSha);

        Result tripleOnly = run(producer, "local:" + vendor);
        assertEquals(0, tripleOnly.exit(), tripleOnly.out() + tripleOnly.err());

        Result verify = runVerify(producer);
        assertEquals(0, verify.exit(), verify.out() + verify.err());
        assertTrue(verify.out().contains("tests companion is internally consistent"), verify.out());

        // consumer: tests variant in [deps-dev]
        Path app = root.resolve("app");
        Files.createDirectories(app.resolve("src/test/java/app"));
        Files.writeString(app.resolve("jeno.toml"), """
                [project]
                name = "app"
                version = "0.1.0"

                [repos.vendor]
                url = "../vendor"

                [deps-dev]
                "jujin8/widget:tests" = "vendor:0.1.0"
                """);
        locks.refresh(app);
        String lock = Files.readString(app.resolve("jeno.lock"));
        assertTrue(lock.contains("id = \"jujin8/widget:tests\""), lock);
        assertTrue(lock.contains("widget-0.1.0-tests.jar"), lock);
        assertTrue(lock.contains("id = \"jujin8/widget\""), lock);
        assertTrue(lock.contains("scope = \"dev\""), lock);
        assertFalse(lock.contains("scope = \"main\""), lock);

        var info = runJson(app, store, "info", "jujin8/widget:tests", "--json");
        assertEquals(0, info.exit(), info.err());
        var json = JsonUtils.parseObject(info.out());
        var artifact = json.getObject("artifact");
        assertEquals("jujin8", artifact.getString("group"));
        assertEquals("widget", artifact.getString("artifact"));
        assertEquals("tests", artifact.getString("classifier"));
        assertEquals("dev", json.getObject("context").getString("scope"));
        assertEquals("Widget helpers", json.getObject("descriptor").getString("summary"),
                "tests companion reuses the main descriptor as metadata");

        Result outdated = run(app, "outdated", "--dev", "--json");
        assertEquals(0, outdated.exit(), outdated.out() + outdated.err());

        Files.writeString(app.resolve("src/test/java/app/UseTest.java"), """
                package app;

                import com.jujin.jeno.test.JenoTest;
                import widget.TestSupport;
                import widget.Widget;

                public class UseTest {
                    @JenoTest
                    void usesSharedTestHelperAndMainJar() {
                        if (!"help:main".equals(TestSupport.msg())) {
                            throw new AssertionError("unexpected: " + TestSupport.msg());
                        }
                        if (!"main".equals(Widget.value())) {
                            throw new AssertionError("main jar missing");
                        }
                    }
                }
                """);
        try (var central = VendoredToolchain.start()) {
            Result test = run(app, "test");
            assertEquals(0, test.exit(), test.out() + test.err());
        }
        Result verifyApp = runVerify(app);
        assertEquals(0, verifyApp.exit(), verifyApp.out() + verifyApp.err());
    }

    @Test
    void publishTestJarPlansAndReportsCompanionArtifacts() throws Exception {
        Path project = root.resolve("proj");
        Files.createDirectories(project.resolve("target/dist"));
        Files.createDirectories(project.resolve("target/classes"));
        Files.writeString(project.resolve("jeno.toml"), """
                [project]
                name = "demo"
                version = "1.0.0"
                """);
        Files.writeString(project.resolve("target/dist/demo-1.0.0.jar"), "jar bytes");

        Result noTestsJar = run(project, "--test-jar");
        assertEquals(1, noTestsJar.exit());
        assertTrue(noTestsJar.err().contains("package --test-jar"), noTestsJar.err());

        Result planMissing = run(project, "--json", "--dry-run", "--test-jar");
        assertEquals(1, planMissing.exit());
        assertTrue(planMissing.out().contains("PUBLISH_PLAN_FAILED"), planMissing.out());

        Files.writeString(project.resolve("target/dist/demo-1.0.0-tests.jar"), "tests bytes");
        Result plan = run(project, "--json", "--dry-run", "--test-jar",
                "local:" + root.resolve("repo"));
        assertEquals(0, plan.exit(), plan.out() + plan.err());
        var json = JsonUtils.parseObject(plan.out());
        var artifacts = json.getArray("artifacts");
        assertEquals(5, artifacts.size());
        assertEquals("test-jar", artifacts.getObject(3).getString("kind"));
        assertEquals("test-sha256", artifacts.getObject(4).getString("kind"));
        assertTrue(artifacts.getObject(3).getString("url").endsWith("demo-1.0.0-tests.jar"));
        assertEquals(true, artifacts.getObject(4).getBoolean("wouldWrite"));

        Result published = run(project, "--json", "--test-jar");
        assertEquals(0, published.exit(), published.out() + published.err());
        assertTrue(Files.exists(project.resolve("target/dist/demo-1.0.0-tests.sha256")));
        var publishedJson = JsonUtils.parseObject(published.out());
        assertEquals(5, publishedJson.getArray("artifacts").size());
        assertEquals("test-sha256",
                publishedJson.getArray("artifacts").getObject(4).getString("kind"));
    }

    @Test
    void verifyChecksTestsCompanionDigestAndCompleteness() throws Exception {
        Path project = root.resolve("verify-proj");
        Files.createDirectories(project.resolve("target/dist"));
        Files.writeString(project.resolve("jeno.toml"), """
                [project]
                name = "demo"
                version = "0.1.0"
                """);
        Files.writeString(project.resolve("jeno.lock"), "# generated by Jeno\n");
        Path dist = project.resolve("target/dist");
        Path jar = dist.resolve("demo-0.1.0.jar");
        Files.writeString(jar, "built-jar");
        Files.writeString(dist.resolve("demo-0.1.0.jeno.toml"), """
                [project]
                name = "demo"
                version = "0.1.0"
                """);
        Files.writeString(dist.resolve("demo-0.1.0.sha256"), ArtifactStore.sha256(jar) + "\n");

        // package --test-jar present, publish --test-jar not yet run
        Files.writeString(dist.resolve("demo-0.1.0-tests.jar"), "tests");
        Result notPrepared = runVerify(project);
        assertEquals(0, notPrepared.exit(), notPrepared.out());
        assertTrue(notPrepared.out().contains("tests companion: not prepared"), notPrepared.out());

        // publish --test-jar sha mismatched
        Files.writeString(dist.resolve("demo-0.1.0-tests.sha256"), "0".repeat(64) + "\n");
        Result digest = runVerify(project);
        assertEquals(1, digest.exit());
        assertTrue(digest.out().contains("does not match"), digest.out());

        // correct digest
        Files.writeString(dist.resolve("demo-0.1.0-tests.sha256"),
                ArtifactStore.sha256(dist.resolve("demo-0.1.0-tests.jar")) + "\n");
        Result ok = runVerify(project);
        assertEquals(0, ok.exit(), ok.out());
        assertTrue(ok.out().contains("tests companion is internally consistent"), ok.out());

        // sha without jar is incomplete
        Files.delete(dist.resolve("demo-0.1.0-tests.jar"));
        Result incomplete = runVerify(project);
        assertEquals(1, incomplete.exit());
        assertTrue(incomplete.out().contains("tests companion is incomplete"), incomplete.out());
    }

    // ------------------------------------------------------------------

    private Result run(Path dir, String... args) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exit = switch (args[0]) {
                case "outdated" -> new OutdatedCommand(dir).execute(List.of(args).subList(1, args.length));
                case "test" -> new TestCommand(store, dir).execute(List.of(args).subList(1, args.length));
                default -> new PublishCommand(dir).execute(List.of(args));
            };
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8));
    }

    private Result runJson(Path dir, ArtifactStore s, String... args) {
        return runInfo(dir, s, args);
    }

    private Result runInfo(Path dir, ArtifactStore s, String... args) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exit = new InfoCommand(s, dir).execute(List.of(args).subList(1, args.length));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8));
    }

    private Result runVerify(Path dir) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exit = new VerifyCommand(store, dir).execute(List.of());
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8));
    }

    private record Result(int exit, String out, String err) {}
}
