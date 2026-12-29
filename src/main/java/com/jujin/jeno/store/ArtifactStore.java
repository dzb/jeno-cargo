package com.jujin.jeno.store;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;

/**
 * The content-addressed store (DESIGN.md §6.1): every downloaded artifact
 * lands as {@code <sha256>.<ext>} under one root, read-only once written, and
 * every concurrent write is guarded by a URL-level file lock. The classpath
 * points straight into the store — nothing is ever copied per project.
 *
 * <p>Downloads are the JDK's own {@link HttpClient} for https and private-network http URLs;
 * {@code file://} URLs (a {@code local:} repository) are read straight from
 * disk. Remote lock rows still pin their bytes through the store; local v5
 * rows are live path sources and deliberately carry no lock digest.
 */
public final class ArtifactStore {

    /** What kind of bytes a URL holds — decides the store file's extension. */
    public enum Kind {
        JAR("jar"), POM("pom"), DESCRIPTOR("jeno.toml"), ARCHIVE("tar.gz");

        private final String extension;

        Kind(String extension) {
            this.extension = extension;
        }

        String extension() {
            return extension;
        }
    }

    private static final Set<java.nio.file.attribute.PosixFilePermission> READ_PERMISSIONS = Set.of(
            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
            java.nio.file.attribute.PosixFilePermission.GROUP_READ,
            java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE,
            java.nio.file.attribute.PosixFilePermission.OTHERS_READ,
            java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE);

    private final Path root;
    private final Path locks;
    /** Per-store-lock queues for callers inside this JVM; FileLock alone is not reentrant. */
    private static final java.util.concurrent.locks.ReentrantLock[] IN_PROCESS_LOCKS =
            new java.util.concurrent.locks.ReentrantLock[256];

    static {
        for (int i = 0; i < IN_PROCESS_LOCKS.length; i++) {
            IN_PROCESS_LOCKS[i] = new java.util.concurrent.locks.ReentrantLock();
        }
    }

    private static java.util.concurrent.locks.ReentrantLock inProcessLock(Path lockFile) {
        int index = Math.floorMod(lockFile.toString().hashCode(), IN_PROCESS_LOCKS.length);
        return IN_PROCESS_LOCKS[index];
    }
    /**
     * URL → digest, persisted: without it every fresh process re-downloads
     * every pom even when the bytes are already on disk.
     */
    private final UrlIndex index;
    // HTTP/1.1 on purpose: a store download is one file, so multiplexing buys
    // nothing — and HTTP/2 was observed failing on GitHub release assets after
    // the redirect (EOF while reading, then a connect timeout), while HTTP/1.1
    // answered 200 on every attempt on the same machine and URL.
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(java.time.Duration.ofSeconds(10))
            .build();

    /** Bounds for store HTTP requests; the property is the shared test/CI seam. */
    private static java.time.Duration requestTimeout() {
        long millis = Long.getLong("jeno.http.request.timeout.ms", 120_000L);
        millis = Math.max(100L, Math.min(120_000L, millis));
        return java.time.Duration.ofMillis(millis);
    }
    /** The digests of everything this session downloaded — the lockfile's source of truth. */
    private final Map<String, String> digestByUrl = new ConcurrentHashMap<>();
    /** Content-addressed store files never change, so their text is cached per path. */
    private final Map<Path, String> textCache = new ConcurrentHashMap<>();

    /**
     * When true, {@link #ensure} answers from the store or fails — it never
     * touches the network. Set once per process by the CLI ({@code --offline}),
     * because "may this run reach the network" is a property of the run, not of
     * one store instance.
     *
     * <p>Offline is not "prefer local": a miss is an error naming what is
     * missing. A silent fallback to the network would make the flag a lie, and
     * a silent downgrade to a partial build would be worse.
     */
    private static volatile boolean offline;

    /** Puts the whole process in offline mode. Called once, from the entry point. */
    public static void goOffline() {
        offline = true;
    }

    /** Whether this process refuses network access. */
    public static boolean isOffline() {
        return offline;
    }

    /**
     * Creates a non-mutating handle. The store directories are created on the
     * first write ({@link #ensure}), not here: {@code jeno --help} and other
     * read-only startup paths must work even when the user's cache root is not
     * writable, and a command that only inspects a lock must not leave an empty
     * store behind.
     */
    public ArtifactStore(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.locks = this.root.resolve("locks");
        this.index = new UrlIndex(this.root);
    }

    /** The user's store, wherever {@link Paths} decided it lives. */
    public static ArtifactStore userStore() {
        return new ArtifactStore(Paths.store());
    }

