package com.jujin.jeno.cli;

import com.jujin.jeno.store.ArtifactStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The decentralized release (DESIGN.md §7.2): one command, three files, no
 * credentials — and repo-bound dependencies are refused before they can
 * produce an unresolvable descriptor.
 */
class PublishTest {

    @TempDir
    Path dir;

    @Test
    void anOldDistAloneGetsTheMigrationHint() throws Exception {
        writeProject(dir);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Files.createDirectories(dir.resolve("dist"));
        Files.writeString(dir.resolve("dist/demo-1.0.0.jar"), "old deliverable");

        java.io.PrintStream original = System.err;
        var errors = new java.io.ByteArrayOutputStream();
        int exit;
        try {
            System.setErr(new java.io.PrintStream(errors, true,
                    java.nio.charset.StandardCharsets.UTF_8));
            exit = new PublishCommand(dir).execute(List.of());
        } finally {
            System.setErr(original);
        }

        String message = errors.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(1, exit);
        assertTrue(message.contains("deliverables moved to target/dist"), message);
        assertTrue(message.contains("rerun jeno package"), message);
    }

    @Test
    void publishGeneratesTheTriple() throws Exception {
        writeProject(dir);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");

        // publish uploads what package built — it never builds its own jar,
        // so the fixture provides a real jar where package would have put one
        Path dist = Files.createDirectories(dir.resolve("target/dist"));
        try (var out = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(dist.resolve("demo-1.0.0.jar")))) {
            out.putNextEntry(new java.util.zip.ZipEntry("demo/A.class"));
            out.write("class bytes".getBytes());
            out.closeEntry();
        }

        int exit = new PublishCommand(dir).execute(List.of());

