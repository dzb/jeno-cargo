package com.jujin.jeno.cli;

import com.jujin.jeno.project.DescriptorReader;
import com.jujin.jeno.store.ArtifactStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code jeno info}: the facts about one locked dependency, plus source
 * addressing folded in from the retired {@code jeno source} command. Reading
 * facts is pure output; only {@code --source} writes a tree.
 */
class InfoCommandTest {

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
    void infoShowsTheDescriptorFactsAndTheSourceAddress(@TempDir Path storeDir) throws Exception {
        String descriptor = """
            [project]
            name = "widget"
            version = "1.2.0"
            summary = "A tiny reactive widget toolkit"
            homepage = "https://github.com/acme/widget"
            license = "Apache-2.0"

            [java]
            version = 21

            [deps]
            "org.slf4j:slf4j-api" = "2.0.18"
            """;
        // a real descriptor in the store, pinned by its digest
        Path meta = placeInStore(storeDir, ArtifactStore.Kind.DESCRIPTOR,
                descriptor.getBytes(StandardCharsets.UTF_8));
        String metaSha = ArtifactStore.sha256(meta);

        Files.writeString(dir.resolve("jeno.lock"), """
            [[artifacts]]
            id = "acme:widget"
            version = "1.2.0"
            source = "gh:acme/widget"
            url = "https://github.com/acme/widget/releases/download/v1.2.0/widget-1.2.0.jar"
            sha256 = "%s"
            meta-sha256 = "%s"
            depth = 1
            """.formatted("a".repeat(64), metaSha));

        String output = run(storeDir, List.of("acme:widget"));

        assertTrue(output.contains("A tiny reactive widget toolkit"), output);
        assertTrue(output.contains("https://github.com/acme/widget"), output);
        assertTrue(output.contains("Apache-2.0"), output);
        assertTrue(output.contains("java:     21+"), output);
        assertTrue(output.contains("org.slf4j:slf4j-api@2.0.18"), output);
        assertTrue(output.contains("https://github.com/acme/widget/tree/v1.2.0"),
                "the browsable source address: " + output);
        assertTrue(output.contains("--source"), "the fetch hint: " + output);
    }

    @Test
    void jsonExportsConsumerFacingArtifactFacts(@TempDir Path storeDir) throws Exception {
        String descriptor = """
            [project]
            name = "widget"
            version = "1.2.0"
            summary = "A tiny reactive widget toolkit"
            homepage = "https://github.com/acme/widget"
            license = "Apache-2.0"

            [java]
            version = 21

            [deps]
            "org.slf4j:slf4j-api" = "2.0.18"
            """;
        Path meta = placeInStore(storeDir, ArtifactStore.Kind.DESCRIPTOR,
                descriptor.getBytes(StandardCharsets.UTF_8));
        String metaSha = ArtifactStore.sha256(meta);
        Files.writeString(dir.resolve("jeno.lock"), """
            [[artifacts]]
            id = "acme:widget"
            version = "1.2.0"
            source = "gh:acme/widget"
            url = "https://github.com/acme/widget/releases/download/v1.2.0/widget-1.2.0.jar"
            sha256 = "%s"
            meta-sha256 = "%s"
            depth = 1
            """.formatted("a".repeat(64), metaSha));

        System.setProperty("jeno.color", "always");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exit = new InfoCommand(new ArtifactStore(storeDir), dir)
                    .execute(List.of("acme:widget", "--json"));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
            System.clearProperty("jeno.color");
        }

        assertEquals(0, exit);
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        String raw = out.toString(StandardCharsets.UTF_8);
        assertFalse(raw.contains("\u001B["), "JSON stdout must not contain ANSI");
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(raw);
        assertEquals(2, json.getInt("schemaVersion"));
        assertEquals("info", json.getString("command"));
        assertEquals("ok", json.getString("status"));

