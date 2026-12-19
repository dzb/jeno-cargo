package com.jujin.jeno.cli;

import com.jujin.jeno.store.ArtifactStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The root directory runs each module, in dependency order, with a header each. */
class WorkspaceOrchestrationTest {

    @TempDir
    Path root;

    private ArtifactStore store;
    private Path core;
    private Path web;

    @BeforeEach
    void setUp() throws Exception {
        com.jujin.jeno.store.Paths.useForTesting(root.resolve(".cache/store"),
                root.resolve(".cache/sources"), root.resolve(".locks"));
        ProjectLock.useRoot(root.resolve(".locks"));
        com.jujin.jeno.resolve.ArtifactLocations.useProjectRoot(root);

        core = root.resolve("libs/core");
        web = root.resolve("apps/web");
        module(core, "core", "com.example", "1.0.0",
                """
                package core;

                public final class Core {
                    public static String message() {
                        return "from-local-core";
                    }
                }
                """, null);
        module(web, "web", "com.example", "0.1.0",
                """
                package web;

                public final class Main {
                    public static void main(String[] args) throws Exception {
                        java.nio.file.Files.writeString(
                                java.nio.file.Path.of("run-proof.txt"), core.Core.message());
                    }
                }
                """, "com.example/core");
        appendTo(web.resolve("jeno.toml"), """

            [repos.local]
            type = "jeno"
            url = "../../vendor"
            """);
        nativeVendor(root.resolve("vendor"), "com.example", "core", "1.0.0", "core-bytes");
        writeLock(core, "");
        writeLock(web, """
            [[artifacts]]
            id = "com.example/core"
            version = "1.0.0"
            source = "local:../../vendor"
            url = "file:../../vendor/com/example/core/1.0.0/core-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("c".repeat(64)));
        // deliberately the wrong order: the dependency must still come first
        Files.writeString(root.resolve("jeno.ws.toml"), """
            [ws]
            modules = ["apps/web", "libs/core"]
            """);
        store = new ArtifactStore(root.resolve(".cache/store"));
    }

    @AfterEach
    void tearDown() throws IOException {
        restore(core.resolve("target"));
        ProjectLock.useUserRoot();
        com.jujin.jeno.store.Paths.resetForTesting();
        com.jujin.jeno.resolve.ArtifactLocations.useProjectRoot(Path.of("").toAbsolutePath());
    }

    @Test
    void jobsRunsIndependentModulesInParallelAndBuildsBoth() throws Exception {
        Path tools = root.resolve("tools/util");
        module(tools, "util", "com.example", "1.0.0",
                "package util; public final class Main {}", null);
        writeLock(tools, "");
        Files.writeString(root.resolve("jeno.ws.toml"), """
            [ws]
            modules = ["libs/core", "tools/util"]
            """);

        java.util.concurrent.atomic.AtomicInteger active = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
        int code = WorkspaceRun.orchestrate(root, List.of("--jobs", "2"), "built", true,
                (dir, rest) -> {
                    int now = active.incrementAndGet();
                    peak.accumulateAndGet(now, Math::max);
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return 1;
                    } finally {
                        active.decrementAndGet();
                    }
                    System.out.println("module-done");
                    return 0;
                });
        assertEquals(0, code);
        assertTrue(peak.get() >= 2, "two independent modules run concurrently");

        Result result = run(root, new BuildCommand(store, root), List.of("--jobs", "2"));
        assertEquals(0, result.exit(), result.err());
        assertTrue(result.out().contains("built: 2, failed: 0"), result.out());
        assertTrue(Files.isRegularFile(core.resolve("target/classes/core/Core.class")));
        assertTrue(Files.isRegularFile(tools.resolve("target/classes/util/Main.class")));

        WorkspaceRun.Run parsed = WorkspaceRun.root(root,
                List.of("--jobs=2", "--module=libs/core"));
        assertEquals(2, parsed.jobs());
        org.junit.jupiter.api.Assertions.assertThrows(Workspaces.UsageException.class,
                () -> WorkspaceRun.root(root, List.of("--jobs", "0")));
    }

    @Test
    void workspaceTasksRunFromTheRootWithEnvAndArguments() throws Exception {
        Files.writeString(root.resolve("jeno.ws.toml"), """
            [ws]
            modules = ["libs/core", "apps/web"]

            [ws.tasks]
            verify = "echo $1 > task-arg.txt && printenv JENO_WS_ROOT > task-root.txt && printenv JENO_WS_FILE > task-file.txt"
            """);
        RunCommand runCommand = new RunCommand(store, root);

        Result result = run(root, runCommand, List.of("verify", "arg-one"));

        assertEquals(0, result.exit(), result.err());
        assertEquals("arg-one", Files.readString(root.resolve("task-arg.txt")).strip());
        assertEquals(root.toRealPath().toString(),
                Path.of(Files.readString(root.resolve("task-root.txt")).strip()).toRealPath()
                        .toString());
        assertEquals(root.resolve("jeno.ws.toml").toRealPath(),
                Path.of(Files.readString(root.resolve("task-file.txt")).strip()).toRealPath());

        Result unknown = run(root, new RunCommand(store, root), List.of("no-such-task"));
        assertEquals(2, unknown.exit());
        assertTrue(unknown.err().contains("verify"), unknown.err());
    }

    @Test
    void theRootBuildsDependenciesFirstDespiteTheFileOrder() {
        Result result = run(root, new BuildCommand(store, root), List.of());

        assertEquals(0, result.exit());
        int coreHeader = result.out().indexOf("libs/core\n");
        int webHeader = result.out().indexOf("apps/web\n");
        assertTrue(coreHeader >= 0 && webHeader > coreHeader,
                "dependency header comes first: " + result.out());
        assertTrue(result.out().contains("built: 2, failed: 0"), result.out());
        assertTrue(Files.isRegularFile(core.resolve("target/classes/core/Core.class")));
        assertTrue(Files.isRegularFile(web.resolve("target/classes/web/Main.class")));
    }

    @Test
    void topologicalOrderHandlesManyChainedModules(@TempDir Path many) throws Exception {
        int count = 120;
        List<String> listed = new java.util.ArrayList<>();
        for (int i = count - 1; i >= 0; i--) {
            Path module = many.resolve("mod-" + i);
            Files.createDirectories(module);
            String deps = i == 0 ? "" : """

                [repos.r]
                type = "jeno"
                url = "vendor"

                [deps]
                "com.example/mod-%d" = "r:0.1.0"
                """.formatted(i - 1);
            Files.writeString(module.resolve("jeno.toml"), """
                [project]
                name = "mod-%d"
                group = "com.example"
                version = "0.1.0"
                """.formatted(i) + deps);
            listed.add("\"mod-" + i + "\"");
        }
        Files.writeString(many.resolve("jeno.ws.toml"), """
            [ws]
            modules = [%s]
            """.formatted(String.join(", ", listed)));

        Workspaces.Workspace workspace = Workspaces.parse(many, many.resolve("jeno.ws.toml"));
        List<Path> ordered = Workspaces.topological(workspace);

        assertEquals(count, ordered.size());
        for (int i = 0; i < count; i++) {
            assertEquals(many.resolve("mod-" + i).toRealPath(), ordered.get(i),
                    "dependency mod-" + i + " must precede mod-" + (i + 1));
        }
    }

    @Test
    void aDependencyCycleIsNamedNotLooped() throws Exception {
        appendTo(core.resolve("jeno.toml"), """

            [repos.local]
            type = "jeno"
            url = "../../vendor"

            [deps]
            "com.example/web" = "local:0.1.0"
            """);

        Result result = run(root, new BuildCommand(store, root), List.of());

        assertEquals(1, result.exit());
        assertTrue(result.err().contains("cycle"), result.err());
        assertTrue(result.err().contains("libs/core") && result.err().contains("apps/web"),
                "the cycle names both ends: " + result.err());
    }

    @Test
    void moduleSelectsOneModuleOnly() {
        Result result = run(root, new BuildCommand(store, root),
                List.of("--module", "libs/core"));

        assertEquals(0, result.exit());
        assertTrue(result.out().contains("libs/core\n"), result.out());
        assertFalse(result.out().contains("apps/web"), "only the named module ran: " + result.out());
        assertTrue(result.out().contains("built: 1, failed: 0"), result.out());
    }

    @Test
    void aFailingTestModuleDoesNotStopTheOthers() throws Exception {
        Files.delete(core.resolve("jeno.lock"));  // core fails at its first check

        Result result = run(root, new TestCommand(store, root), List.of());

        assertEquals(1, result.exit());
        assertTrue(result.out().contains("apps/web"), "the later module still ran: " + result.out());
        assertTrue(result.out().contains("failed modules: libs/core"), result.out());
        assertTrue(result.out().contains("modules: 1, failed: 1"), result.out());
    }

    @Test
    void aTargetThatCannotBeRemovedDoesNotStopTheOthers() throws Exception {
        Files.createDirectories(core.resolve("target/classes"));
        Files.createDirectories(web.resolve("target/classes"));
        // Workspaces record modules by real path (macOS /var -> /private/var),
        // so the detector must compare against the same canonical spelling.
        Path coreTarget = core.toRealPath().resolve("target");
        CleanCommand.useMountDetector(tree -> tree.toAbsolutePath().normalize()
                .startsWith(coreTarget) ? List.of(tree) : List.of());
        Result result;
        try {
            result = run(root, new CleanCommand(root), List.of());
        } finally {
            CleanCommand.useKernelMountDetector();
        }

        assertEquals(1, result.exit(), result.out() + result.err());
        assertTrue(Files.exists(coreTarget), "the refused module keeps its output");
        assertFalse(Files.exists(web.resolve("target")), "the later module was cleaned");
        assertTrue(result.out().contains("failed modules: libs/core"), result.out());
    }

    @Test
    void runAtTheRootDemandsAModule() {
        Result bare = run(root, new RunCommand(store, root), List.of());

        assertEquals(2, bare.exit());
        assertTrue(bare.err().contains("this directory is a workspace root — say which module:"),
                bare.err());

        Result built = run(root, new BuildCommand(store, root), List.of());
        assertEquals(0, built.exit(), built.out() + built.err());

        Result selected = run(root, new RunCommand(store, root),
                List.of("--module", "apps/web", "web.Main"));

        assertEquals(0, selected.exit(), selected.out() + selected.err());
        try {
            assertEquals("from-local-core",
                    Files.readString(web.resolve("run-proof.txt")).strip());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void withoutAWorkspaceFileNothingChanges(@TempDir Path plain) throws Exception {
        Files.writeString(plain.resolve("jeno.toml"), """
            [project]
            name = "solo"
            version = "0.1.0"
            """);
        Files.createDirectories(plain.resolve("src/main/java/solo"));
        Files.writeString(plain.resolve("src/main/java/solo/App.java"), """
            package solo;

            public final class App {
                public static void main(String[] args) {
                }
            }
            """);
        Files.writeString(plain.resolve("jeno.lock"),
                "# generated by Jeno — commit to version control, do not edit by hand\n");

        Result result = run(plain, new BuildCommand(store, plain), List.of());

        assertEquals(0, result.exit());
        assertEquals("compiled 1 source file(s) into " + plain.resolve("target/classes") + "\n",
                result.out(), "no header, no summary, exactly the old line");
    }

    // ------------------------------------------------------------------

    private void module(Path dir, String name, String group, String version, String source,
                        String dependency) throws IOException {
        StringBuilder toml = new StringBuilder("[project]\n")
                .append("name = \"").append(name).append("\"\n");
        if (group != null) {
            toml.append("group = \"").append(group).append("\"\n");
        }
        toml.append("version = \"").append(version).append("\"\n");
        if (dependency != null) {
            toml.append("\n[deps]\n\"").append(dependency)
                    .append("\" = \"local:1.0.0\"\n");
        }
        Files.createDirectories(dir.resolve("src/main/java"));
        Files.writeString(dir.resolve("jeno.toml"), toml.toString());
        String packageName = name;
        Files.createDirectories(dir.resolve("src/main/java/" + packageName));
        Files.writeString(dir.resolve("src/main/java/" + packageName + "/"
                + (name.equals("core") ? "Core" : "Main") + ".java"), source);
    }

    private static void nativeVendor(Path base, String group, String artifact, String version,
                                     String jarBytes) throws IOException {
        Path dir = base.resolve(group.replace('.', '/')).resolve(artifact).resolve(version);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(artifact + "-" + version + ".jeno.toml"), """
            [project]
            name = "%s"
            group = "%s"
            version = "%s"
            """.formatted(artifact, group, version));
        Files.write(dir.resolve(artifact + "-" + version + ".jar"),
                jarBytes.getBytes(StandardCharsets.UTF_8));
    }

    private static void appendTo(Path file, String text) throws IOException {
        Files.writeString(file, Files.readString(file) + text);
    }

    private static void writeLock(Path dir, String rows) throws IOException {
        Files.writeString(dir.resolve("jeno.lock"),
                "# generated by Jeno — commit to version control, do not edit by hand\n"
                        + "# jeno-lockfile-version: 4\n" + rows);
    }

    private static void restore(Path target) {
        if (!Files.exists(target)) {
            return;
        }
        try {
            com.jujin.jeno.store.PosixPermissions.trySet(target,
                    PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (IOException ignored) {
            // best effort: the temp dir cleanup will report the real problem
        }
    }

    private static Result run(Path dir, Command command, List<String> args) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exit = command.execute(args);
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return new Result(exit,
                out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"),
                err.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
    }

    private record Result(int exit, String out, String err) {}
}
