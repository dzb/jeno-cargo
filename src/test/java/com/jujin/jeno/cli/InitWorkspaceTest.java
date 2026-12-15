package com.jujin.jeno.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code jeno init --ws} and the {@code jeno.ws.toml} reader. */
class InitWorkspaceTest {

    @TempDir
    Path dir;

    @Test
    void forceInitReplacesAManifestSymlinkInsteadOfWritingThroughIt() throws Exception {
        Path outside = Files.writeString(dir.resolve("outside.txt"), "secret");
        Files.createSymbolicLink(dir.resolve("jeno.toml"), outside);

        assertEquals(0, run(dir, "--force"), errors());

        assertFalse(Files.isSymbolicLink(dir.resolve("jeno.toml")));
        assertEquals("secret", Files.readString(outside),
                "the symlink target must not be overwritten");
        assertTrue(Files.readString(dir.resolve("jeno.toml")).contains("[project]"));
    }

    @Test
    void theScanFindsModulesTwoLevelsDownAndSkipsBuildOutput() throws Exception {
        module("libs/core");
        module("apps/web");
        module("target/ignored");
        module(".hidden/ignored");

        assertEquals(0, run(dir, "--ws"), errors());

        var workspace = Workspaces.read(dir).orElseThrow();
        assertEquals(List.of(dir.resolve("apps/web").toRealPath(),
                        dir.resolve("libs/core").toRealPath()),
                workspace.modules(), "sorted, build output skipped");
        String text = Files.readString(dir.resolve("jeno.ws.toml"));
        assertTrue(text.contains("modules = [\"apps/web\", \"libs/core\"]"), text);
    }

    @Test
    void explicitPathsAreWrittenAndABadOneBlocksTheFile() throws Exception {
        module("libs/core");
        module("apps/web");

        assertEquals(0, run(dir, "--ws", "apps/web", "libs/core"), errors());
        assertTrue(Files.readString(dir.resolve("jeno.ws.toml"))
                .contains("[\"apps/web\", \"libs/core\"]"), "kept free of topological guessing");

        Files.delete(dir.resolve("jeno.ws.toml"));
        Files.createDirectories(dir.resolve("empty/dir"));

        assertEquals(1, run(dir, "--ws", "apps/web", "empty/dir"), errors());
        assertFalse(Files.exists(dir.resolve("jeno.ws.toml")),
                "a bad path writes nothing at all");
    }

    @Test
    void aDirectoryWithManifestCannotBeTheWorkspaceRoot() throws Exception {
        module("");

        assertEquals(1, run(dir, "--ws"), errors());

        assertFalse(Files.exists(dir.resolve("jeno.ws.toml")));
    }

    @Test
    void anExistingFileNeedsForce() throws Exception {
        module("libs/core");
        Files.writeString(dir.resolve("jeno.ws.toml"), "# stale\n[ws]\nmodules = [\"old\"]\n");

        assertEquals(1, run(dir, "--ws"), errors());
        assertTrue(Files.readString(dir.resolve("jeno.ws.toml")).contains("old"),
                "without --force the file is untouched");

        assertEquals(0, run(dir, "--ws", "--force"), errors());
        assertFalse(Files.readString(dir.resolve("jeno.ws.toml")).contains("old"));
        assertEquals(1, Workspaces.read(dir).orElseThrow().modules().size());
    }

    @Test
    void aScanThatFindsNothingWritesNothing() throws Exception {
        Files.createDirectories(dir.resolve("src/main/java"));

        assertEquals(1, run(dir, "--ws"), errors());
        assertFalse(Files.exists(dir.resolve("jeno.ws.toml")));
    }

    @Test
    void aLegacyOldManifestIsNamedByTheScan() throws Exception {
        Path old = Files.createDirectories(dir.resolve("old-module"));
        Files.writeString(old.resolve("mjm.toml"), """
                [project]
                name = "old"
                version = "2.0.2"
                """);

        Result result = runCaptured(dir, "--ws");

        assertEquals(1, result.exit());
        assertFalse(Files.exists(dir.resolve("jeno.ws.toml")));
        assertTrue(result.err().contains("found legacy mjm.toml in: old-module"),
                result.err());
        assertTrue(result.err().contains("Jeno does not read mjm.toml"), result.err());
    }

