package com.jujin.jeno.cli;

import com.jujin.jeno.store.ArtifactStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code jeno update} end to end — against a loopback releases API, never the
 * real GitHub. The served release carries a minimal dist tar.gz whose
 * install.sh drops a marker into the redirected HOME; the marker's presence
 * proves the full path: detect → download → extract → run the packaged
 * install.sh. CI has already exercised the same chain for real (it installs
 * the previous release to build the next); this test pins the logic.
 */
class UpdateTest {

    @TempDir
    Path dir;

    @Test
    void updateDetectsDownloadsAndInstalls(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        HttpServer server = serveLatest("v9.9.99");

        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        try {
            int exit = new UpdateCommand().execute(List.of());
            assertEquals(0, exit, "the upgrade completed");
            assertTrue(Files.exists(home.resolve(".jeno/marker")),
                    "the packaged install.sh ran under the redirected HOME");
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
        }
    }

    @Test
    void theUpgradeMessageUsesTheProductName(@TempDir Path home) throws Exception {
        // A rename that misses a string literal is invisible until a user sees
        // it — this test reads the message rather than trusting the code.
        packageDist("9.9.99");
        HttpServer server = serveLatest("v9.9.99");

        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        PrintStream original = System.out;
        var buffer = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
            assertEquals(0, new UpdateCommand().execute(List.of()));
        } finally {
            System.setOut(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
        }

        String output = buffer.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("upgraded to Jeno "),
                "the message names the product: " + output);
        assertFalse(output.contains("upgraded to mj "),
                "and never the previous name: " + output);
    }

    @Test
    void aTruncatedDownloadIsRetried(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        HttpServer server = serveLatest("v9.9.99", 1);

        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        System.setProperty("jeno.update.backoff.ms", "1,1,1,1");
        java.io.PrintStream original = System.err;
        var errors = new ByteArrayOutputStream();
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of());
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
            System.clearProperty("jeno.update.backoff.ms");
        }

        String message = errors.toString(StandardCharsets.UTF_8);
        assertEquals(0, exit, "the second, complete response is installed");
        assertTrue(message.contains("download attempt 1 failed"),
                "the retry is reported: " + message);
        assertTrue(Files.exists(home.resolve(".jeno/marker")), "the upgrade landed");
    }

    @Test
    void aPersistentlyTruncatedDownloadNamesPropagation(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        HttpServer server = serveLatest("v9.9.99", 10);
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        long leftoversBefore = countUpgradeTemps(tmp);

        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        System.setProperty("jeno.update.backoff.ms", "1,1,1,1");
        java.io.PrintStream original = System.err;
        var errors = new ByteArrayOutputStream();
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of());
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
            System.clearProperty("jeno.update.backoff.ms");
        }

        String message = errors.toString(StandardCharsets.UTF_8);
        assertEquals(1, exit);
        assertTrue(message.contains("may not have propagated"),
                "the next action is named: " + message);
        assertTrue(message.contains("download attempt 4 failed"),
                "all five tries happened (four retries): " + message);
        assertFalse(Files.exists(home.resolve(".jeno/marker")),
                "nothing was installed over the working one");
        assertEquals(leftoversBefore, countUpgradeTemps(tmp),
                "no jeno-upgrade-* temp file or directory survives the failure");
    }

    @Test
    void theShippedRetryWindowSpansAboutFifteenSeconds() {
        System.clearProperty("jeno.update.backoff.ms");

        long total = java.util.Arrays.stream(UpdateCommand.backoffMillis()).sum();

        assertEquals(14_500L, total,
                "5 tries with 500ms + 2s + 4s + 8s between them");
    }

    private static long countUpgradeTemps(Path tmp) throws IOException {
        try (var entries = Files.list(tmp)) {
            return entries.filter(path -> path.getFileName().toString()
                    .startsWith("jeno-upgrade-")).count();
        }
    }

    @Test
    void jsonCheckReportsAnAvailableUpdateWithoutInstalling(@TempDir Path home) throws Exception {
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream original = System.out;
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of("--json", "--check"));
        } finally {
            System.setOut(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
        }

        assertEquals(0, exit);
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                out.toString(StandardCharsets.UTF_8));
        assertEquals("upgrade", json.getString("command"));
        assertEquals(true, json.getBoolean("checkOnly"));
        assertEquals(Jeno.VERSION, json.getString("currentVersion"));
        assertEquals("9.9.99", json.getString("latestVersion"));
        assertEquals(true, json.getBoolean("updateAvailable"));
        assertEquals(false, json.getBoolean("upgraded"));
        assertFalse(Files.exists(home.resolve(".jeno/marker")),
                "check mode never downloads or installs");
    }

    @Test
    void theCurrentVersionIsANoOp(@TempDir Path home) throws Exception {
        HttpServer server = serveLatest("v" + Jeno.VERSION);

        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        try {
            int exit = new UpdateCommand().execute(List.of());
            assertEquals(0, exit, "already-latest exits zero");
            assertFalse(Files.exists(home.resolve(".jeno/marker")),
                    "nothing was installed");
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
        }
    }

    @Test
    void aNonSemverReleaseTagIsInvalid(@TempDir Path home) throws Exception {
        HttpServer server = serveJson("{\"tag_name\":\"nightly\",\"assets\":[]}");
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream original = System.out;
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of("--json", "--check"));
        } finally {
            System.setOut(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
        }

        assertEquals(1, exit);
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                out.toString(StandardCharsets.UTF_8));
        assertEquals("RELEASE_INVALID",
                json.getArray("diagnostics").getObject(0).getString("code"));
    }

    @Test
    void anOlderLatestReleaseIsNotReportedAsAnUpdate(@TempDir Path home) throws Exception {
        HttpServer server = serveLatest("v0.0.1");
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream original = System.out;
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of("--json", "--check"));
        } finally {
            System.setOut(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
        }

        assertEquals(0, exit);
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                out.toString(StandardCharsets.UTF_8));
        assertEquals("0.0.1", json.getString("latestVersion"));
        assertEquals(false, json.getBoolean("updateAvailable"),
                "a latest tag older than the running version is not an upgrade");
    }

    /**
     * Builds the minimal dist tar.gz the loopback serves: an install.sh that
     * drops the marker — the installer is the artifact under test. The sha256
     * file is part of the jeno release layout.
     */
    private static Path resource(String name) throws Exception {
        try (var in = UpdateTest.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("missing test resource " + name);
            }
            Path target = Files.createTempFile("jeno-resource-", ".tmp");
            Files.write(target, in.readAllBytes());
            return target;
        }
    }

    private record TestKey(java.security.PrivateKey privateKey, byte[] keyId,
                            byte[] rawPublic) {
        String publicText() {
            byte[] bytes = new byte[42];
            bytes[0] = 'E'; bytes[1] = 'd';
            System.arraycopy(keyId, 0, bytes, 2, 8);
            System.arraycopy(rawPublic, 0, bytes, 10, 32);
            return "untrusted comment: test key\n"
                    + java.util.Base64.getEncoder().encodeToString(bytes) + "\n";
        }
    }

    private static TestKey newKey() throws Exception {
        var pair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] encoded = pair.getPublic().getEncoded();
        byte[] raw = java.util.Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
        return new TestKey(pair.getPrivate(), new byte[]{9, 8, 7, 6, 5, 4, 3, 2}, raw);
    }

    private static void signAsset(TestKey key, Path file) throws Exception {
        byte[] data = Files.readAllBytes(file);
        var signer = java.security.Signature.getInstance("Ed25519");
        signer.initSign(key.privateKey());
        signer.update(Blake2b.hash512(data));
        byte[] signature = signer.sign();
        byte[] bytes = new byte[74];
        bytes[0] = 'E'; bytes[1] = 'D';
        System.arraycopy(key.keyId(), 0, bytes, 2, 8);
        System.arraycopy(signature, 0, bytes, 10, 64);
        Files.writeString(Path.of(file + ".minisig"), "untrusted comment: signature\n"
                + java.util.Base64.getEncoder().encodeToString(bytes) + "\n");
    }

    private void packageDist(String version) throws IOException, InterruptedException {
        Path dist = Files.createDirectories(dir.resolve("jeno-" + version));
        Files.writeString(dist.resolve("install.sh"), """
            #!/bin/bash
            set -e
            mkdir -p "$HOME/.jeno"
            touch "$HOME/.jeno/marker"
            """);
        String windowsInstaller = """
            $ErrorActionPreference = "Stop"
            $root = $env:USERPROFILE
            New-Item -ItemType Directory -Force -Path (Join-Path $root ".jeno") | Out-Null
            Set-Content -Path (Join-Path $root ".jeno/marker") -Value "ok"
            """;
        Files.writeString(dist.resolve("install.ps1"), windowsInstaller);
        Files.writeString(dir.resolve("install.ps1"), windowsInstaller);
        Path tarPath = dir.resolve("jeno-" + version + ".tar.gz");
        Process tar = new ProcessBuilder("tar", "-czf", tarPath.toString(),
                "-C", dir.toString(), "jeno-" + version)
                .inheritIO().start();
        assertEquals(0, tar.waitFor(), "the fixture tar.gz was built");
        Files.writeString(dir.resolve("jeno-" + version + ".tar.gz.sha256"),
                ArtifactStore.sha256(tarPath) + "  " + tarPath.getFileName() + "\n");
    }

    private static boolean runningOnWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .contains("win");
    }

    /** A fake powershell binary appropriate for the host OS. */
    private Path fakePowerShell(String posixBody, String windowsBody) throws IOException {
        if (runningOnWindows()) {
            Path fake = dir.resolve("fake-powershell.cmd");
            Files.writeString(fake, "@echo off\r\n" + windowsBody + "\r\n");
            return fake;
        }
        Path fake = dir.resolve("fake-powershell.sh");
        Files.writeString(fake, "#!/bin/sh\n" + posixBody + "\n");
        fake.toFile().setExecutable(true);
        return fake;
    }

    private Path fakePowerShellTouching(Path marker) throws IOException {
        return fakePowerShell("touch \"" + marker + "\"",
                "type nul > \"" + marker + "\"");
    }

    /** A POSIX-shell stand-in for tests that force the POSIX update path on Windows. */
    private Path fakePosixShell() throws IOException {
        Path fake = dir.resolve("fake-shell.cmd");
        Files.writeString(fake, "@echo off\r\n"
                + "if not exist \"%~1\" exit /b 9\r\n"
                + "if not exist \"%HOME%\\.jeno\" mkdir \"%HOME%\\.jeno\"\r\n"
                + "type nul > \"%HOME%\\.jeno\\marker\"\r\n"
                + "exit /b 0\r\n");
        return fake;
    }

    private HttpServer serveJson(String json) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        server.createContext("/repos/dzb/jeno-cargo/releases/latest", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }

    /** Serves the releases API and the tar.gz asset on one loopback. */
    private HttpServer serveLatest(String tag) throws IOException {
        return serveLatest(tag, 0, null, false);
    }

    private HttpServer serveLatest(String tag, int truncated) throws IOException {
        return serveLatest(tag, truncated, null, false);
    }

    /**
     * The same, optionally returning one 404 (or every 404) for one asset,
     * and truncating the first {@code truncated} asset responses: a release
     * asset that has not reached the CDN edge yet.
     */
    private HttpServer serveLatest(String tag, int truncated, String firstNotFound,
                                   boolean alwaysNotFound) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        String version = tag.substring(1);
        java.util.List<String> assets = new java.util.ArrayList<>();
        String baseUrl = "http://localhost:" + server.getAddress().getPort() + "/assets/";
        assets.add("{\"name\":\"jeno-" + version + ".tar.gz\",\"browser_download_url\":\""
                + baseUrl + "jeno-" + version + ".tar.gz\"}");
        assets.add("{\"name\":\"jeno-" + version + ".tar.gz.sha256\","
                + "\"browser_download_url\":\"" + baseUrl + "jeno-" + version
                + ".tar.gz.sha256\"}");
        assets.add("{\"name\":\"install.ps1\",\"browser_download_url\":\""
                + baseUrl + "install.ps1\"}");
        if (Files.isRegularFile(dir.resolve("jeno-" + version + ".tar.gz.minisig"))) {
            assets.add("{\"name\":\"jeno-" + version + ".tar.gz.minisig\","
                    + "\"browser_download_url\":\"" + baseUrl + "jeno-" + version
                    + ".tar.gz.minisig\"}");
        }
        if (Files.isRegularFile(dir.resolve("minisign.pub"))) {
            assets.add("{\"name\":\"minisign.pub\",\"browser_download_url\":\""
                    + baseUrl + "minisign.pub\"}");
        }
        if (Files.isRegularFile(dir.resolve("install.ps1.minisig"))) {
            assets.add("{\"name\":\"install.ps1.minisig\","
                    + "\"browser_download_url\":\"" + baseUrl + "install.ps1.minisig\"}");
        }
        String json = "{\"tag_name\":\"" + tag + "\",\"assets\":["
                + String.join(",", assets) + "]}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        server.createContext("/repos/dzb/jeno-cargo/releases/latest", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        java.util.concurrent.atomic.AtomicInteger served =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger missing =
                new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/assets/", exchange -> {
            String assetPath = exchange.getRequestURI().getPath().replace("/assets/", "");
            if (firstNotFound != null && assetPath.equals(firstNotFound)
                    && (alwaysNotFound || missing.getAndIncrement() == 0)) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            Path tar = dir.resolve(assetPath);
            byte[] bytes = Files.readAllBytes(tar);
            boolean cut = served.incrementAndGet() <= truncated;
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes, 0, cut ? bytes.length / 2 : bytes.length);
                out.flush();
                if (cut) {
                    // let the headers and the half body reach the client before
                    // the connection closes: that is the EOF the CDN edge gives
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        server.start();
        return server;
    }

    @Test
    void aChecksumMismatchNamesTheAsset(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        Files.writeString(dir.resolve("jeno-9.9.99.tar.gz.sha256"),
                "0000000000000000000000000000000000000000000000000000000000000000\n");
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        var errors = new ByteArrayOutputStream();
        PrintStream original = System.err;
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of());
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
        }
        assertEquals(1, exit);
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("sha256 mismatch"),
                errors.toString(StandardCharsets.UTF_8));
    }

    @Test
    void anOldJenoBinAssetNamesTheMigration(@TempDir Path home) throws Exception {
        Path old = Files.writeString(dir.resolve("jeno-bin-9.9.99.tar.gz"), "old");
        String json = "{\"tag_name\":\"v9.9.99\",\"assets\":[{\"name\":\"jeno-bin-9.9.99.tar.gz\","
                + "\"browser_download_url\":\"http://localhost:1/old\"}]}";
        HttpServer server = serveJson(json);
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        try {
            int exit = new UpdateCommand().execute(List.of());
            assertEquals(1, exit);
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
        }
    }

    @Test
    void cleanModulePathDropsPwshModules() {
        String clean = UpdateCommand.cleanModulePath(java.util.Map.of(
                "SystemRoot", "C:\\Windows",
                "ProgramFiles", "C:\\Program Files",
                "PSModulePath", "C:\\Program Files\\PowerShell\\7\\Modules"));
        assertTrue(clean.contains(
                "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\Modules"), clean);
        assertTrue(clean.contains(
                "C:\\Program Files\\WindowsPowerShell\\Modules"), clean);
        assertFalse(clean.contains("PowerShell\\7"), clean);
    }

    @Test
    void theWindowsInstallerGetsTheCleanModulePath(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        Path seen = dir.resolve("psmodulepath.txt");
        Path fake = fakePowerShell(
                "printf '%s' \"$PSModulePath\" > \"" + seen + "\"",
                "> \"" + seen + "\" echo %PSModulePath%");
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api", "http://localhost:"
                + server.getAddress().getPort() + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.os", "windows");
        System.setProperty("jeno.update.powershell", fake.toString());
        int exit;
        try {
            exit = new UpdateCommand().execute(List.of());
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.powershell");
        }
        assertEquals(0, exit);
        String path = Files.readString(seen);
        assertTrue(path.contains("WindowsPowerShell\\v1.0\\Modules"), path);
        assertFalse(path.contains("PowerShell\\7"), path);
    }

    @Test
    void theWindowsInstallerUsesPowerShellArguments(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        HttpServer server = serveLatest("v9.9.99");
        Path args = dir.resolve("powershell-args.txt");
        Path fake = fakePowerShell(
                "printf '%s\\n' \"$@\" > \"" + args + "\"",
                "> \"" + args + "\" echo %*");
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.os", "windows");
        System.setProperty("jeno.update.powershell", fake.toString());
        try {
            int exit = new UpdateCommand().execute(List.of());
            assertEquals(0, exit);
            String invoked = Files.readString(args);
            assertTrue(invoked.contains("-NoProfile"), invoked);
            assertTrue(invoked.contains("-ExecutionPolicy"), invoked);
            assertTrue(invoked.contains("Bypass"), invoked);
            assertTrue(invoked.contains("-File"), invoked);
            assertTrue(invoked.contains(".ps1"), invoked);
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.powershell");
        }
    }

    @Test
    void aJustPublishedTarRetriesAfter404(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        HttpServer server = serveLatest("v9.9.99", 0, "jeno-9.9.99.tar.gz", false);
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        System.setProperty("jeno.update.backoff.ms", "1,1,1,1");
        var errors = new ByteArrayOutputStream();
        PrintStream original = System.err;
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of());
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
            System.clearProperty("jeno.update.backoff.ms");
        }
        assertEquals(0, exit, errors.toString(StandardCharsets.UTF_8));
        assertTrue(errors.toString(StandardCharsets.UTF_8)
                        .contains("download attempt 1 failed (server answered 404) — retrying"),
                errors.toString(StandardCharsets.UTF_8));
        assertTrue(Files.exists(home.resolve(".jeno/marker")));
    }

    @Test
    void aPersistentlyMissingTarNamesPropagationAndUrl(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        HttpServer server = serveLatest("v9.9.99", 0, "jeno-9.9.99.tar.gz", true);
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        System.setProperty("jeno.update.backoff.ms", "1,1,1,1");
        var errors = new ByteArrayOutputStream();
        PrintStream original = System.err;
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of());
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
            System.clearProperty("jeno.update.backoff.ms");
        }
        String message = errors.toString(StandardCharsets.UTF_8);
        assertEquals(1, exit);
        assertTrue(message.contains("may not have propagated"), message);
        assertTrue(message.contains("jeno-9.9.99.tar.gz"), message);
    }

    @Test
    void aReleaseWithoutInstallPs1IsMalformed(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        int port = server.getAddress().getPort();
        String json = "{\"tag_name\":\"v9.9.99\",\"assets\":["
                + "{\"name\":\"jeno-9.9.99.tar.gz\","
                + "\"browser_download_url\":\"http://localhost:" + port + "/a.tar.gz\"},"
                + "{\"name\":\"jeno-9.9.99.tar.gz.sha256\","
                + "\"browser_download_url\":\"http://localhost:" + port + "/a.sha256\"}]}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        server.createContext("/repos/dzb/jeno-cargo/releases/latest", exchange -> {
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        System.setProperty("jeno.update.api",
                "http://localhost:" + port + "/repos/dzb/jeno-cargo/releases/latest");
        var errors = new ByteArrayOutputStream();
        PrintStream original = System.err;
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of());
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
        }
        assertEquals(1, exit);
        String message = errors.toString(StandardCharsets.UTF_8);
        assertTrue(message.contains("install.ps1"), message);
        assertTrue(message.contains("missing"), message);
    }

    @Test
    void theWindowsInstallerRetriesA404(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        HttpServer server = serveLatest("v9.9.99", 0, "install.ps1", false);
        Path fake = fakePowerShell("exit 0", "exit /b 0");
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.os", "windows");
        System.setProperty("jeno.update.powershell", fake.toString());
        System.setProperty("jeno.update.backoff.ms", "1,1,1,1");
        var errors = new ByteArrayOutputStream();
        PrintStream original = System.err;
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of());
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.powershell");
            System.clearProperty("jeno.update.backoff.ms");
        }
        assertEquals(0, exit, errors.toString(StandardCharsets.UTF_8));
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("server answered 404"),
                errors.toString(StandardCharsets.UTF_8));
    }

    @Test
    void anUnsignedReleaseWarnsButStillUpgrades(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        var errors = new ByteArrayOutputStream();
        PrintStream original = System.err;
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of());
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
        }
        assertEquals(0, exit);
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("unsigned"), errors.toString());
        assertTrue(Files.exists(home.resolve(".jeno/marker")));
    }

    @Test
    void aBadSignatureStopsBeforeInstalling(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        Files.copy(resource("minisign/minisign.pub"), dir.resolve("minisign.pub"));
        Files.copy(resource("minisign/install.sh.minisig"),
                dir.resolve("jeno-9.9.99.tar.gz.minisig"));
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        var errors = new ByteArrayOutputStream();
        PrintStream original = System.err;
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of());
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
        }
        assertEquals(1, exit);
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("signature"),
                errors.toString());
        assertFalse(Files.exists(home.resolve(".jeno/marker")));
    }

    @Test
    void aSignedWindowsInstallerRunsAfterBothSignaturesVerify(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        TestKey key = newKey();
        signAsset(key, dir.resolve("jeno-9.9.99.tar.gz"));
        signAsset(key, dir.resolve("install.ps1"));
        Files.writeString(dir.resolve("minisign.pub"), key.publicText());
        Path args = dir.resolve("ps-args.txt");
        Path fake = fakePowerShellTouching(dir.resolve("ps-ran"));
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api", "http://localhost:"
                + server.getAddress().getPort() + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.os", "windows");
        System.setProperty("jeno.update.powershell", fake.toString());
        System.setProperty("jeno.update.test", "true");
        System.setProperty("jeno.update.publickey", key.publicText());
        int exit;
        try {
            exit = new UpdateCommand().execute(List.of());
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.powershell");
            System.clearProperty("jeno.update.test");
            System.clearProperty("jeno.update.publickey");
        }
        assertEquals(0, exit);
        assertTrue(Files.exists(dir.resolve("ps-ran")), "the signed installer executed");
    }

    @Test
    void aReplacedWindowsInstallerIsRefused(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        TestKey key = newKey();
        signAsset(key, dir.resolve("jeno-9.9.99.tar.gz"));
        signAsset(key, dir.resolve("install.ps1"));
        Files.writeString(dir.resolve("install.ps1"), "# replaced after signing\n");
        Files.writeString(dir.resolve("minisign.pub"), key.publicText());
        Path fake = fakePowerShellTouching(dir.resolve("ps-ran"));
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api", "http://localhost:"
                + server.getAddress().getPort() + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.os", "windows");
        System.setProperty("jeno.update.powershell", fake.toString());
        System.setProperty("jeno.update.test", "true");
        System.setProperty("jeno.update.publickey", key.publicText());
        int exit;
        try {
            exit = new UpdateCommand().execute(List.of());
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.powershell");
            System.clearProperty("jeno.update.test");
            System.clearProperty("jeno.update.publickey");
        }
        assertEquals(1, exit);
        assertFalse(Files.exists(dir.resolve("ps-ran")), "unsigned installer must not run");
    }

    @Test
    void aSignedTarWithoutAnInstallerSignatureStopsOnWindows(@TempDir Path home)
            throws Exception {
        packageDist("9.9.99");
        TestKey key = newKey();
        signAsset(key, dir.resolve("jeno-9.9.99.tar.gz"));
        Files.writeString(dir.resolve("minisign.pub"), key.publicText());
        Path fake = fakePowerShellTouching(dir.resolve("ps-ran"));
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api", "http://localhost:"
                + server.getAddress().getPort() + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.os", "windows");
        System.setProperty("jeno.update.powershell", fake.toString());
        System.setProperty("jeno.update.test", "true");
        System.setProperty("jeno.update.publickey", key.publicText());
        int exit;
        try {
            exit = new UpdateCommand().execute(List.of());
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.powershell");
            System.clearProperty("jeno.update.test");
            System.clearProperty("jeno.update.publickey");
        }
        assertEquals(1, exit);
        assertFalse(Files.exists(dir.resolve("ps-ran")));
    }

    @Test
    void aChangedSigningKeyStopsBeforeInstalling(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        TestKey signer = newKey();
        signAsset(signer, dir.resolve("jeno-9.9.99.tar.gz"));
        signAsset(signer, dir.resolve("install.ps1"));
        Files.writeString(dir.resolve("minisign.pub"), signer.publicText());
        Path fake = fakePowerShellTouching(dir.resolve("ps-ran"));
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api", "http://localhost:"
                + server.getAddress().getPort() + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.os", "windows");
        System.setProperty("jeno.update.powershell", fake.toString());
        System.setProperty("jeno.update.test", "true");
        System.setProperty("jeno.update.publickey", newKey().publicText());
        int exit;
        try {
            exit = new UpdateCommand().execute(List.of());
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.powershell");
            System.clearProperty("jeno.update.test");
            System.clearProperty("jeno.update.publickey");
        }
        assertEquals(1, exit);
        assertFalse(Files.exists(dir.resolve("ps-ran")));
    }

    @Test
    void aSignedPosixReleaseInstallsWithTheSameKey(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        TestKey key = newKey();
        signAsset(key, dir.resolve("jeno-9.9.99.tar.gz"));
        Files.writeString(dir.resolve("minisign.pub"), key.publicText());
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api", "http://localhost:"
                + server.getAddress().getPort() + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        System.setProperty("jeno.update.test", "true");
        System.setProperty("jeno.update.publickey", key.publicText());
        if (runningOnWindows()) {
            System.setProperty("jeno.update.os", "posix");
            System.setProperty("jeno.update.shell", fakePosixShell().toString());
        }
        int exit;
        try {
            exit = new UpdateCommand().execute(List.of());
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
            System.clearProperty("jeno.update.test");
            System.clearProperty("jeno.update.publickey");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.shell");
        }
        assertEquals(0, exit);
        assertTrue(Files.exists(home.resolve(".jeno/marker")));
    }

    @Test
    void anInstallerSignatureWithoutATarSignatureIsRefused(@TempDir Path home)
            throws Exception {
        packageDist("9.9.99");
        TestKey key = newKey();
        signAsset(key, dir.resolve("install.ps1"));
        Path fake = fakePowerShellTouching(dir.resolve("ps-ran"));
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api", "http://localhost:"
                + server.getAddress().getPort() + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.os", "windows");
        System.setProperty("jeno.update.powershell", fake.toString());
        int exit;
        try {
            exit = new UpdateCommand().execute(List.of());
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.powershell");
        }
        assertEquals(1, exit);
        assertFalse(Files.exists(dir.resolve("ps-ran")));
    }

    @Test
    void aProductionRunIgnoresTheTestPublicKeyOverride(@TempDir Path home) throws Exception {
        packageDist("9.9.99");
        TestKey key = newKey();
        signAsset(key, dir.resolve("jeno-9.9.99.tar.gz"));
        signAsset(key, dir.resolve("install.ps1"));
        Files.writeString(dir.resolve("minisign.pub"), key.publicText());
        Path fake = fakePowerShellTouching(dir.resolve("ps-ran"));
        HttpServer server = serveLatest("v9.9.99");
        System.setProperty("jeno.update.api", "http://localhost:"
                + server.getAddress().getPort() + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.os", "windows");
        System.setProperty("jeno.update.powershell", fake.toString());
        // no jeno.update.test: production must keep the embedded trust anchor
        System.setProperty("jeno.update.publickey", key.publicText());
        int exit;
        try {
            exit = new UpdateCommand().execute(List.of());
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.os");
            System.clearProperty("jeno.update.powershell");
            System.clearProperty("jeno.update.publickey");
        }
        assertEquals(1, exit);
        assertFalse(Files.exists(dir.resolve("ps-ran")),
                "the test-key override must not be honoured in production");
    }

    @Test
    void updateCheckTimesOutInsteadOfHanging() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/repos/dzb/jeno-cargo/releases/latest", exchange -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            exchange.sendResponseHeaders(200, 0);
            exchange.close();
        });
        server.start();
        System.setProperty("jeno.update.api", "http://localhost:"
                + server.getAddress().getPort() + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.request.timeout.ms", "100");
        System.setProperty("jeno.update.connect.timeout.ms", "100");
        long started = System.nanoTime();
        int exit;
        long elapsedMs;
        try {
            exit = new UpdateCommand().execute(List.of("--check"));
            elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        } finally {
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.request.timeout.ms");
            System.clearProperty("jeno.update.connect.timeout.ms");
        }
        assertEquals(1, exit);
        assertTrue(elapsedMs < 3_000,
                "a stalled update check must time out in bounded time, took " + elapsedMs + "ms");
    }

    @Test
    void upgradeIsTheNameAndUpdateIsAnAlias() throws Exception {
        UpdateCommand command = new UpdateCommand();
        assertEquals("upgrade", command.name());
        assertArrayEquals(new String[]{"update"}, command.aliases());

        CommandRunner runner = new CommandRunner(List.of(command));
        String viaAlias = help(runner, "update");
        String viaName = help(runner, "upgrade");
        assertTrue(viaAlias.contains("usage: jeno upgrade"), viaAlias);
        assertTrue(viaName.contains("usage: jeno upgrade"), viaName);
        assertTrue(viaName.contains("(also: update)"), viaName);
    }

    @Test
    void aRateLimitedCheckExplainsTheLimitAndHowToRaiseIt(@TempDir Path home) throws Exception {
        // GitHub answers 403 once the shared exit IP spends its 60 anonymous
        // requests for the hour. The message must say that, not just "403".
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        long reset = System.currentTimeMillis() / 1000 + 15 * 60;
        String[] userAgent = new String[1];
        server.createContext("/repos/dzb/jeno-cargo/releases/latest", exchange -> {
            userAgent[0] = exchange.getRequestHeaders().getFirst("User-Agent");
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("X-RateLimit-Remaining", "0");
            exchange.getResponseHeaders().add("X-RateLimit-Reset", String.valueOf(reset));
            byte[] body = "{\"message\":\"API rate limit exceeded\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(403, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        System.setProperty("jeno.update.api",
                "http://localhost:" + server.getAddress().getPort()
                        + "/repos/dzb/jeno-cargo/releases/latest");
        System.setProperty("jeno.update.home", home.toString());
        PrintStream original = System.err;
        var errors = new ByteArrayOutputStream();
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new UpdateCommand().execute(List.of("--check"));
        } finally {
            System.setErr(original);
            server.stop(0);
            System.clearProperty("jeno.update.api");
            System.clearProperty("jeno.update.home");
        }

        String message = errors.toString(StandardCharsets.UTF_8);
        assertEquals(1, exit, "a rate-limited check still fails");
        assertTrue(message.contains("rate limit"),
                "names the real cause: " + message);
        assertTrue(message.contains("resets at"),
                "says when the quota comes back: " + message);
        assertTrue(message.contains("JENO_GITHUB_TOKEN"),
                "names the way to raise the ceiling: " + message);
        assertTrue(userAgent[0] != null && !userAgent[0].isBlank(),
                "the request carries a User-Agent, as GitHub asks");
    }

    @Test
    void theGitHubTokenIsOnlySentToGitHubHosts() throws Exception {
        System.setProperty("jeno.github.token", "test-token");
        try {
            assertEquals("Bearer test-token",
                    UpdateCommand.authorizationFor(URI.create(
                            "https://api.github.com/repos/dzb/jeno-cargo/releases/latest")),
                    "GitHub's API gets the token when one is configured");
            assertNull(
                    UpdateCommand.authorizationFor(URI.create(
                            "https://gh-proxy.com/https://api.github.com/repos/dzb/jeno-cargo/releases/latest")),
                    "a mirror must never receive the GitHub token");
        } finally {
            System.clearProperty("jeno.github.token");
        }
    }

    private static String help(CommandRunner runner, String command) {
        PrintStream original = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(0, runner.run(command, "--help"));
        } finally {
            System.setOut(original);
        }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }
}