    /**
     * Ensures the content at {@code url} is in the store and returns its path.
     * The digest is remembered for the session — {@code DigestSource} reads it
     * when the lockfile is written.
     *
     * <p>A {@code local:} repository's files are the one thing the durable index
     * must not answer for: a vendored jar or pom is edited in place (that is how
     * the self-bootstrap channel gets updated), and the index only knows "this
     * URL hashed to X last time", so a hit would serve stale bytes forever.
     * Online, those URLs are re-read and re-hashed on every run; offline, the
     * index is still consulted, because it is the only way a moved checkout can
     * find bytes it already has (SPEC §1.5).
     */
    public Path ensure(String url, Kind kind) {
        boolean localFile = url.startsWith("file:");
        String key = cacheKey(url);
        if (!localFile) {
            String known = digestByUrl.get(key);
            if (known != null) {
                Path cached = root.resolve(known + "." + kind.extension());
                if (Files.isRegularFile(cached)) {
                    return cached;  // this session already fetched this URL
                }
            }
        }
        // The durable index answers the same question across processes. A hit
        // means the bytes are on disk AND we know what they hashed to — no
        // network, no re-hash.
        if (offline || !localFile) {
            String indexed = index.lookup(url, kind.extension(), root);
            if (indexed != null && localFile && offline && !indexMatchesLocal(url, indexed)) {
                // the relative key is portable across checkouts only while the
                // file behind it still hashes to the recorded digest; a sibling
                // module's file with the same relative tail must not answer
                indexed = null;
            }
            if (indexed != null) {
                digestByUrl.put(key, indexed);
                return root.resolve(indexed + "." + kind.extension());
            }
        }
        if (offline) {
            throw new StoreException(url + " is not in the store and --offline forbids "
                    + "fetching it — run jeno lock without --offline once to fill the store");
        }
        String urlHash = sha256(url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path lockDir;
        try {
            Files.createDirectories(locks);
            // Canonicalize the lock directory so two store handles reached
            // through different symlink spellings share one in-process queue.
            lockDir = locks.toRealPath();
        } catch (IOException e) {
            throw new StoreException("cannot create store lock directory " + locks, e);
        }
        Path lockFile = lockDir.resolve(urlHash + ".lock");
        java.util.concurrent.locks.ReentrantLock queue = inProcessLock(lockFile);
        queue.lock();
        try {
            if (!localFile) {
                String known = digestByUrl.get(key);
                if (known != null) {
                    Path cached = root.resolve(known + "." + kind.extension());
                    if (Files.isRegularFile(cached)) {
                        return cached;  // another thread in this JVM finished the fetch
                    }
                }
                String indexed = index.lookup(url, kind.extension(), root);
                if (indexed != null) {
                    digestByUrl.put(key, indexed);
                    return root.resolve(indexed + "." + kind.extension());
                }
            }
            try {
                try (FileChannel channel = FileChannel.open(lockFile,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        StandardOpenOption.READ);
                     java.nio.channels.FileLock lock = channel.lock()) {
                    if (!lock.isValid()) {
                        throw new IOException("cannot acquire store lock " + lockFile);
                    }
                    // Another process may have completed this URL while we waited
                    // for the cross-process lock.
                    if (!localFile) {
                        String indexed = index.lookup(url, kind.extension(), root);
                        if (indexed != null) {
                            digestByUrl.put(key, indexed);
                            return root.resolve(indexed + "." + kind.extension());
                        }
                    }
                    byte[] bytes = fetch(url);
                    String sha = sha256(bytes);
                    Path target = root.resolve(sha + "." + kind.extension());
                    if (!Files.isRegularFile(target)) {
                        Path temp = Files.createTempFile(root,
                                "part-" + urlHash + "-", ".tmp");
                        boolean placed = false;
                        try {
                            Files.write(temp, bytes);
                            PosixPermissions.trySet(temp, READ_PERMISSIONS);
                            try {
                                try {
                                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                                            StandardCopyOption.REPLACE_EXISTING);
                                } catch (AtomicMoveNotSupportedException e) {
                                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                                }
                                placed = true;
                            } catch (IOException e) {
                                // Another URL serving the same bytes may have placed the
                                // content-addressed target concurrently. Same digest means
                                // same immutable content, so that is success, not a failure.
                                if (!Files.isRegularFile(target)) {
                                    throw e;
                                }
                            }
                        } finally {
                            if (!placed) {
                                try {
                                    Files.deleteIfExists(temp);
                                } catch (IOException ignored) {
                                    // best-effort cleanup of the failed staging file
                                }
                            }
                        }
                    }
                    // Record the URL mapping only after the content-addressed target
                    // exists, so cache prune can never see an index entry without its
                    // artifact and delete it mid-download.
                    index.record(url, sha);
                    digestByUrl.put(key, sha);
                    return target;
                }
            } catch (IOException e) {
                throw new StoreException("cannot store " + url, e);
            }
        } finally {
            queue.unlock();
        }
    }

