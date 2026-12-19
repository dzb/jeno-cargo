package com.jujin.jeno.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.ReadAuth;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * {@code jeno upgrade} ({@code jeno update} is an alias): checks GitHub Releases for a newer version and
 * self-upgrades — download the tar.gz, extract, run the install.sh inside.
 * The same install mechanism as the one-liner, so the upgrade is atomic
 * (fresh install to $HOME/.jeno/, launcher regenerated, old version replaced).
 *
 * <p>{@code jeno upgrade} is an alias — both verbs dispatch here.
 *
 * <p>The running process cannot replace its own jar — the upgrade takes
 * effect on the next {@code jeno} invocation. This is standard behavior
 * (same as rustup, gh, npm -g).
 */
public final class UpdateCommand implements Command {

    /** The default GitHub repo that hosts jeno's releases. */
    private static final String RELEASES_API_DEFAULT =
            "https://api.github.com/repos/dzb/jeno-cargo/releases/latest";

    /** The release trust anchor embedded in the binary (key id 32E14D9E14549456). */
    /** Set only by the tar verifier, so the Windows installer does not refetch it. */
    private Minisign.PublicKeyValue verifiedPublicKey;

    private static final String RELEASE_MINISIGN_PUBLIC_KEY =
            "RWQy4U2eFFSUVox2uuaOTOifXR2xXfRtcC8m35DwGG0KwEgJhtoc/ETP";

    /**
     * GitHub's release assets have taken tens of seconds to appear at the CDN
     * edge (two releases measured 20–60s). Five tries with 500ms, 2s, 4s and 8s
     * between them give the asset about fifteen seconds to show up, and still
     * fail in bounded time.
     *
     * <p>The waits are injectable ({@code -Djeno.update.backoff.ms=1,1,1,1}) so
     * the retry tests do not spend those fifteen seconds proving the logic.
     */
    private static final int DOWNLOAD_ATTEMPTS = 5;
    private static final long[] BACKOFF_MS = {500L, 2_000L, 4_000L, 8_000L};

    /** Bounds for every update HTTP request; tests shorten these by property. */
    private static final long CONNECT_TIMEOUT_MS = 10_000L;
    private static final long REQUEST_TIMEOUT_MS = 120_000L;

    // HTTP/1.1 on purpose: the update check reads one JSON document; HTTP/2's
    // multiplexing buys nothing and it failed on this machine where HTTP/1.1
    // succeeded on every attempt (the same GitHub release path the store hit).
    // One client is reused per distinct connect-timeout setting so repeated
    // invocations in the same JVM do not create a selector thread each time.
    private static final Map<Duration, HttpClient> HTTP_CLIENTS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final HttpClient http;

    @Inject
    public UpdateCommand() {
        Duration timeout = connectTimeout();
        this.http = HTTP_CLIENTS.computeIfAbsent(timeout, ms -> HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(ms)
                .build());
    }

    /**
     * The releases URL — overridable for in-house mirrors and the hermetic
     * update test ({@code -Djeno.update.api=<full releases/latest URL>}).
     */
    private static String releasesApi() {
        return System.getProperty("jeno.update.api", RELEASES_API_DEFAULT);
    }

