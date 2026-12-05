package com.jujin.jeno.cli;

import com.jujin.jeno.pom.PomSource;
import com.sun.net.httpserver.HttpServer;
import com.jujin.jeno.resolve.Scope;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.StoreDescriptorSource;
import com.jujin.jeno.store.StorePomSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A lock with a shared processor row whose processor flag was removed. */
class ProcessorDriftTest {

    @TempDir
    Path dir;

    private static final String APP_POM = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.example</groupId>
          <artifactId>app</artifactId>
          <version>1.0.0</version>
          <dependencies>
            <dependency>
              <groupId>com.example</groupId>
              <artifactId>shared</artifactId>
              <version>1.0.0</version>
            </dependency>
          </dependencies>
        </project>
        """;

    private static final String SHARED_POM = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.example</groupId>
          <artifactId>shared</artifactId>
          <version>1.0.0</version>
        </project>
        """;

    @BeforeEach
    void isolateLocks() {
        ProjectLock.useRoot(dir.resolve(".locks"));
    }

    @AfterEach
    void restoreLocks() {
        ProjectLock.useUserRoot();
    }

    @Test
    void buildTreeAndVerifyRejectTheMissingSharedProcessorFlag(@TempDir Path storeDir)
            throws Exception {
        Path storeRoot = Files.createDirectories(storeDir);
        String appMeta = put(storeRoot, APP_POM);
        String sharedMeta = put(storeRoot, SHARED_POM);
        String appJar = putJar(storeRoot, "app");
        String sharedJar = putJar(storeRoot, "shared");
        ArtifactStore store = new ArtifactStore(storeRoot);
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [deps]
            "com.example:shared" = "1.0.0"

            [build]
            processors = ["com.example:app:1.0.0"]
            """);
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 4
            [[artifacts]]
            id = "com.example:app"
            version = "1.0.0"
            source = "central"
            url = "https://example.invalid/app-1.0.0.jar"
            sha256 = "%s"
            meta-sha256 = "%s"
            depth = 1
            scope = "processor"
            processor = true

            [[artifacts]]
            id = "com.example:shared"
            version = "1.0.0"
            source = "central"
            url = "https://example.invalid/shared-1.0.0.jar"
            sha256 = "%s"
            meta-sha256 = "%s"
            depth = 1
            processor = false
            """.formatted(appJar, appMeta, sharedJar, sharedMeta));
        PomSource poms = (group, artifact, version, base) ->
                artifact.equals("app") ? APP_POM : SHARED_POM;

        assertEquals(1, new BuildCommand(store, dir).execute(List.of()),
                "build must reject the stale processor closure");
        assertEquals(1, new TreeCommand(store, poms,
                new StoreDescriptorSource(store), dir).execute(List.of()),
                "tree must reject the stale processor closure");
        assertEquals(1, new VerifyCommand(store, dir).execute(List.of()),
                "verify must reject the stale processor closure");
    }

    @Test
    void verifyRejectsAV3LockWithProcessors(@TempDir Path storeDir) throws Exception {
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [build]
            processors = ["com.example:app:1.0.0"]
            """);
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 3
            """);

        assertEquals(1, new VerifyCommand(new ArtifactStore(storeDir), dir)
                .execute(List.of()));
    }

    @Test
    void buildDoesNotDownloadMetadataWhileCheckingProcessors(@TempDir Path storeDir)
            throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            Path storeRoot = Files.createDirectories(storeDir);
            String appMeta = put(storeRoot, """
                <project>
                  <groupId>com.example</groupId><artifactId>app</artifactId>
                  <version>1.0.0</version>
                </project>
                """);
            String remoteMeta = put(storeRoot, """
                <project>
                  <groupId>com.example</groupId><artifactId>remote</artifactId>
                  <version>1.0.0</version>
                  <parent>
                    <groupId>com.example</groupId><artifactId>parent</artifactId>
                    <version>1.0.0</version>
                  </parent>
                </project>
                """);
            String appJar = putJar(storeRoot, "app");
            String remoteJar = putJar(storeRoot, "remote");
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            Files.writeString(dir.resolve("jeno.toml"), """
                [project]
                name = "demo"
                version = "1.0.0"

                [repos.remote]
                type = "maven"
                url = "%s"

                [deps]
                "com.example:remote" = "remote:1.0.0"

                [build]
                processors = ["com.example:app:1.0.0"]
                """.formatted(base));
            Files.writeString(dir.resolve("jeno.lock"), """
                # jeno-lockfile-version: 4
                [[artifacts]]
                id = "com.example:app"
                version = "1.0.0"
                source = "central"
                url = "https://example.invalid/app-1.0.0.jar"
                sha256 = "%s"
                meta-sha256 = "%s"
                depth = 1
                scope = "processor"
                processor = true

                [[artifacts]]
                id = "com.example:remote"
                version = "1.0.0"
                source = "maven:%s"
                url = "%scom/example/remote/1.0.0/remote-1.0.0.jar"
                sha256 = "%s"
                meta-sha256 = "%s"
                depth = 1
                """.formatted(appJar, appMeta, base, base, remoteJar, remoteMeta));
            ArtifactStore store = new ArtifactStore(storeRoot);

            assertEquals(1, new BuildCommand(store, dir).execute(List.of()),
                    "build fails on the missing source, not on a metadata fetch");
            assertEquals(0, requests.get(),
                    "build's processor check must not fetch metadata");
        } finally {
            server.stop(0);
        }
    }

    private static String put(Path storeRoot, String pom) throws Exception {
        byte[] bytes = pom.getBytes(StandardCharsets.UTF_8);
        String sha = ArtifactStore.sha256(bytes);
        Files.write(storeRoot.resolve(sha + ".pom"), bytes);
        return sha;
    }

    private static String putJar(Path storeRoot, String name) throws Exception {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        String sha = ArtifactStore.sha256(bytes);
        Files.write(storeRoot.resolve(sha + ".jar"), bytes);
        return sha;
    }
}