    /**
     * The store path of an already-pinned digest — the lock-hit fast path
     * (SPEC.md §4.2 #7): no resolution, no download, one existence check.
     */
    public Path findByDigest(String sha256, Kind kind) {
        Path target = root.resolve(sha256 + "." + kind.extension());
        return Files.isRegularFile(target) ? target : null;
    }

    /**
     * Every locked jar: remote rows verified byte-for-byte against their
     * pinned sha256, v5 local rows checked as live files — the shared
     * pre-build/package gate (SPEC.md §4.2 #2). Throws with the next action
     * when the store is missing a file, a copy drifted, or a local file is gone.
     */
    public Map<String, Path> verifiedJars(List<LockedArtifact> locked) {
        return verifiedJars(locked, artifact -> false,
                com.jujin.jeno.resolve.ArtifactLocations.projectRoot());
    }

    /**
     * The jar map, skipping rows the caller has replaced by something else —
     * a workspace module supplies its own classes, so demanding its locked jar
     * from the store would fail a build that never needs it.
     */
    public Map<String, Path> verifiedJars(List<LockedArtifact> locked,
                                          java.util.function.Predicate<LockedArtifact> skip) {
        return verifiedJars(locked, skip,
                com.jujin.jeno.resolve.ArtifactLocations.projectRoot());
    }

    /** Same, with the module root that relative {@code file:} rows resolve against. */
    public Map<String, Path> verifiedJars(List<LockedArtifact> locked,
                                          java.util.function.Predicate<LockedArtifact> skip,
                                          Path projectRoot) {
        Map<String, Path> jars = new LinkedHashMap<>();
        for (LockedArtifact artifact : locked) {
            if (skip.test(artifact)) {
                continue;
            }
            if (!artifact.hasDigest()) {
                if (!artifact.url().startsWith("file:")) {
                    throw new StoreException("jeno.lock row " + artifact.id()
                            + " has no sha256 — run jeno lock");
                }
                Path local = com.jujin.jeno.resolve.ArtifactLocations.localPath(
                        artifact.url(), projectRoot);
                if (!Files.isRegularFile(local)) {
                    throw new StoreException(artifact.id() + "@" + artifact.version()
                            + " local artifact " + local
                            + " is missing — rebuild or republish it");
                }
                jars.put(artifact.id(), local);
                continue;
            }
            Path jar = findByDigest(artifact.sha256(), Kind.JAR);
            if (jar == null) {
                throw new StoreException(artifact.id() + "@" + artifact.version()
                        + " is not in the store — run jeno lock");
            }
            if (!sha256(jar).equals(artifact.sha256())) {
                throw new StoreException("the store copy of " + artifact.id() + "@"
                        + artifact.version() + " does not match the locked sha256 — the store "
                        + "is corrupted; run jeno cache purge, then jeno lock");
            }
            jars.put(artifact.id(), jar);
        }
        return jars;
    }

    /** The digest recorded for a URL this session downloaded. */
    public String digestOf(String url) {
        return digestByUrl.get(cacheKey(url));
    }