    /**
     * The release-check request. Sends a User-Agent (GitHub asks for a
     * descriptive one) and attaches a token when one is configured for this
     * host — without one, GitHub answers 403 as soon as the shared exit IP has
     * spent its 60 anonymous requests for the hour.
     */
    private static HttpRequest releaseCheckRequest() {
        URI uri = URI.create(releasesApi());
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout())
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "jeno/" + Jeno.VERSION)
                .GET();
        String authorization = authorizationFor(uri);
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return builder.build();
    }

    /**
     * Credentials for the release-check URL. An explicit per-host entry in
     * credentials.toml wins; GitHub's own API falls back to
     * JENO_GITHUB_TOKEN (or -Djeno.github.token). Mirrors never receive the
     * GitHub token: only github.com and api.github.com are trusted with it.
     */
    static String authorizationFor(URI uri) {
        String configured = ReadAuth.authorizationFor(uri.toString());
        if (configured != null) {
            return configured;
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!"api.github.com".equals(host) && !"github.com".equals(host)) {
            return null;
        }
        String token = GitHubReleases.token();
        return token == null || token.isBlank() ? null : "Bearer " + token;
    }

    /**
     * A 403 from GitHub's API is nearly always the anonymous rate limit, not a
     * permission problem: say so, say when it resets, and name the fix.
     * Secondary (abuse) limits come with Retry-After; those get their own line.
     */
    static String checkFailureMessage(HttpResponse<?> response) {
        int status = response.statusCode();
        if (status == 403 || status == 429) {
            String remaining = response.headers().firstValue("x-ratelimit-remaining").orElse(null);
            String reset = response.headers().firstValue("x-ratelimit-reset").orElse(null);
            if ("0".equals(remaining) && reset != null) {
                try {
                    long resetEpoch = Long.parseLong(reset.trim());
                    long waitMinutes = Math.max(0,
                            (resetEpoch - System.currentTimeMillis() / 1000 + 59) / 60);
                    String clock = DateTimeFormatter.ofPattern("HH:mm")
                            .format(Instant.ofEpochSecond(resetEpoch).atZone(ZoneId.systemDefault()));
                    return "cannot check for updates — GitHub API rate limit exceeded "
                            + "(unauthenticated requests: 60/hour); resets at " + clock
                            + " (in " + waitMinutes + " min). "
                            + "Set JENO_GITHUB_TOKEN to raise the limit to 5000/hour";
                } catch (NumberFormatException ignored) {
                    // fall through to the generic 403 message
                }
            }
            String retryAfter = response.headers().firstValue("retry-after").orElse(null);
            if (retryAfter != null) {
                return "cannot check for updates — GitHub asked to slow down; retry after "
                        + retryAfter + "s";
            }
        }
        return "cannot check for updates (GitHub answered " + status + ")";
    }

    @Override
    public String name() {
        return "upgrade";
    }

    @Override
    public String[] aliases() {
        return new String[]{"update"};
    }

    @Override
    public boolean supportsOffline() {
        return false;
    }

    @Override
    public String summary() {
        return "check for a newer release and self-upgrade";
    }

    @Override
    public Command.Category category() {
        return Command.Category.MAINTAIN;
    }

    @Override
    public int order() {
        return 20;
    }

    @Override
    public CommandCapabilities capabilities() {
        return CommandCapabilities.builder()
                .json()
                .network(CommandCapabilities.NetworkMode.ALWAYS)
                .writes(CommandCapabilities.WriteScope.USER_INSTALL)
                .workspace(CommandCapabilities.WorkspaceMode.GLOBAL)
                .build();
    }

    @Override
    public String terminatedOptionMessage(List<String> args, String arg) {
        return "upgrade takes --check only — got '" + arg + "'";
    }

    @Override
    public int execute(List<String> args) {
        boolean checkOnly = false;
        boolean json = args.contains("--json");
        for (String arg : args) {
            switch (arg) {
                case "--check" -> checkOnly = true;
                case "--json" -> { }
                default -> {
                    String message = "upgrade takes --check only — got '" + arg + "'";
                    if (json) {
                        JsonResult.error("upgrade", 2, "USAGE", message).emit(2);
                    } else {
                        System.err.println(Ui.errPrefix() + message);
                    }
                    return 2;
                }
            }
        }

        String latest;
        ReleaseAsset asset;
        Map<String, Object> releaseMap = null;
        boolean legacyLayout = false;
        try {
            HttpResponse<String> response = http.send(
                    releaseCheckRequest(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return fail(json, 1, "UPDATE_CHECK_FAILED", checkFailureMessage(response));
            }
            var map = JsonUtils.parseObject(response.body()).toMap();
            releaseMap = map;
            latest = String.valueOf(map.get("tag_name"));
            String latestVersion = latest == null ? null
                    : (latest.startsWith("v") ? latest.substring(1) : latest);
            asset = findReleaseAsset(map, latestVersion);
            legacyLayout = hasLegacyAsset(map);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return fail(json, 1, "NETWORK_FAILED",
                    "cannot reach GitHub — check your network connection");
        } catch (IllegalArgumentException e) {
            return fail(json, 1, "UPDATE_CHECK_FAILED",
                    "invalid update API URL — " + e.getMessage());
        }

        if (latest == null || latest.isBlank() || "null".equals(latest)) {
            return fail(json, 1, "RELEASE_INVALID", "GitHub returned no release tag");
        }
        String latestVersion = latest.startsWith("v") ? latest.substring(1) : latest;
        if (!com.jujin.jeno.resolve.Versions.isNativeSemver(latestVersion)) {
            return fail(json, 1, "RELEASE_INVALID",
                    "GitHub returned a release tag that is not semver: '" + latest + "'");
        }
        boolean updateAvailable =
                com.jujin.jeno.resolve.Versions.compareNative(latestVersion, Jeno.VERSION) > 0;

        if (checkOnly) {
            if (json) {
                emitResult(json, latestVersion, updateAvailable, true, false, false);
            } else if (latestVersion.equals(Jeno.VERSION)) {
                System.out.println("Jeno " + Jeno.VERSION + " — already at the latest version");
            } else if (updateAvailable) {
                System.out.println("Jeno " + Jeno.VERSION + " → " + latestVersion
                        + " — update available");
            } else {
                System.out.println("Jeno " + Jeno.VERSION + " — latest release is " + latestVersion);
            }
            return 0;
        }

        if (!updateAvailable) {
            if (json) {
                emitResult(json, latestVersion, false, false, false, false);
            } else {
                System.out.println("Jeno " + Jeno.VERSION + " — already at the latest version");
            }
            return 0;
        }

        if (asset == null) {
            String message = legacyLayout
                    ? "release " + latest + " uses the old jeno-bin-* asset name — "
                        + "this release predates the Jeno layout; install it manually once, "
                        + "then upgrade again"
                    : "release " + latest + " is missing "
                        + String.join(", ", missingAssets(releaseMap, latestVersion))
                        + " — install it manually once, then upgrade again";
            return fail(json, 1, "RELEASE_ASSET_MISSING", message);
        }

        if (json) {
            String versionToInstall = latestVersion;
            ReleaseAsset assetToInstall = asset;
            JsonCapture.Result captured = JsonCapture.run(() ->
                    install(versionToInstall, assetToInstall));
            if (captured.exitCode() != 0) {
                JsonResult.error("upgrade", captured.exitCode(), "UPGRADE_FAILED", captured.message())
                        .emit(captured.exitCode());
                return captured.exitCode();
            }
            emitResult(json, latestVersion, true, false, true, true);
            return 0;
        }

        System.out.println("upgrading " + Jeno.VERSION + " → " + latestVersion + " ...");
        return install(latestVersion, asset);
    }

    private void emitResult(boolean json, String latestVersion, boolean updateAvailable,
                            boolean checkOnly, boolean upgraded, boolean applied) {
        JsonResult.start("upgrade")
                .put("checkOnly", checkOnly)
                .put("currentVersion", Jeno.VERSION)
                .put("latestVersion", latestVersion)
                .put("updateAvailable", updateAvailable)
                .put("upgraded", upgraded)
                .put("takesEffectNextInvocation", upgraded)
                .emit(0);
    }

    private int fail(boolean json, int exit, String code, String message) {
        if (json) {
            JsonResult.error("upgrade", exit, code, message).emit(exit);
        } else {
            System.err.println(Ui.errPrefix() + message);
        }
        return exit;
    }

    private int install(String latestVersion, ReleaseAsset asset) {
        Path tempTar = null;
        Path tempDir = null;
        try {
            Fetch fetch = downloadWithRetry(asset.tarUrl());
            if (fetch.body() == null) {
                System.err.println(Ui.errPrefix() + "download failed: " + fetch.failure());
                if (fetch.propagationLikely()) {
                    System.err.println("  the release asset may not have propagated yet — "
                            + "retry in a moment; if it keeps failing, download it from "
                            + asset.tarUrl());
                }
                return 1;
            }

            Fetch checksum = downloadWithRetry(asset.shaUrl());
            if (checksum.body() == null) {
                System.err.println(Ui.errPrefix() + "cannot read " + asset.shaUrl()
                        + " — " + checksum.failure());
                if (checksum.propagationLikely()) {
                    System.err.println("  the release asset may not have propagated yet — "
                            + "retry in a moment; if it keeps failing, download it from "
                            + asset.shaUrl());
                }
                return 1;
            }
            String expected = new String(checksum.body(), java.nio.charset.StandardCharsets.UTF_8)
                    .strip().split("\\s+")[0].toLowerCase(java.util.Locale.ROOT);
            String actual = ArtifactStore.sha256(fetch.body());
            if (!actual.equals(expected)) {
                System.err.println(Ui.errPrefix() + "sha256 mismatch for " + asset.tarUrl()
                        + " — expected " + expected + ", got " + actual);
                return 1;
            }

            String signatureFailure = verifyReleaseSignature(asset, fetch.body());
            if (signatureFailure != null) {
                System.err.println(Ui.errPrefix() + signatureFailure);
                return 1;
            }

            if (isWindows()) {
                Fetch installer = downloadWithRetry(asset.installerUrl());
                if (installer.body() == null) {
                    System.err.println(Ui.errPrefix() + "download of install.ps1 failed: "
                            + installer.failure());
                    return 1;
                }
                String installerFailure = verifyInstallerSignature(asset, installer.body());
                if (installerFailure != null) {
                    System.err.println(Ui.errPrefix() + installerFailure);
                    return 1;
                }
                Path ps1 = null;
                try {
                    ps1 = Files.createTempFile("jeno-install-", ".ps1");
                    Files.write(ps1, installer.body());
                    Process install = installProcess(ps1);
                    int exit = waitFor(install);
                    if (exit != 0) {
                        System.err.println(Ui.errPrefix() + "installation failed (exit " + exit + ")");
                        return 1;
                    }
                } finally {
                    if (ps1 != null) {
                        try {
                            Files.deleteIfExists(ps1);
                        } catch (IOException ignored) {
                            // best-effort cleanup must not turn a completed
                            // installation into a reported failure
                        }
                    }
                }
                System.out.println("upgraded to Jeno " + latestVersion
                        + " — takes effect on the next Jeno invocation");
                return 0;
            }

            // download to temp
            tempTar = Files.createTempFile("jeno-upgrade-", ".tar.gz");
            Files.write(tempTar, fetch.body());

            // extract to temp
            tempDir = Files.createTempDirectory("jeno-upgrade-");
            Process tar = new ProcessBuilder("tar", "-xzf", tempTar.toString(),
                    "-C", tempDir.toString()).inheritIO().start();
            if (waitFor(tar) != 0) {
                System.err.println(Ui.errPrefix() + "extraction failed");
                return 1;
            }

            // The new package calls its POSIX installer install.sh. A package
            // with only install.sh predates the Jeno layout and needs one manual
            // install (documented in RELEASE.md).
            Path installScript = tempDir.resolve("jeno-" + latestVersion + "/install.sh");
            try (Stream<Path> stream = Files.walk(tempDir, 2)) {
                installScript = stream
                        .filter(path -> path.getFileName().toString().equals("install.sh"))
                        .findFirst()
                        .orElse(installScript);
            }
            if (!Files.isRegularFile(installScript)) {
                System.err.println(Ui.errPrefix() + "release " + latestVersion
                        + " has no install.sh — it predates the Jeno layout; "
                        + "install that release manually once, then upgrade again");
                return 1;
            }
            Process install = installProcess(installScript);
            int exit = waitFor(install);

            if (exit != 0) {
                System.err.println(Ui.errPrefix() + "installation failed (exit " + exit + ")");
                return 1;
            }
            System.out.println("upgraded to Jeno " + latestVersion
                    + " — takes effect on the next Jeno invocation");
            return 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            System.err.println(Ui.errPrefix() + "upgrade failed: " + e.getMessage());
            return 1;
        } finally {
            // the temp tree goes away whether the upgrade succeeded, failed or
            // was interrupted; nothing half-downloaded outlives the command
            if (tempTar != null) {
                try {
                    Files.deleteIfExists(tempTar);
                } catch (IOException e) {
                    // best-effort cleanup
                }
            }
            deleteTree(tempDir);
        }
    }

    /** The release asset, or the reason it could not be fetched. */
    private record Fetch(byte[] body, String failure, boolean propagationLikely) {}

    /**
     * The tarball download, retried. A just-created release asset can be
     * missing from the CDN (404) or cut off at the edge for a few seconds;
     * both are transient, so an IOException (EOF, reset, timeout), 404,
     * 5xx and 429 are retried with the short back-off. Authentication or
     * request errors (401/403/422) are client-side facts and are not retried.
     * The releases API lookup is deliberately still one-shot.
     */
    private Fetch downloadWithRetry(String url) throws InterruptedException {
        long[] backoff = backoffMillis();
        String lastFailure = "no attempt made";
        boolean propagationLikely = false;
        for (int attempt = 1; attempt <= DOWNLOAD_ATTEMPTS; attempt++) {
            try {
                URI uri;
                try {
                    uri = URI.create(url);
                } catch (IllegalArgumentException e) {
                    return new Fetch(null, "invalid URL " + url + ": " + e.getMessage(), false);
                }
                HttpResponse<byte[]> response = http.send(
                        HttpRequest.newBuilder(uri)
                                .timeout(requestTimeout()).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                int status = response.statusCode();
                if (status == 200) {
                    return new Fetch(response.body(), null, false);
                }
                boolean transientStatus = status == 404 || status >= 500 || status == 429;
                lastFailure = "server answered " + status;
                if (!transientStatus) {
                    return new Fetch(null, lastFailure, false);
                }
                propagationLikely = true;
            } catch (IOException e) {
                lastFailure = e.getMessage() == null ? e.getClass().getSimpleName()
                        : e.getMessage();
                propagationLikely = true;
            }
            if (attempt < DOWNLOAD_ATTEMPTS) {
                System.err.println("download attempt " + attempt + " failed ("
                        + lastFailure + ") — retrying");
                Thread.sleep(backoff[Math.min(attempt - 1, backoff.length - 1)]);
            }
        }
        return new Fetch(null, lastFailure, propagationLikely);
    }

    static Duration connectTimeout() {
        return Duration.ofMillis(timeoutMillis("jeno.update.connect.timeout.ms",
                CONNECT_TIMEOUT_MS));
    }

    static Duration requestTimeout() {
        return Duration.ofMillis(timeoutMillis("jeno.update.request.timeout.ms",
                REQUEST_TIMEOUT_MS));
    }

    private static long timeoutMillis(String property, long fallback) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(value.strip());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** The shipped back-off, or the test override when one is set. */
    static long[] backoffMillis() {
        String override = System.getProperty("jeno.update.backoff.ms");
        if (override != null && !override.isBlank()) {
            try {
                long[] values = java.util.Arrays.stream(override.split(","))
                        .map(String::strip)
                        .filter(part -> !part.isEmpty())
                        .mapToLong(Long::parseLong)
                        .filter(value -> value >= 0)
                        .toArray();
                if (values.length > 0) {
                    return values;
                }
            } catch (NumberFormatException ignored) {
                // malformed test/tuning property: use the shipped bounds
            }
        }
        return BACKOFF_MS;
    }

    private static void deleteTree(Path root) {
        if (root == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    // best-effort cleanup
                }
            });
        } catch (IOException e) {
            // best-effort cleanup
        }
    }

    /** Waits for an upgrade child; an interrupt kills it instead of leaking it. */
    private static int waitFor(Process process) throws InterruptedException {
        try {
            return process.waitFor();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            throw e;
        }
    }

    /**
     * The installer subprocess. {@code -Djeno.update.home=<dir>} redirects the
     * packaged install.sh's {@code $HOME} — the hermetic-update-test seam
     * (and an off-home install root, should one ever be wanted).
     */
    private static Process installProcess(Path installScript) throws IOException {
        ProcessBuilder builder;
        if (isWindows()) {
            String powershell = System.getProperty("jeno.update.powershell", "powershell");
            builder = new ProcessBuilder(powershell, "-NoProfile",
                    "-ExecutionPolicy", "Bypass", "-File", installScript.toString());
            // pwsh prepends its own modules to PSModulePath. A child Windows
            // PowerShell 5.1 then resolves Microsoft.PowerShell.Utility from
            // pwsh's incompatible module and Get-FileHash fails. Give the
            // child the stock 5.1 module path; install.ps1 itself no longer
            // depends on that cmdlet (0.3.11), but the old one did.
            builder.environment().put("PSModulePath", cleanModulePath(System.getenv()));
            String home = System.getProperty("jeno.update.home");
            if (home != null && !home.isBlank()) {
                // The Windows installer resolves its install root from
                // USERPROFILE; redirect it alongside the POSIX HOME seam so
                // upgrade tests stay hermetic on both platforms.
                builder.environment().put("USERPROFILE", home);
            }
        } else {
            String shell = System.getProperty("jeno.update.shell", "bash");
            builder = new ProcessBuilder(shell, installScript.toString());
            String home = System.getProperty("jeno.update.home");
            if (home != null && !home.isBlank()) {
                builder.environment().put("HOME", home);
            }
        }
        return builder.inheritIO().start();
    }

    /** The stock Windows PowerShell 5.1 module path, never pwsh's. */
    static String cleanModulePath(java.util.Map<String, String> env) {
        String systemRoot = env.getOrDefault("SystemRoot", "C:\\Windows");
        String programFiles = env.getOrDefault("ProgramFiles", "C:\\Program Files");
        return systemRoot + "\\System32\\WindowsPowerShell\\v1.0\\Modules;"
                + programFiles + "\\WindowsPowerShell\\Modules";
    }

    private static boolean isWindows() {
        String override = System.getProperty("jeno.update.os");
        if (override != null) {
            return override.equalsIgnoreCase("windows");
        }
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .contains("win");
    }

    /**
     * The embedded trust anchor. The override exists for crypto tests only and
     * requires {@code jeno.update.test}; production ignores any publickey
     * property, so an attacker cannot swap the key through JVM options.
     */
    static String trustedPublicKeyText() {
        return Boolean.getBoolean("jeno.update.test")
                ? System.getProperty("jeno.update.publickey", RELEASE_MINISIGN_PUBLIC_KEY)
                : RELEASE_MINISIGN_PUBLIC_KEY;
    }

    private static Minisign.PublicKeyValue trustedPublicKey() {
        return Minisign.parsePublicKey(trustedPublicKeyText());
    }

    /**
     * Verifies the tar if the release carries both signature assets. A release
     * with neither falls back to sha256 with an explicit warning; a release
     * with only one is malformed. The downloaded public key must equal the key
     * embedded in this binary — key rotation is an out-of-band decision.
     */
    private String verifyReleaseSignature(ReleaseAsset asset, byte[] tar)
            throws InterruptedException {
        verifiedPublicKey = null;
        if (asset.signatureUrl() == null && asset.publicKeyUrl() == null) {
            System.err.println("warning: this release is unsigned — only sha256 was checked");
            return null;
        }
        if (asset.signatureUrl() == null || asset.publicKeyUrl() == null) {
            return "release has only one signature asset — expected both .minisig and minisign.pub";
        }
        Fetch signature = downloadWithRetry(asset.signatureUrl());
        if (signature.body() == null) {
            return "cannot read " + asset.signatureUrl() + " — " + signature.failure();
        }
        Fetch publicKey = downloadWithRetry(asset.publicKeyUrl());
        if (publicKey.body() == null) {
            return "cannot read " + asset.publicKeyUrl() + " — " + publicKey.failure();
        }
        try {
            Minisign.PublicKeyValue trusted = trustedPublicKey();
            Minisign.PublicKeyValue downloaded = Minisign.parsePublicKey(
                    new String(publicKey.body(), java.nio.charset.StandardCharsets.UTF_8));
            if (!downloaded.sameAs(trusted)) {
                return "release signing key changed — verify the new key out of band before upgrading";
            }
            if (!Minisign.verify(tar, new String(signature.body(),
                    java.nio.charset.StandardCharsets.UTF_8), downloaded)) {
                return "release signature verification failed for " + asset.tarUrl();
            }
            verifiedPublicKey = downloaded;
        } catch (RuntimeException e) {
            return "release signature could not be verified — " + e.getMessage();
        }
        return null;
    }

    /**
     * The Windows installer is code, so it needs its own signature. A signed
     * tar with an unsigned installer is rejected; a wholly unsigned release
     * keeps the sha256-only warning path (the tar verifier already printed it).
     */
    private String verifyInstallerSignature(ReleaseAsset asset, byte[] installer)
            throws InterruptedException {
        if (asset.installerSigUrl() == null) {
            return asset.signatureUrl() == null ? null
                    : "signed release has no install.ps1.minisig — refusing to execute it";
        }
        if (asset.signatureUrl() == null || asset.publicKeyUrl() == null) {
            return "install.ps1.minisig exists without a tar signature or minisign.pub";
        }
        Fetch signature = downloadWithRetry(asset.installerSigUrl());
        if (signature.body() == null) {
            return "cannot read " + asset.installerSigUrl() + " — " + signature.failure();
        }
        Minisign.PublicKeyValue downloaded = verifiedPublicKey;
        try {
            if (downloaded == null) {
                Fetch publicKey = downloadWithRetry(asset.publicKeyUrl());
                if (publicKey.body() == null) {
                    return "cannot read " + asset.publicKeyUrl() + " — " + publicKey.failure();
                }
                downloaded = Minisign.parsePublicKey(
                        new String(publicKey.body(), java.nio.charset.StandardCharsets.UTF_8));
            }
            Minisign.PublicKeyValue trusted = trustedPublicKey();
            if (!downloaded.sameAs(trusted)) {
                return "release signing key changed — verify the new key out of band before upgrading";
            }
            if (!Minisign.verify(installer, new String(signature.body(),
                    java.nio.charset.StandardCharsets.UTF_8), downloaded)) {
                return "install.ps1 signature verification failed — refusing to execute it";
            }
        } catch (RuntimeException e) {
            return "install.ps1 signature could not be verified — " + e.getMessage();
        }
        return null;
    }

    private record ReleaseAsset(String tarUrl, String shaUrl, String installerUrl,
                                String signatureUrl, String publicKeyUrl,
                                String installerSigUrl) {}

    private java.util.List<String> missingAssets(Map<String, Object> release, String version) {
        java.util.Set<String> present = new java.util.HashSet<>();
        if (release.get("assets") instanceof List<?> assets) {
            for (Object asset : assets) {
                if (asset instanceof Map<?, ?> assetMap) {
                    present.add(String.valueOf(assetMap.get("name")));
                }
            }
        }
        java.util.List<String> missing = new java.util.ArrayList<>();
        for (String name : List.of("jeno-" + version + ".tar.gz",
                "jeno-" + version + ".tar.gz.sha256", "install.ps1")) {
            if (!present.contains(name)) {
                missing.add(name);
            }
        }
        return missing;
    }

    private boolean hasLegacyAsset(Map<String, Object> release) {
        if (release.get("assets") instanceof List<?> assets) {
            for (Object asset : assets) {
                if (asset instanceof Map<?, ?> assetMap
                        && String.valueOf(assetMap.get("name")).startsWith("jeno-bin-")) {
                    return true;
                }
            }
        }
        return false;
    }

    private ReleaseAsset findReleaseAsset(Map<String, Object> release, String version) {
        if (release.get("assets") instanceof List<?> assets) {
            String tarName = "jeno-" + version + ".tar.gz";
            String shaName = tarName + ".sha256";
            String ps1Name = "install.ps1";
            String sigName = tarName + ".minisig";
            String pubName = "minisign.pub";
            String installerSigName = "install.ps1.minisig";
            String tar = null;
            String sha = null;
            String ps1 = null;
            String sig = null;
            String pub = null;
            String installerSig = null;
            for (Object asset : assets) {
                if (asset instanceof Map<?, ?> assetMap) {
                    Object rawName = assetMap.get("name");
                    Object rawUrl = assetMap.get("browser_download_url");
                    if (!(rawName instanceof String name) || name.isBlank()
                            || !(rawUrl instanceof String url) || url.isBlank()) {
                        continue;
                    }
                    if (name.equals(tarName)) {
                        tar = url;
                    } else if (name.equals(shaName)) {
                        sha = url;
                    } else if (name.equals(ps1Name)) {
                        ps1 = url;
                    } else if (name.equals(sigName)) {
                        sig = url;
                    } else if (name.equals(pubName)) {
                        pub = url;
                    } else if (name.equals(installerSigName)) {
                        installerSig = url;
                    }
                }
            }
            if (tar != null && sha != null && ps1 != null) {
                return new ReleaseAsset(tar, sha, ps1, sig, pub, installerSig);
            }
        }
        return null;
    }

}
