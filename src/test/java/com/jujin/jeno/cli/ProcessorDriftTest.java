package com.jujin.jeno.cli;

import com.jujin.jeno.pom.PomSource;
import com.jujin.jeno.resolve.Scope;
import com.jujin.jeno.store.ArtifactStore;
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

        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.writeString(dir.resolve("src/main/java/demo/App.java"),
                "package demo; public final class App {}");
        assertEquals(0, new BuildCommand(store, dir).execute(List.of()),
                "build checks only the processor root; the full closure belongs to tree/verify");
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
    void verifyReportsUnverifiableMetadataInsteadOfMatches(@TempDir Path storeDir)
            throws Exception {
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [deps]
            "com.example:shared" = "1.0.0"

            [build]
            processors = ["com.example:app:1.0.0"]
            """);
        String absent = "a".repeat(64);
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
            """.formatted(absent, absent, absent, absent));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream original = System.out;
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            exit = new VerifyCommand(new ArtifactStore(storeDir), dir).execute(List.of());
        } finally {
            System.setOut(original);
        }
        assertEquals(1, exit);
        org.junit.jupiter.api.Assertions.assertFalse(
                out.toString(StandardCharsets.UTF_8).contains("verify: ok"),
                "unverifiable metadata must not be reported as a match");
    }

    private static String put(Path storeRoot, String pom) throws Exception {
        byte[] bytes = pom.getBytes(StandardCharsets.UTF_8);
        String sha = ArtifactStore.sha256(bytes);
        Files.write(storeRoot.resolve(sha + ".pom"), bytes);
        return sha;
    }

    private static String putJar(Path storeRoot, String name) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("placeholder.txt"));
            zip.write(name.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        byte[] jar = bytes.toByteArray();
        String sha = ArtifactStore.sha256(jar);
        Files.write(storeRoot.resolve(sha + ".jar"), jar);
        return sha;
    }
}