    /** Whether the file a relative {@code file:} row names still has this digest. */
    private static boolean indexMatchesLocal(String url, String sha) {
        try {
            Path source = com.jujin.jeno.resolve.ArtifactLocations.localPath(
                    url, com.jujin.jeno.resolve.ArtifactLocations.projectRoot());
            return Files.isRegularFile(source) && sha256(source).equals(sha);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * The identity of a URL for the session cache and the durable index. A
     * relative {@code file:vendor/…} row means "this path inside <em>the</em>
     * project", so two workspace modules that write the same relative tail point
     * at different bytes — the key carries the project root, or the second
     * module would silently receive the first one's artifact. Absolute URLs are
     * already unique and stay as written.
     */
    private static String cacheKey(String url) {
        if (!url.startsWith("file:") || url.startsWith("file://")) {
            return url;
        }
        Path absolute = com.jujin.jeno.resolve.ArtifactLocations.localPath(
                url, com.jujin.jeno.resolve.ArtifactLocations.projectRoot());
        return "file:" + absolute;
    }

    /**
     * The bytes at {@code url} if this store's URL index already knows them.
     * Unlike {@link #ensure}, this never fetches and never writes: a miss is
     * null. It is the read-only path used by {@code verify} for parent/BOM
     * metadata that the lock itself does not list.
     */
    public byte[] readBytesIfCached(String url, Kind kind) {
        String indexed = index.lookup(url, kind.extension(), root);
        if (indexed == null) {
            return null;
        }
        Path target = root.resolve(indexed + "." + kind.extension());
        if (!Files.isRegularFile(target)) {
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(target);
            if (!sha256(bytes).equals(indexed)) {
                throw new StoreException("cached " + url + " is corrupted — the store bytes"
                        + " no longer match their content digest; run jeno cache purge,"
                        + " then jeno lock");
            }
            return bytes;
        } catch (IOException e) {
            throw new StoreException("cannot read cached " + url + " from the store", e);
        }
    }

    /**
     * The text at {@code url}. Remote metadata goes through the store; a
     * {@code file:} URL (local repository metadata) is read live from disk and
     * never copied into the content-addressed store, matching v5 live local
     * rows.
     */
    public String readText(String url, Kind kind) {
        if (url.startsWith("file:")) {
            Path source = com.jujin.jeno.resolve.ArtifactLocations.localPath(
                    url, com.jujin.jeno.resolve.ArtifactLocations.projectRoot());
            try {
                return Files.readString(source);
            } catch (IOException e) {
                throw new StoreException("cannot read " + url, e);
            }
        }
        try {
            Path file = ensure(url, kind);
            String cached = textCache.get(file);
            if (cached != null) {
                return cached;
            }
            String text = Files.readString(file);
            textCache.put(file, text);
            return text;
        } catch (IOException e) {
            throw new StoreException("cannot read " + url + " from the store", e);
        }
    }

    private byte[] fetch(String url) {
        List<String> candidates;
        try {
            candidates = SourceMirrors.candidates(url);
        } catch (RuntimeException e) {
            throw new StoreException("cannot resolve a mirror for " + url + " — "
                    + e.getMessage(), e);
        }
        StoreException last = null;
        for (String candidate : candidates) {
            try {
                return fetchOne(candidate);
            } catch (StoreException e) {
                last = e;
            }
        }
        throw last != null ? last : new StoreException("cannot fetch " + url);
    }

    private byte[] fetchOne(String url) {
        if (url.startsWith("file:")) {
            // A lock row may be relative (file:vendor/…): expand it against the
            // project root. The URL string itself — exactly as the lock wrote it —
            // stays the index key, so a store warmed in one checkout answers in
            // another.
            try {
                return Files.readAllBytes(
                        com.jujin.jeno.resolve.ArtifactLocations.localPath(
                                url, com.jujin.jeno.resolve.ArtifactLocations.projectRoot()));
            } catch (IOException | IllegalArgumentException e) {
                throw new StoreException("cannot read " + url, e);
            }
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new StoreException("invalid URL " + url + ": " + e.getMessage(), e);
        }
        // https everywhere, plus plain http only on literal private-network
        // addresses (localhost/LAN) — the rule lives in Repository.
        boolean privateHttp = com.jujin.jeno.project.Repository.isLocalNetworkHttp(url);
        if (!url.startsWith("https://") && !privateHttp) {
            throw new StoreException("only https, file: and private-network http URLs are "
                    + "fetched, got " + url);
        }
        String authorization;
        try {
            authorization = ReadAuth.authorizationFor(url);
        } catch (IllegalArgumentException e) {
            throw new StoreException("cannot read credentials for " + url + " — "
                    + e.getMessage(), e);
        }
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                    .timeout(requestTimeout()).GET();
            if (authorization != null) {
                request.header("Authorization", authorization);
            }
            HttpResponse<byte[]> response = HTTP.send(request.build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new StoreException(url + " answered " + response.statusCode()
                        + " (Jeno pins exact released artifacts)", response.statusCode());
            }
            return response.body();
        } catch (IOException e) {
            throw new StoreException("download failed: " + url, e);
        } catch (IllegalArgumentException e) {
            throw new StoreException("invalid HTTP request for " + url + ": "
                    + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StoreException("download interrupted: " + url, e);
        }
    }

    /** The sha256 of bytes, as 64 lowercase hex characters. */
    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available on a JDK", e);
        }
    }

    /** The sha256 of a file's bytes, as 64 lowercase hex characters. */
    public static String sha256(Path file) {
        try (InputStream input = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available on a JDK", e);
        }
    }
}
