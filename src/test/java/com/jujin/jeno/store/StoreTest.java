package com.jujin.jeno.store;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The store's contract (DESIGN.md §6.1): content-addressed files, one fetch
 * per URL, read-only once written, https everywhere except the loopback.
 */
class StoreTest {

    @TempDir
    Path temp;

    @Test
    void constructingAStoreDoesNotTouchTheFilesystem() {
        Path root = temp.resolve("untouched-store");

        new ArtifactStore(root);

        assertTrue(!Files.exists(root),
                "a store handle is cheap until the first write; read-only commands must not create it");
    }

    @Test
    void downloadsOncePerUrlAndStoresByDigest() throws Exception {
        byte[] jar = "jar-bytes-1".getBytes();
        HttpServer server = serve("/lib-a-1.0.0.jar", jar);
        try {
            ArtifactStore store = new ArtifactStore(temp.resolve("store"));
            String url = "http://localhost:" + server.getAddress().getPort() + "/lib-a-1.0.0.jar";

            Path stored = store.ensure(url, ArtifactStore.Kind.JAR);
            assertEquals(ArtifactStore.sha256(jar),
                    stored.getFileName().toString().replace(".jar", ""),
                    "the store file is named by the content digest");
            assertEquals(ArtifactStore.sha256(jar), store.digestOf(url));
            if (Files.getFileAttributeView(stored,
                    java.nio.file.attribute.PosixFileAttributeView.class) != null) {
                assertEquals("r-xr-xr-x", PosixFilePermissions.toString(
                                Files.getPosixFilePermissions(stored)),
                        "a stored artifact is read-only and executable-as-zip");
            }
            assertTrue(Files.readString(stored).startsWith("jar-bytes"));

            // a second ensure must not reach the network again
            store.ensure(url, ArtifactStore.Kind.JAR);
            assertEquals(1, requests.get(), "the store answers the second lookup from disk");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void concurrentEnsuresOfOneUrlShareTheStoreLockWithoutOverlappingErrors() throws Exception {
        byte[] jar = "concurrent-jar-bytes".getBytes();
        int threads = 4;
        var hits = new AtomicInteger();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(pool);
        server.createContext("/race.jar", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(200, jar.length);
            try (var out = exchange.getResponseBody()) {
                out.write(jar);
            }
        });
        server.start();
        try {
            ArtifactStore store = new ArtifactStore(temp.resolve("race-store"));
            String url = "http://localhost:" + server.getAddress().getPort() + "/race.jar";
            var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Thread[] workers = new Thread[threads];
            Path[] results = new Path[threads];
            for (int i = 0; i < threads; i++) {
                int index = i;
                workers[i] = new Thread(() -> {
                    try {
                        results[index] = store.ensure(url, ArtifactStore.Kind.JAR);
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                });
                workers[i].start();
            }
            for (Thread worker : workers) {
                worker.join(10_000);
                assertTrue(!worker.isAlive(), "worker finished without deadlock");
            }
            assertEquals(null, failure.get(),
                    failure.get() == null ? "" : failure.get().toString());
            Path expected = temp.resolve("race-store").resolve(
                    ArtifactStore.sha256(jar) + ".jar");
            for (Path result : results) {
                assertEquals(expected, result);
            }
            assertTrue(Files.readString(expected).equals("concurrent-jar-bytes"));
            assertEquals(1, hits.get(), "callers in one JVM share a single download");
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDifferentUrlsWithTheSameBytesShareOneStoredTarget() throws Exception {
        byte[] jar = "shared-identical-bytes".getBytes();
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/one.jar", exchange -> {
            exchange.sendResponseHeaders(200, jar.length);
            try (var out = exchange.getResponseBody()) {
                out.write(jar);
            }
        });
        server.createContext("/two.jar", exchange -> {
            exchange.sendResponseHeaders(200, jar.length);
            try (var out = exchange.getResponseBody()) {
                out.write(jar);
            }
        });
        server.start();
        try {
            ArtifactStore store = new ArtifactStore(temp.resolve("same-bytes-store"));
            String base = "http://localhost:" + server.getAddress().getPort();
            String first = base + "/one.jar";
            String second = base + "/two.jar";
            var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Thread[] workers = new Thread[6];
            for (int i = 0; i < workers.length; i++) {
                String url = i % 2 == 0 ? first : second;
                workers[i] = new Thread(() -> {
                    try {
                        store.ensure(url, ArtifactStore.Kind.JAR);
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                });
                workers[i].start();
            }
            for (Thread worker : workers) {
                worker.join(10_000);
                assertTrue(!worker.isAlive());
            }
            assertEquals(null, failure.get(),
                    failure.get() == null ? "" : failure.get().toString());
            Path target = temp.resolve("same-bytes-store")
                    .resolve(ArtifactStore.sha256(jar) + ".jar");
            assertTrue(Files.isRegularFile(target));
            assertEquals("shared-identical-bytes", Files.readString(target));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void symlinkedStoreAliasesShareTheSameInProcessUrlLock() throws Exception {
        byte[] jar = "aliased-store-bytes".getBytes();
        int threads = 4;
        var hits = new AtomicInteger();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(pool);
        server.createContext("/alias.jar", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(200, jar.length);
            try (var out = exchange.getResponseBody()) {
                out.write(jar);
            }
        });
        server.start();
        try {
            Path real = Files.createDirectories(temp.resolve("alias-real-store"));
            Path alias = temp.resolve("alias-link-store");
            try {
                Files.createSymbolicLink(alias, real);
            } catch (UnsupportedOperationException | IOException noLinks) {
                return;  // symlinks unavailable on this filesystem
            }
            ArtifactStore first = new ArtifactStore(real);
            ArtifactStore second = new ArtifactStore(alias);
            String url = "http://localhost:" + server.getAddress().getPort() + "/alias.jar";
            var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Thread[] workers = new Thread[threads];
            for (int i = 0; i < threads; i++) {
                ArtifactStore store = i % 2 == 0 ? first : second;
                workers[i] = new Thread(() -> {
                    try {
                        store.ensure(url, ArtifactStore.Kind.JAR);
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                });
                workers[i].start();
            }
            for (Thread worker : workers) {
                worker.join(10_000);
                assertTrue(!worker.isAlive());
            }
            assertEquals(null, failure.get(),
                    failure.get() == null ? "" : failure.get().toString());
            assertEquals(1, hits.get(), "aliases of one store share a single download");
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    void changingALocalFileIsNotMaskedByTheTextCache() throws Exception {
        Path local = temp.resolve("local.meta");
        Files.writeString(local, "first");
        Path storeRoot = temp.resolve("text-cache-store");
        ArtifactStore store = new ArtifactStore(storeRoot);
        String url = local.toUri().toString();

        assertEquals("first", store.readText(url, ArtifactStore.Kind.POM));
        assertFalse(Files.exists(storeRoot),
                "local metadata is read live, not copied into the store");

        Files.writeString(local, "second");
        assertEquals("second", store.readText(url, ArtifactStore.Kind.POM),
                "local files are re-read and re-hashed; the cache is keyed by immutable store path");
        assertFalse(Files.exists(storeRoot), "still no store write");
    }

    @Test
    void fileUrlsCopyThroughTheStoreWithTheSameDigestDiscipline() throws Exception {
        Path local = temp.resolve("fixture.jar");
        Files.writeString(local, "local-jar-bytes");
        ArtifactStore store = new ArtifactStore(temp.resolve("store"));

        Path stored = store.ensure(local.toUri().toString(), ArtifactStore.Kind.JAR);

        assertEquals(ArtifactStore.sha256(local), store.digestOf(local.toUri().toString()));
        assertEquals(-1L, Files.mismatch(local, stored), "the bytes are copied verbatim");
        assertTrue(Files.exists(stored));
    }

    @Test
    void plainHttpOutsideTheLoopbackIsRejected() {
        ArtifactStore store = new ArtifactStore(temp.resolve("store"));
        StoreException ex = assertThrows(StoreException.class,
                () -> store.ensure("http://example.com/lib-1.0.jar", ArtifactStore.Kind.JAR));
        assertTrue(ex.getMessage().contains("only https"), "got: " + ex.getMessage());
    }

    @Test
    void aMalformedUrlIsAStoreExceptionNotAnUncheckedParserError() {
        ArtifactStore store = new ArtifactStore(temp.resolve("store"));
        StoreException ex = assertThrows(StoreException.class,
                () -> store.ensure("https://[bad", ArtifactStore.Kind.JAR));
        assertTrue(ex.getMessage().contains("invalid URL"), "got: " + ex.getMessage());
    }

    @Test
    void aMissingRemoteFileIsANamedFailure() throws Exception {
        HttpServer server = serve("/missing.jar", "x".getBytes());
        try {
            ArtifactStore store = new ArtifactStore(temp.resolve("store"));
            String url = "http://localhost:" + server.getAddress().getPort() + "/gone.jar";
            StoreException ex = assertThrows(StoreException.class,
                    () -> store.ensure(url, ArtifactStore.Kind.JAR));
            assertTrue(ex.getMessage().contains("answered 404"), "got: " + ex.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void configuredReadCredentialsReachTheHttpRequest() throws Exception {
        byte[] jar = "private-jar".getBytes();
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/private.jar", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!"Bearer secret-token".equals(auth)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, jar.length);
            try (var out = exchange.getResponseBody()) {
                out.write(jar);
            }
        });
        server.start();
        Path credentials = temp.resolve("credentials.toml");
        Files.writeString(credentials, """
            [hosts."localhost"]
            token = "secret-token"
            """);
        System.setProperty("jeno.credentials", credentials.toString());
        ReadAuth.reloadForTesting();
        try {
            String url = "http://localhost:" + server.getAddress().getPort() + "/private.jar";
            Path stored = new ArtifactStore(temp.resolve("private-store"))
                    .ensure(url, ArtifactStore.Kind.JAR);
            assertEquals(ArtifactStore.sha256(jar), ArtifactStore.sha256(stored));
        } finally {
            server.stop(0);
            System.clearProperty("jeno.credentials");
            ReadAuth.reloadForTesting();
        }
    }

    @Test
    void aSourceMirrorAnswersUnderTheLogicalUrl() throws Exception {
        byte[] jar = "mirror-jar-bytes".getBytes();
        HttpServer mirror = serve("/lib-a-1.0.0.jar", jar);
        Path mirrors = temp.resolve("mirrors.toml");
        Files.writeString(mirrors, """
            [mirrors]
            "https://origin.example/" = "http://localhost:%d/"
            """.formatted(mirror.getAddress().getPort()));
        System.setProperty("jeno.mirrors", mirrors.toString());
        SourceMirrors.reloadForTesting();
        try {
            String logical = "https://origin.example/lib-a-1.0.0.jar";
            Path stored = new ArtifactStore(temp.resolve("mirror-store"))
                    .ensure(logical, ArtifactStore.Kind.JAR);
            assertEquals(ArtifactStore.sha256(jar), ArtifactStore.sha256(stored));
            assertEquals(1, requests.get(), "the mirror, not the unavailable origin, was used");
        } finally {
            System.clearProperty("jeno.mirrors");
            SourceMirrors.reloadForTesting();
            mirror.stop(0);
        }
    }

    private HttpServer serve(String path, byte[] body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext(path, exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }

    private final AtomicInteger requests = new AtomicInteger();
}