    @Test
    void anExplicitLegacyModuleGetsTheMigrationHint() throws Exception {
        Path old = Files.createDirectories(dir.resolve("old-module"));
        Files.writeString(old.resolve("mjm.toml"), """
                [project]
                name = "old"
                version = "2.0.2"
                """);

        Result result = runCaptured(dir, "--ws", "old-module");

        assertEquals(1, result.exit());
        assertTrue(result.err().contains("has mjm.toml, not jeno.toml"), result.err());
        assertTrue(result.err().contains("Jeno does not read the old name"), result.err());
    }

    @Test
    void theReaderWalksUpAndValidatesWhatItFinds(@TempDir Path elsewhere) throws Exception {
        module("libs/core");
        assertEquals(0, run(dir, "--ws", "libs/core"), errors());
        Path deep = Files.createDirectories(dir.resolve("libs/core/src/main/java"));
        assertEquals(dir.resolve("libs/core").toRealPath(),
                Workspaces.read(deep).orElseThrow().modules().get(0),
                "the nearest file is used, from any directory below it");

        Path bare = Files.createDirectories(elsewhere.resolve("deep"));
        assertTrue(Workspaces.read(bare).isEmpty(), "no file means no workspace");

        // duplicate: two spellings of one directory
        Files.writeString(dir.resolve("jeno.ws.toml"),
                "[ws]\nmodules = [\"libs/core\", \"./libs/core\"]\n");
        assertThrows(Workspaces.WorkspaceException.class, () -> Workspaces.read(dir));

        // missing manifest
        Files.writeString(dir.resolve("jeno.ws.toml"), "[ws]\nmodules = [\"not-a-module\"]\n");
        Files.createDirectories(dir.resolve("not-a-module"));
        assertThrows(Workspaces.WorkspaceException.class, () -> Workspaces.read(dir));
    }

    @Test
    void aSymlinkedRouteIsNotCountedTwice() throws Exception {
        module("libs/core");
        Files.createSymbolicLink(dir.resolve("link"), dir.resolve("libs/core"));

        assertEquals(0, run(dir, "--ws", "libs/core", "link"), errors());

        assertEquals(1, Workspaces.read(dir).orElseThrow().modules().size(),
                "one real directory, one entry");
    }

    @Test
    void forceInitKeepsTheManifestsPermissions() throws Exception {
        boolean posix = java.nio.file.FileSystems.getDefault()
                .supportedFileAttributeViews().contains("posix");
        if (!posix) {
            return;  // no POSIX mode bits on this filesystem
        }
        Path manifest = Files.createDirectories(dir.resolve("perm-project")).resolve("jeno.toml");
        Files.writeString(manifest, "[project]\nname = \"old\"\nversion = \"0.1.0\"\n");
        var shared = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
        Files.setPosixFilePermissions(manifest, shared);

        assertEquals(0, run(dir.resolve("perm-project"), "--force"), errors());

        assertEquals(shared, Files.getPosixFilePermissions(manifest),
                "an atomic rewrite must not drop the manifest's permissions");
    }

    @Test
    void forceWorkspaceInitKeepsTheWorkspaceFilesPermissions() throws Exception {
        boolean posix = java.nio.file.FileSystems.getDefault()
                .supportedFileAttributeViews().contains("posix");
        if (!posix) {
            return;  // no POSIX mode bits on this filesystem
        }
        module("libs/core");
        Files.writeString(dir.resolve("jeno.ws.toml"),
                "[ws]\nmodules = [\"libs/core\"]\n");
        Path workspaceFile = dir.resolve("jeno.ws.toml");
        var shared = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
        Files.setPosixFilePermissions(workspaceFile, shared);

        assertEquals(0, run(dir, "--ws", "--force"), errors());

        assertEquals(shared, Files.getPosixFilePermissions(workspaceFile),
                "an atomic workspace rewrite must preserve the file's permissions");
    }

    @Test
    void anEmptyWorkspaceModuleListIsRejected() throws Exception {
        Path root = Files.createDirectories(dir.resolve("empty-ws"));
        Files.writeString(root.resolve("jeno.ws.toml"), "[ws]\nmodules = []\n");

        assertThrows(Workspaces.WorkspaceException.class, () -> Workspaces.read(root));
    }