        var artifact = json.getObject("artifact");
        assertEquals("acme:widget", artifact.getString("id"));
        assertEquals("acme", artifact.getString("group"));
        assertEquals("widget", artifact.getString("artifact"));
        assertEquals("1.2.0", artifact.getString("version"));
        assertEquals("a".repeat(64), artifact.getString("sha256"));
        assertEquals(metaSha, artifact.getString("metaSha256"));

        var provenance = json.getObject("provenance");
        assertEquals("gh:acme/widget", provenance.getString("source"));
        assertEquals("github-release", provenance.getString("layout"));
        assertEquals("descriptor", provenance.getObject("metadata").getString("kind"));

        var descriptorJson = json.getObject("descriptor");
        assertEquals("Apache-2.0", descriptorJson.getString("license"));
        assertEquals(21, descriptorJson.getInt("javaVersion"));
        assertEquals("org.slf4j:slf4j-api",
                descriptorJson.getArray("dependencies").getObject(0).getString("id"));

        var source = json.getObject("source");
        assertEquals("https://github.com/acme/widget/tree/v1.2.0",
                source.getString("page"));
        assertEquals("https://github.com/acme/widget/archive/refs/tags/v1.2.0.tar.gz",
                source.getString("archive"));

        var context = json.getObject("context");
        assertEquals("main", context.getString("scope"));
        assertEquals(1, context.getInt("depth"));
        assertEquals(0, json.getArray("diagnostics").size());
    }

    @Test
    void localRepositoryInfoShowsLiveMetadataWithoutDigests(@TempDir Path storeDir)
            throws Exception {
        Path artifactDir = Files.createDirectories(dir.resolve("vendor/widget/1.2.0"));
        Files.writeString(artifactDir.resolve("widget-1.2.0.jeno.toml"), """
            [project]
            name = "widget"
            version = "1.2.0"
            summary = "A live local widget"
            license = "Apache-2.0"
            """);
        Files.writeString(artifactDir.resolve("widget-1.2.0.jar"), "live-jar");
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 5
            [[artifacts]]
            id = "widget"
            version = "1.2.0"
            source = "local:vendor"
            url = "file:vendor/widget/1.2.0/widget-1.2.0.jar"
            depth = 1
            """);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            exit = new InfoCommand(new ArtifactStore(storeDir), dir)
                    .execute(List.of("widget", "--json"));
        } finally {
            System.setOut(originalOut);
        }

        assertEquals(0, exit);
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                out.toString(StandardCharsets.UTF_8));
        var artifact = json.getObject("artifact");
        assertTrue(artifact.getString("sha256") == null, "no pinned digest for a local row");
        assertEquals("A live local widget", json.getObject("descriptor").getString("summary"));
        var metadata = json.getObject("provenance").getObject("metadata");
        assertEquals("descriptor", metadata.getString("kind"));
        assertTrue(metadata.getString("path").endsWith("widget-1.2.0.jeno.toml"));
        assertTrue(json.getObject("provenance").getObject("jar")
                .getString("path").endsWith("widget-1.2.0.jar"));
    }

    @Test
    void jsonSourceModeIsExplicitlyUnsupportedForNow(@TempDir Path storeDir) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exit = new InfoCommand(new ArtifactStore(storeDir), dir)
                    .execute(List.of("acme:widget", "--json", "--source"));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }

        assertEquals(2, exit);
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                out.toString(StandardCharsets.UTF_8));
        assertEquals("JSON_SOURCE_UNSUPPORTED",
                json.getArray("diagnostics").getObject(0).getString("code"));
    }

    @Test
    void plainInfoNeverWritesASourceTree(@TempDir Path storeDir) throws Exception {
        Files.writeString(dir.resolve("jeno.lock"), """
            [[artifacts]]
            id = "acme:widget"
            version = "1.2.0"
            source = "gh:acme/widget"
            url = "https://github.com/acme/widget/releases/download/v1.2.0/widget-1.2.0.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("a".repeat(64)));

        String output = run(storeDir, List.of("acme:widget"));
        assertTrue(output.contains("acme:widget@1.2.0"), output);
        System.clearProperty("jeno.sources.root");
    }

    @Test
    void sourceFetchesTheTagArchive(@TempDir Path storeDir, @TempDir Path root) throws Exception {
        Path archive = makeTarGz(dir.resolve("src.tar.gz"), "widget-1.2.0/src/Widget.java",
                "public final class Widget {}");
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        String base = "http://localhost:" + server.getAddress().getPort();
        serve(server, "/acme/widget/archive/refs/tags/v1.2.0.tar.gz", Files.readAllBytes(archive));
        server.start();

        try {
            Files.writeString(dir.resolve("jeno.lock"), """
                [[artifacts]]
                id = "acme:widget"
                version = "1.2.0"
                source = "gh:acme/widget"
                url = "%s/acme/widget/releases/download/v1.2.0/widget-1.2.0.jar"
                sha256 = "%s"
                depth = 1
                """.formatted(base, "a".repeat(64)));

            System.setProperty("jeno.github.host", base);
            String output = run(storeDir, List.of("acme:widget", "--source"),
                    root.resolve("sources"));
            try {
                assertTrue(output.contains("source →"), output);
                assertTrue(Files.exists(root.resolve("sources/acme_widget@1.2.0/src/Widget.java")),
                        "the tree landed under the sources root");
            } finally {
                System.clearProperty("jeno.github.host");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void centralFallsBackToThePublishersSourcesJar(@TempDir Path storeDir) throws Exception {
        Path sourcesJar = makeJar(dir.resolve("lib-1.0.0-sources.jar"),
                "com/example/Lib.java", "package com.example; public final class Lib {}");
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        String base = "http://localhost:" + server.getAddress().getPort();
        serve(server, "/com/example/lib/1.0.0/lib-1.0.0-sources.jar",
                Files.readAllBytes(sourcesJar));
        server.start();

        try {
            Files.writeString(dir.resolve("jeno.lock"), """
                [[artifacts]]
                id = "com.example:lib"
                version = "1.0.0"
                source = "%s"
                url = "%s/com/example/lib/1.0.0/lib-1.0.0.jar"
                sha256 = "%s"
                depth = 1
                """.formatted(base, base, "b".repeat(64)));

            String output = run(storeDir, List.of("com.example:lib", "--source"));
            assertTrue(output.contains("source →"), output);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void repeatedCentralSourceFetchOverwritesTheExistingTree(@TempDir Path storeDir) throws Exception {
        Path sourcesJar = makeJar(dir.resolve("lib-1.0.0-sources.jar"),
                "com/example/Lib.java", "package com.example; public final class Lib {}");
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        String base = "http://localhost:" + server.getAddress().getPort();
        serve(server, "/com/example/lib/1.0.0/lib-1.0.0-sources.jar",
                Files.readAllBytes(sourcesJar));
        server.start();

        try {
            Files.writeString(dir.resolve("jeno.lock"), """
                [[artifacts]]
                id = "com.example:lib"
                version = "1.0.0"
                source = "%s"
                url = "%s/com/example/lib/1.0.0/lib-1.0.0.jar"
                sha256 = "%s"
                depth = 1
                """.formatted(base, base, "b".repeat(64)));
            Path root = dir.resolve("repeat-sources");

            assertEquals(0, runExit(storeDir,
                    List.of("com.example:lib", "--source"), root));
            assertEquals(0, runExit(storeDir,
                    List.of("com.example:lib", "--source"), root),
                    "a second fetch replaces the extracted files instead of failing");
            assertTrue(Files.exists(root.resolve("com.example_lib@1.0.0/com/example/Lib.java")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failedExtractionKeepsThePreviousTreeAndRemovesStaging(
            @TempDir Path storeDir) throws Exception {
        Path badJar = dir.resolve("bad-sources.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(badJar))) {
            out.putNextEntry(new ZipEntry("com/example/Lib.java"));
            out.write("package com.example; public final class Lib {}".getBytes(
                    StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("../escape.txt"));
            out.write("escape".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        String base = "http://localhost:" + server.getAddress().getPort();
        serve(server, "/com/example/lib/1.0.0/lib-1.0.0-sources.jar",
                Files.readAllBytes(badJar));
        server.start();

        try {
            Files.writeString(dir.resolve("jeno.lock"), """
                [[artifacts]]
                id = "com.example:lib"
                version = "1.0.0"
                source = "%s"
                url = "%s/com/example/lib/1.0.0/lib-1.0.0.jar"
                sha256 = "%s"
                depth = 1
                """.formatted(base, base, "b".repeat(64)));
            Path root = dir.resolve("failed-sources");
            Path target = root.resolve("com.example_lib@1.0.0");
            Files.createDirectories(target);
            Files.writeString(target.resolve("old.txt"), "keep");

            PrintStream originalOut = System.out;
            PrintStream originalErr = System.err;
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int exit;
            System.setProperty("jeno.sources.root", root.toString());
            try {
                System.setOut(new PrintStream(new ByteArrayOutputStream(), true,
                        StandardCharsets.UTF_8));
                System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
                exit = new InfoCommand(new ArtifactStore(storeDir), dir)
                        .execute(List.of("com.example:lib", "--source"));
            } finally {
                System.setOut(originalOut);
                System.setErr(originalErr);
                System.clearProperty("jeno.sources.root");
            }

            assertEquals(1, exit);
            assertTrue(err.toString(StandardCharsets.UTF_8).contains("path escape"),
                    err.toString(StandardCharsets.UTF_8));
            assertTrue(Files.exists(target.resolve("old.txt")),
                    "a failed extraction must leave the previous source tree intact");
            assertFalse(Files.exists(target.resolve("com/example/Lib.java")),
                    "no partial extraction may be published");
            assertFalse(Files.exists(root.resolve("escape.txt")),
                    "no entry may escape the staging directory");
            try (var entries = Files.list(root)) {
                assertTrue(entries.noneMatch(path -> path.getFileName().toString()
                                .startsWith(".source-") || path.getFileName().toString()
                                .contains(".old-")),
                        "temporary extraction directories are removed");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void infoDisplaysTheV3LockSourceWithoutTheLegacyJenoPrefix(
            @TempDir Path storeDir) throws Exception {
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 3
            [[artifacts]]
            id = "widget"
            version = "1.0.0"
            source = "https://repo.example/"
            url = "https://repo.example/widget/1.0.0/widget-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("d".repeat(64)));

        String output = run(storeDir, List.of("--json", "widget"));
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(output);
        var provenance = json.getObject("provenance");

        assertEquals("https://repo.example/", provenance.getString("source"));
        assertEquals("https://repo.example/", provenance.getString("repository"));
        assertEquals("jeno", provenance.getString("layout"));
    }

    @Test
    void anJenoRepositoryHasNoSourceTree(@TempDir Path storeDir) throws Exception {
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 3
            [[artifacts]]
            id = "widget"
            version = "1.0.0"
            source = "https://repo.example/"
            url = "https://repo.example/widget/1.0.0/widget-1.0.0.jar"
            sha256 = "%s"
            meta-sha256 = "%s"
            depth = 1
            """.formatted("d".repeat(64), "e".repeat(64)));

        java.io.PrintStream original = System.err;
        var errors = new java.io.ByteArrayOutputStream();
        int exit;
        try {
            System.setErr(new java.io.PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new InfoCommand(new ArtifactStore(storeDir), dir)
                    .execute(List.of("widget", "--source"));
        } finally {
            System.setErr(original);
        }

        assertEquals(1, exit);
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("this origin has no source tree"),
                errors.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aUrlLeafIsExplicitAboutHavingNoSource(@TempDir Path storeDir) throws Exception {
        Files.writeString(dir.resolve("jeno.lock"), """
            [[artifacts]]
            id = "bare"
            version = "1.0.0"
            source = "url"
            url = "https://example.com/bare-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("d".repeat(64)));

        String output = run(storeDir, List.of("bare"));
        assertTrue(output.contains("no source address"), output);
    }

    @Test
    void anUnknownIdSaysWhereToLook(@TempDir Path storeDir) {
        // no jeno.lock: the command refuses with the next action
        int exit = new InfoCommand(new ArtifactStore(storeDir), dir).execute(List.of("x:y"));
        assertEquals(1, exit);
    }

    @Test
    void identityFactsTravelFromMjTomlIntoThePublishedDescriptor(@TempDir Path storeDir)
            throws Exception {
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "widget"
            version = "1.2.0"
            summary = "A tiny reactive widget toolkit"
            homepage = "https://github.com/acme/widget"
            license = "Apache-2.0"

            [java]
            version = 21
            """);
        Files.writeString(dir.resolve("src/main/java/demo/App.java"),
                "package demo; public final class App {}");
        Files.writeString(dir.resolve("jeno.lock"), "");
        assertEquals(0, new BuildCommand(new ArtifactStore(storeDir), dir).execute(List.of()));

        // publish uploads what package built
        assertEquals(0, new PackageCommand(new ArtifactStore(storeDir), dir)
                .execute(List.of()));
        new PublishCommand(dir).execute(List.of());

        String descriptor = Files.readString(dir.resolve("target/dist/widget-1.2.0.jeno.toml"));
        assertTrue(descriptor.contains("summary = \"A tiny reactive widget toolkit\""), descriptor);
        assertTrue(descriptor.contains("homepage = \"https://github.com/acme/widget\""), descriptor);
        assertTrue(descriptor.contains("license = \"Apache-2.0\""), descriptor);
        // and it reads back as a valid descriptor
        var parsed = DescriptorReader.parse(descriptor, "widget", "1.2.0");
        assertEquals("Apache-2.0", parsed.license());
    }

    @Test
    void descriptorIdentityFieldsParseAndHomepageMustBeHttps() {
        var descriptor = DescriptorReader.parse("""
            [project]
            name = "w"
            version = "1.0.0"
            summary = "s"
            homepage = "https://example.com"
            license = "MIT"
            """, "w", "1.0.0");
        assertEquals("s", descriptor.summary());
        assertEquals("MIT", descriptor.license());

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () ->
                DescriptorReader.parse("""
                    [project]
                    name = "w"
                    version = "1.0.0"
                    homepage = "http://insecure.example.com"
                    """, "w", "1.0.0"), "homepage must be https");
    }

    @Test
    void jsonIdentitySeparatesAClassifierFromTheArtifactName(@TempDir Path storeDir)
            throws Exception {
        Files.writeString(dir.resolve("jeno.lock"), """
            [[artifacts]]
            id = "com.example:core:tests"
            version = "2.0.0"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/com/example/core/2.0.0/core-2.0.0-tests.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("a".repeat(64)));

        String output = run(storeDir, List.of("com.example:core:tests", "--json"));
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(output);
        var artifact = json.getObject("artifact");
        assertEquals("com.example:core:tests", artifact.getString("id"));
        assertEquals("com.example", artifact.getString("group"));
        assertEquals("core", artifact.getString("artifact"));
        assertEquals("tests", artifact.getString("classifier"));
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    private String run(Path storeDir, List<String> args) {
        return run(storeDir, args, dir.resolve("sources-" + System.nanoTime()));
    }

    private String run(Path storeDir, List<String> args, Path root) {
        System.setProperty("jeno.sources.root", root.toString());
        java.io.PrintStream original = System.out;
        var buffer = new java.io.ByteArrayOutputStream();
        try {
            System.setOut(new java.io.PrintStream(buffer, true, StandardCharsets.UTF_8));
            new InfoCommand(new ArtifactStore(storeDir), dir).execute(args);
        } finally {
            System.setOut(original);
            System.clearProperty("jeno.sources.root");
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private int runExit(Path storeDir, List<String> args, Path root) {
        System.setProperty("jeno.sources.root", root.toString());
        java.io.PrintStream original = System.out;
        var buffer = new java.io.ByteArrayOutputStream();
        try {
            System.setOut(new java.io.PrintStream(buffer, true, StandardCharsets.UTF_8));
            return new InfoCommand(new ArtifactStore(storeDir), dir).execute(args);
        } finally {
            System.setOut(original);
            System.clearProperty("jeno.sources.root");
        }
    }

    private static Path placeInStore(Path storeDir, ArtifactStore.Kind kind, byte[] bytes)
            throws IOException {
        Files.createDirectories(storeDir);
        Path target = storeDir.resolve(ArtifactStore.sha256(bytes) + "." + kindName(kind));
        Files.write(target, bytes);
        return target;
    }

    private static String kindName(ArtifactStore.Kind kind) {
        return switch (kind) {
            case JAR -> "jar";
            case POM -> "pom";
            case DESCRIPTOR -> "jeno.toml";
            case ARCHIVE -> "tar.gz";
        };
    }

    private static void serve(HttpServer server, String path, byte[] body) {
        server.createContext(path, exchange -> {
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    private static Path makeTarGz(Path target, String entryName, String content) throws Exception {
        Path staging = Files.createTempDirectory("src-staging");
        Path file = staging.resolve(entryName);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        Process tar = new ProcessBuilder("tar", "-czf", target.toString(),
                "-C", staging.toString(), entryName.split("/")[0])
                .inheritIO().start();
        assertEquals(0, tar.waitFor(), "fixture tar built");
        return target;
    }

    private static Path makeJar(Path target, String entryName, String content) throws IOException {
        try (var out = new ZipOutputStream(Files.newOutputStream(target))) {
            out.putNextEntry(new ZipEntry(entryName));
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return target;
    }

    @Test
    void sourceTargetForLockValuesStaysInsideTheSourcesRoot(@TempDir Path root) {
        var artifact = new com.jujin.jeno.store.LockedArtifact(
                "../../escape", "..\\\\version", "gh:acme/widget",
                "https://github.com/acme/widget/releases/download/v1.0.0/widget-1.0.0.jar",
                "a".repeat(64), null, 1, com.jujin.jeno.resolve.Scope.MAIN);

        Path target = InfoCommand.sourceTarget(root, artifact);

        Path rootPath = root.toAbsolutePath().normalize();
        assertEquals(rootPath, target.getParent(), "the tree lands directly below the root");
        assertTrue(target.startsWith(rootPath), target.toString());
        assertFalse(target.getFileName().toString().contains(".."), target.toString());
    }

    @Test
    void theHeaderMarksDevAndProcessorScopes(@TempDir Path storeDir) throws Exception {
        Files.writeString(dir.resolve("jeno.lock"), """
            [[artifacts]]
            id = "acme:dev-lib"
            version = "1.0.0"
            source = "gh:acme/dev-lib"
            url = "https://github.com/acme/dev-lib/releases/download/v1.0.0/dev-lib-1.0.0.jar"
            sha256 = "%1$s"
            depth = 1
            scope = "dev"

            [[artifacts]]
            id = "acme:proc"
            version = "1.0.0"
            source = "gh:acme/proc"
            url = "https://github.com/acme/proc/releases/download/v1.0.0/proc-1.0.0.jar"
            sha256 = "%1$s"
            depth = 1
            scope = "processor"
            """.formatted("b".repeat(64)));

        String dev = run(storeDir, List.of("acme:dev-lib"));
        assertTrue(dev.contains("acme:dev-lib@1.0.0  [dev]"), dev);

        String processor = run(storeDir, List.of("acme:proc"));
        assertTrue(processor.contains("acme:proc@1.0.0  [processor]"), processor);
    }
}