        assertEquals(0, exit);
        Path jar = dir.resolve("target/dist/demo-1.0.0.jar");
        assertTrue(Files.exists(jar));
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            assertTrue(zip.getEntry("demo/A.class") != null, "the jar packs the build output");
        }
        String sha = Files.readString(dir.resolve("target/dist/demo-1.0.0.sha256")).strip();
        assertEquals(64, sha.length(), "the sha file holds the 64-hex digest");

        String descriptor = Files.readString(dir.resolve("target/dist/demo-1.0.0.jeno.toml"));
        assertTrue(descriptor.contains("name = \"demo\""));
        assertTrue(descriptor.contains("version = \"1.0.0\""));
        assertTrue(descriptor.contains("\"com.example:lib-a\" = \"1.0.0\""));
        assertTrue(descriptor.contains("\"mylib\" = \"gh:acme/mylib@v1.2.0\""),
                "native requirements round-trip with their tag");
        assertTrue(descriptor.contains("[deps-api]"),
                "API markers travel into the descriptor");
        assertTrue(descriptor.contains("\"com.example:lib-a\" = \"1.0.0\""),
                "the marker repeats the exact declaration");
        assertFalse(descriptor.contains("[repos]"), "a descriptor carries facts, not rules");

        // a target without a token triggers the upload path and fails —
        // the checklist is now printed only when no target is given
        assertEquals(1, new PublishCommand(dir).execute(
                        List.of("gh:acme/demo")),
                "a target without a token prompts for JENO_GITHUB_TOKEN");
    }

    @Test
    void publishingToALocalJenoRepositoryUpdatesTheArtifactIndex() throws Exception {
        writeProject(dir);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Path dist = Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dist.resolve("demo-1.0.0.jar"), "jar bytes");
        Path repo = dir.resolve("repo");

        int exit = new PublishCommand(dir).execute(List.of("local:" + repo));

        assertEquals(0, exit);
        Path indexFile = repo.resolve("demo/index.jeno.toml");
        assertTrue(Files.isRegularFile(indexFile), "publish writes the discovery index");
        JenoIndex.Index index = JenoIndex.parse(Files.readString(indexFile),
                "demo", indexFile.toString());
        assertEquals(java.util.List.of("1.0.0"), index.versions());
    }

    @Test
    void aGroupedProjectPublishesUnderItsNamespacePath() throws Exception {
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "widget"
            group = "com.acme"
            version = "1.2.0"
            """);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dir.resolve("target/dist/widget-1.2.0.jar"), "jar bytes");
        Path repo = dir.resolve("repo");

        assertEquals(0, new PublishCommand(dir).execute(List.of("local:" + repo)));

        Path artifact = repo.resolve("com/acme/widget/1.2.0/widget-1.2.0.jar");
        Path index = repo.resolve("com/acme/widget/index.jeno.toml");
        assertTrue(Files.isRegularFile(artifact), artifact.toString());
        assertTrue(Files.isRegularFile(index), index.toString());
        String descriptor = Files.readString(
                repo.resolve("com/acme/widget/1.2.0/widget-1.2.0.jeno.toml"));
        assertTrue(descriptor.contains("group = \"com.acme\""), descriptor);
    }

    @Test
    void aDeclaredJenoRepositoryNameIsAValidPublishTarget() throws Exception {
        writeProject(dir);
        Files.writeString(dir.resolve("jeno.toml"), Files.readString(dir.resolve("jeno.toml")) + """

            [repos.mine]
            type = "jeno"
            url = "%s"
            """.formatted(TestToml.escape(dir.resolve("named-repo"))));
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Path dist = Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dist.resolve("demo-1.0.0.jar"), "jar bytes");

        int exit = new PublishCommand(dir).execute(List.of("mine"));

        assertEquals(0, exit);
        assertTrue(Files.isRegularFile(
                dir.resolve("named-repo/demo/1.0.0/demo-1.0.0.jar")));
        assertTrue(Files.isRegularFile(
                dir.resolve("named-repo/demo/index.jeno.toml")));
    }

    @Test
    void jsonDryRunPlansTheTripleWithoutWritingIt() throws Exception {
        writeProject(dir);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Path dist = Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dist.resolve("demo-1.0.0.jar"), "jar bytes");

        Result result = publishJson("--json", "--dry-run");

        assertEquals(0, result.exit());
        assertFalse(Files.exists(dist.resolve("demo-1.0.0.jeno.toml")),
                "dry-run never writes the descriptor");
        assertFalse(Files.exists(dist.resolve("demo-1.0.0.sha256")),
                "dry-run never writes the checksum");
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(result.out());
        assertEquals("publish", json.getString("command"));
        assertEquals(true, json.getBoolean("dryRun"));
        assertEquals(false, json.getBoolean("uploaded"));
        assertEquals(3, json.getArray("artifacts").size());
        assertEquals("descriptor", json.getArray("artifacts").getObject(1).getString("kind"));
        assertEquals(true, json.getArray("artifacts").getObject(1).getBoolean("wouldWrite"));
    }

    @Test
    void jsonDryRunPlanFailureCarriesDryRunTrue() throws Exception {
        writeProject(dir);

        Result result = publishJson("--json", "--dry-run",
                "local:" + dir.resolve("repo"));

        assertEquals(1, result.exit());
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(result.out());
        assertEquals(true, json.getBoolean("dryRun"));
        assertEquals("PUBLISH_PLAN_FAILED",
                json.getArray("diagnostics").getObject(0).getString("code"));
    }

    @Test
    void jsonPrivateLanDryRunCarriesThePlainHttpWarning() throws Exception {
        writeProject(dir);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Path dist = Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dist.resolve("demo-1.0.0.jar"), "jar bytes");

        Result result = publishJson("--json", "--dry-run",
                "http://192.168.1.39:18080/upload/");

        assertEquals(0, result.exit(), result.err());
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(result.out());
        assertEquals("PLAIN_HTTP_INSECURE",
                json.getArray("diagnostics").getObject(0).getString("code"));
        assertEquals("warning",
                json.getArray("diagnostics").getObject(0).getString("severity"));
        assertFalse(Files.exists(dist.resolve("demo-1.0.0.jeno.toml")),
                "the warning path is still a side-effect-free dry-run");
    }

    @Test
    void jsonPublishReportsTheWrittenTriple() throws Exception {
        writeProject(dir);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Path dist = Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dist.resolve("demo-1.0.0.jar"), "jar bytes");

        Result result = publishJson("--json");

        assertEquals(0, result.exit());
        assertTrue(Files.exists(dist.resolve("demo-1.0.0.jeno.toml")));
        assertTrue(Files.exists(dist.resolve("demo-1.0.0.sha256")));
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(result.out());
        assertEquals(false, json.getBoolean("dryRun"));
        assertEquals(false, json.getBoolean("uploaded"));
        var artifacts = json.getArray("artifacts");
        assertEquals(3, artifacts.size());
        assertTrue(artifacts.getObject(1).getString("sha256").matches("[0-9a-f]{64}"));
    }

    @Test
    void jsonRemotePublishUnderOfflineIsRefusedBeforeUpload() throws Exception {
        writeProject(dir);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dir.resolve("target/dist/demo-1.0.0.jar"), "jar bytes");
        ArtifactStore.goOffline();
        try {
            Result result = publishJson("--json", "gh:acme/demo");
            assertEquals(2, result.exit());
            var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(result.out());
            assertEquals("OFFLINE_FORBIDDEN",
                    json.getArray("diagnostics").getObject(0).getString("code"));
        } finally {
            resetOffline();
        }
    }

    @Test
    void aNetworkMavenRepositoryDependencyBecomesAnAbsoluteMavenSource() throws Exception {
        writeProject(dir);
        Files.createDirectories(dir.resolve("target/classes"));
        Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dir.resolve("target/dist/demo-1.0.0.jar"), "jar bytes");
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [repos.corp]
            type = "maven"
            url = "https://nexus.corp.internal/repository/maven/"

            [deps]
            "com.corp:internal" = "corp:2.1.0"
            """);

        int exit = new PublishCommand(dir).execute(List.of());

        assertEquals(0, exit);
        String descriptor = Files.readString(dir.resolve("target/dist/demo-1.0.0.jeno.toml"));
        assertTrue(descriptor.contains(
                "\"com.corp:internal\" = \"maven:https://nexus.corp.internal/repository/maven/@2.1.0\""),
                descriptor);
    }

    @Test
    void buildOutputIsRequired() throws Exception {
        writeProject(dir);
        int exit = new PublishCommand(dir).execute(List.of());
        assertEquals(1, exit, "publish packs the build output; no build, no publish");
    }

    @Test
    void aMalformedGhTargetFailsBeforeWritingTheTriple() throws Exception {
        writeProject(dir);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Path dist = Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dist.resolve("demo-1.0.0.jar"), "jar bytes");

        int exit = new PublishCommand(dir).execute(List.of("gh:owner/extra/repo"));

        assertEquals(1, exit);
        assertFalse(Files.exists(dist.resolve("demo-1.0.0.jeno.toml")),
                "the target is validated before any local artifact is written");
        assertFalse(Files.exists(dist.resolve("demo-1.0.0.sha256")));
    }

    @Test
    void publishRejectsANonSemverVersionBeforeWritingTheTriple() throws Exception {
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0"
            """);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Path dist = Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dist.resolve("demo-1.0.jar"), "jar bytes");

        int exit = new PublishCommand(dir).execute(List.of());

        assertEquals(1, exit);
        assertFalse(Files.exists(dist.resolve("demo-1.0.jeno.toml")),
                "validation happens before the descriptor is written");
        assertFalse(Files.exists(dist.resolve("demo-1.0.sha256")),
                "validation happens before the checksum is written");
    }

    @Test
    void jsonDryRunAlsoRejectsANonSemverVersion() throws Exception {
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0"
            """);
        Files.createDirectories(dir.resolve("target/classes/demo"));
        Files.writeString(dir.resolve("target/classes/demo/A.class"), "class bytes");
        Path dist = Files.createDirectories(dir.resolve("target/dist"));
        Files.writeString(dist.resolve("demo-1.0.jar"), "jar bytes");

        Result result = publishJson("--json", "--dry-run");

        assertEquals(1, result.exit());
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(result.out());
        assertEquals("PUBLISH_PLAN_FAILED",
                json.getArray("diagnostics").getObject(0).getString("code"));
    }

    private static void writeProject(Path dir) throws IOException {
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            mylib = "gh:acme/mylib@v1.2.0"

            [deps-api]
            "com.example:lib-a" = "1.0.0"
            """);
    }
    private Result publishJson(String... args) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exit = new PublishCommand(dir).execute(List.of(args));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8));
    }

    private static void resetOffline() {
        try {
            var field = ArtifactStore.class.getDeclaredField("offline");
            field.setAccessible(true);
            field.set(null, false);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private record Result(int exit, String out, String err) {}

}