    @Test
    void workspaceModulesCannotEscapeTheWorkspaceRoot() throws Exception {
        Path root = Files.createDirectories(dir.resolve("ws-root"));
        Path outside = Files.createDirectories(dir.resolve("outside-module"));
        Files.writeString(outside.resolve("jeno.toml"), """
                [project]
                name = "outside"
                version = "0.1.0"
                """);
        Files.writeString(root.resolve("jeno.ws.toml"),
                "[ws]\nmodules = [\"../outside-module\"]\n");
        assertThrows(Workspaces.WorkspaceException.class, () -> Workspaces.read(root));

        Files.writeString(root.resolve("jeno.ws.toml"),
                "[ws]\nmodules = [\"link\"]\n");
        Files.createSymbolicLink(root.resolve("link"), outside);
        assertThrows(Workspaces.WorkspaceException.class, () -> Workspaces.read(root),
                "a symlink inside the root must not escape it either");
    }

    // ------------------------------------------------------------------

    private void module(String relative) throws IOException {
        Path module = relative.isEmpty() ? dir : dir.resolve(relative);
        Files.createDirectories(module);
        String name = relative.isEmpty() ? "root"
                : relative.replaceAll("[^a-z0-9]+", "-");
        Files.writeString(module.resolve("jeno.toml"), """
            [project]
            name = "%s"
            version = "0.1.0"
            """.formatted(name));
        if (relative.isEmpty()) {
            Files.deleteIfExists(dir.resolve("jeno.ws.toml"));
        }
    }

    private static int run(Path projectDir, String... args) {
        return new InitCommand(projectDir).execute(List.of(args));
    }

    private static String errors() {
        PrintStream original = System.err;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(buffer, true, StandardCharsets.UTF_8));
            return buffer.toString(StandardCharsets.UTF_8);
        } finally {
            System.setErr(original);
        }
    }

    private static Result runCaptured(Path projectDir, String... args) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exit = new InitCommand(projectDir).execute(List.of(args));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8));
    }

    private record Result(int exit, String out, String err) {}

    @Test
    void jsonProjectInitReportsTheCreatedManifest() throws Exception {
        Result result = runCaptured(dir, "--json");

        assertEquals(0, result.exit(), result.err());
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(result.out());
        assertEquals("init", json.getString("command"));
        assertEquals("project", json.getString("mode"));
        assertEquals(false, json.getBoolean("overwritten"));
        assertEquals(dir.resolve("jeno.toml").toAbsolutePath().normalize().toString(),
                json.getString("file"));
        assertEquals(InitCommand.nameOf(dir), json.getObject("project").getString("name"));
        assertTrue(Files.exists(dir.resolve("jeno.toml")));
    }

    @Test
    void jsonWorkspaceInitReportsEveryModule() throws Exception {
        module("libs/core");
        module("apps/web");

        Result result = runCaptured(dir, "--ws", "--json");

        assertEquals(0, result.exit(), result.err());
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(result.out());
        assertEquals("workspace", json.getString("mode"));
        assertEquals(dir.resolve("jeno.ws.toml").toAbsolutePath().normalize().toString(),
                json.getString("file"));
        assertEquals(2, json.getInt("moduleCount"));
        assertEquals(java.util.Set.of("apps/web", "libs/core"),
                java.util.Set.copyOf(json.getArray("modules").toList().stream()
                        .map(String::valueOf).toList()));
    }

    @Test
    void aWorkspaceRootRefusesToBecomeAProject() throws Exception {
        module("mod");
        Files.writeString(dir.resolve("jeno.ws.toml"), """
            [ws]
            modules = ["mod"]
            """);

        assertEquals(1, run(dir), "plain init is refused");
        assertFalse(Files.exists(dir.resolve("jeno.toml")), "nothing is written");
        assertEquals(1, run(dir, "--pom"), "migration is refused too");
        assertFalse(Files.exists(dir.resolve("jeno.toml")));
        assertEquals(1, run(dir, "--force"), "--force does not override the guard");
        assertFalse(Files.exists(dir.resolve("jeno.toml")));

        assertEquals(0, run(dir, "--ws", "--force"), "init --ws still belongs here");
        assertFalse(Files.exists(dir.resolve("jeno.toml")));
    }
}
