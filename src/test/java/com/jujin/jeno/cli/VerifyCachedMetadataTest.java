package com.jujin.jeno.cli;

import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.store.ArtifactStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verify resolves parent/BOM POMs from the store's URL index without fetching. */
class VerifyCachedMetadataTest {

    @TempDir
    Path dir;

    private static final String APP_POM = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <parent>
            <groupId>com.example</groupId><artifactId>parent</artifactId>
            <version>1.0.0</version>
          </parent>
          <groupId>com.example</groupId><artifactId>app</artifactId>
          <version>1.0.0</version>
          <dependencyManagement><dependencies>
            <dependency>
              <groupId>com.example</groupId><artifactId>bom</artifactId>
              <version>1.0.0</version><type>pom</type><scope>import</scope>
            </dependency>
          </dependencies></dependencyManagement>
          <dependencies>
            <dependency>
              <groupId>com.example</groupId><artifactId>shared</artifactId>
            </dependency>
          </dependencies>
        </project>
        """;
    private static final String PARENT_POM = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.example</groupId><artifactId>parent</artifactId>
          <version>1.0.0</version>
        </project>
        """;
    private static final String BOM_POM = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.example</groupId><artifactId>bom</artifactId>
          <version>1.0.0</version>
          <packaging>pom</packaging>
          <dependencyManagement><dependencies>
            <dependency>
              <groupId>com.example</groupId><artifactId>shared</artifactId>
              <version>1.0.0</version>
            </dependency>
          </dependencies></dependencyManagement>
        </project>
        """;
    private static final String SHARED_POM = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.example</groupId><artifactId>shared</artifactId>
          <version>1.0.0</version>
        </project>
        """;

    @Test
    void verifyReadsCachedParentAndBomMetadata(@TempDir Path storeDir) throws Exception {
        Path storeRoot = Files.createDirectories(storeDir);
        ArtifactStore store = new ArtifactStore(storeRoot);
        String appMeta = putMeta(storeRoot, APP_POM);
        String sharedMeta = putMeta(storeRoot, SHARED_POM);
        index(storeRoot, "com.example", "parent", "1.0.0", PARENT_POM);
        index(storeRoot, "com.example", "bom", "1.0.0", BOM_POM);
        String appJar = putJar(storeRoot, "app");
        String sharedJar = putJar(storeRoot, "shared");
        projectAndLock(appJar, appMeta, sharedJar, sharedMeta);

        assertEquals(0, new VerifyCommand(store, dir).execute(List.of()),
                "parent and BOM POMs already cached by the lock are readable offline");
    }

    @Test
    void verifySaysUnverifiedWhenParentMetadataIsNotCached(@TempDir Path storeDir)
            throws Exception {
        Path storeRoot = Files.createDirectories(storeDir);
        ArtifactStore store = new ArtifactStore(storeRoot);
        String appMeta = putMeta(storeRoot, APP_POM);
        String sharedMeta = putMeta(storeRoot, SHARED_POM);
        String appJar = putJar(storeRoot, "app");
        String sharedJar = putJar(storeRoot, "shared");
        projectAndLock(appJar, appMeta, sharedJar, sharedMeta);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream original = System.out;
        int exit;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            exit = new VerifyCommand(store, dir).execute(List.of());
        } finally {
            System.setOut(original);
        }
        String text = out.toString(StandardCharsets.UTF_8);
        assertEquals(1, exit);
        assertTrue(text.contains("not cached"), text);
        assertFalse(text.contains("verify: ok"), text);
    }

    @Test
    void descriptorKeyHandlesQueriesAndNonJarUrls() {
        assertEquals("https://example.invalid/app-1.0.0.jeno.toml",
                LockedDescriptorSource.descriptorKey(
                        "https://example.invalid/app-1.0.0.jar?token=x"));
        assertEquals("https://example.invalid/app-1.0.0.jeno.toml",
                LockedDescriptorSource.descriptorKey(
                        "https://example.invalid/app-1.0.0.jar#fragment"));
        assertEquals("https://example.invalid/download?id=1",
                LockedDescriptorSource.descriptorKey(
                        "https://example.invalid/download?id=1"));
    }

    private void projectAndLock(String appJar, String appMeta, String sharedJar,
                                String sharedMeta) throws Exception {
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [build]
            processors = ["com.example:app:1.0.0"]
            """);
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 4
            [[artifacts]]
            id = "com.example:app"
            version = "1.0.0"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/com/example/app/1.0.0/app-1.0.0.jar"
            sha256 = "%s"
            meta-sha256 = "%s"
            depth = 1
            scope = "processor"
            processor = true

            [[artifacts]]
            id = "com.example:shared"
            version = "1.0.0"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/com/example/shared/1.0.0/shared-1.0.0.jar"
            sha256 = "%s"
            meta-sha256 = "%s"
            depth = 2
            scope = "processor"
            processor = true
            """.formatted(appJar, appMeta, sharedJar, sharedMeta));
    }

    private static String putMeta(Path storeRoot, String pom) throws Exception {
        byte[] bytes = pom.getBytes(StandardCharsets.UTF_8);
        String sha = ArtifactStore.sha256(bytes);
        Files.write(storeRoot.resolve(sha + ".pom"), bytes);
        return sha;
    }

    private static void index(Path storeRoot, String group, String artifact,
                              String version, String pom) throws Exception {
        byte[] bytes = pom.getBytes(StandardCharsets.UTF_8);
        String sha = ArtifactStore.sha256(bytes);
        Files.write(storeRoot.resolve(sha + ".pom"), bytes);
        String url = ArtifactLocations.mavenFile(
                ArtifactLocations.CENTRAL_BASE, group, artifact, version, "pom");
        Path index = Files.createDirectories(storeRoot.resolve("index"));
        Files.writeString(index.resolve(ArtifactStore.sha256(
                url.getBytes(StandardCharsets.UTF_8)) + ".url"), sha + "\n");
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
