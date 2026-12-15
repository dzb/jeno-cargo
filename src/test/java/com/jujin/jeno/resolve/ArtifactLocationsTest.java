package com.jujin.jeno.resolve;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.jujin.jeno.project.Repository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArtifactLocationsTest {

    @Test
    void centralIsTheDefaultBase() {
        assertEquals(ArtifactLocations.CENTRAL_BASE, ArtifactLocations.repositoryBase(Map.of(), null));
        assertEquals("https://nexus.corp.internal/repository/maven/",
                ArtifactLocations.repositoryBase(
                        Map.of("corp", Repository.parse("corp",
                                "https://nexus.corp.internal/repository/maven/")), "corp"));
    }

    @Test
    void mavenLayoutUnderAnyBase() {
        assertEquals(
                "https://repo.maven.apache.org/maven2/com/example/lib-a/1.0.0/lib-a-1.0.0.jar",
                ArtifactLocations.mavenFile(ArtifactLocations.CENTRAL_BASE,
                        "com.example", "lib-a", "1.0.0", "jar"));
        assertEquals(
                "https://nexus.corp.internal/repository/maven2/com/example/lib-a/1.0.0/lib-a-1.0.0.pom",
                ArtifactLocations.mavenFile("https://nexus.corp.internal/repository/maven2",
                        "com.example", "lib-a", "1.0.0", "pom"),
                "a base without a trailing slash is joined with one");
    }

    @Test
    void aClassifierSitsBetweenVersionAndExtension() {
        // Maven's layout: netty-4.1.0-linux-x86_64.jar — the classifier is a
        // dash-separated segment, not an extension prefix. Getting this wrong
        // silently downloads the base jar instead of the native one.
        assertEquals(
                "https://repo.maven.apache.org/maven2/io/netty/netty-transport-native-epoll/"
                        + "4.1.0/netty-transport-native-epoll-4.1.0-linux-x86_64.jar",
                ArtifactLocations.mavenFile(ArtifactLocations.CENTRAL_BASE,
                        "io.netty", "netty-transport-native-epoll", "4.1.0",
                        "linux-x86_64", "jar"));
    }

    @Test
    void aNullClassifierProducesTheBaseJarName() {
        assertEquals(
                ArtifactLocations.mavenFile(ArtifactLocations.CENTRAL_BASE,
                        "com.example", "lib-a", "1.0.0", "jar"),
                ArtifactLocations.mavenFile(ArtifactLocations.CENTRAL_BASE,
                        "com.example", "lib-a", "1.0.0", null, "jar"),
                "no classifier and an explicit null agree");
    }

    @Test
    void localBasesBecomeFileUrls(@TempDir Path tempDir) {
        Path previousRoot = ArtifactLocations.projectRoot();
        ArtifactLocations.useProjectRoot(tempDir.resolve("project"));
        try {
            String url = ArtifactLocations.mavenFile("local:/home/dev/.m2/repository",
                    "com.example", "lib-a", "1.0.0", "jar");
            Path expected = Path.of("/home/dev/.m2/repository/com/example/lib-a/1.0.0/"
                    + "lib-a-1.0.0.jar").toAbsolutePath().normalize();
            assertEquals(expected.toUri().toString(), url,
                    "a local: base is a Maven-layout directory on disk, got: " + url);

            String home = System.getProperty("user.home");
            String tilde = ArtifactLocations.mavenFile("local:~/.m2/repository",
                    "com.example", "lib-a", "1.0.0", "jar");
            Path expectedTilde = Path.of(home, ".m2/repository/com/example/lib-a/1.0.0/"
                    + "lib-a-1.0.0.jar").toAbsolutePath().normalize();
            assertEquals(expectedTilde.toUri().toString(), tilde,
                    "~ expands to the home directory, got: " + tilde);
        } finally {
            ArtifactLocations.useProjectRoot(previousRoot);
        }
    }

    @Test
    void releaseLayoutCarriesTheTag() {
        assertEquals("https://github.com/acme/mylib/releases/download/v1.2.0/mylib-1.2.0.jar",
                ArtifactLocations.releaseFile("https://github.com", "acme", "mylib",
                        "v1.2.0", "1.2.0", "jar"));
        assertEquals("https://github.com/acme/mylib/releases/download/v1.2.0/mylib-1.2.0.jeno.toml",
                ArtifactLocations.releaseFile("https://github.com", "acme", "mylib",
                        "v1.2.0", "1.2.0", "jeno.toml"), "the descriptor travels next to the jar");
    }

    @Test
    void canonicalBaseSeesThroughSpellingOnly() {
        assertEquals(ArtifactLocations.canonicalBase("jeno:https://host/repo/"),
                ArtifactLocations.canonicalBase("jeno:https://HOST/repo"),
                "host case and the trailing slash are spelling");
        assertEquals(ArtifactLocations.canonicalBase("jeno:https://host/repo/"),
                ArtifactLocations.canonicalBase("jeno:https://host:443/repo/"),
                "the default port is spelling");

        assertNotEquals(ArtifactLocations.canonicalBase("jeno:https://host/repo/"),
                ArtifactLocations.canonicalBase("jeno:https://other-host/repo/"),
                "a different host is a different repository");
        assertNotEquals(ArtifactLocations.canonicalBase("jeno:https://host/repo/"),
                ArtifactLocations.canonicalBase("jeno:https://host/other/"),
                "a different path is a different repository");
    }

    @Test
    void scopedProjectRootsDoNotLeakAcrossThreads(@TempDir Path tempDir) throws Exception {
        Path a = Files.createDirectories(tempDir.resolve("project-a"));
        Path b = Files.createDirectories(tempDir.resolve("project-b"));
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(true);
        Runnable aTask = scopedRootTask(a, b, start, ok);
        Runnable bTask = scopedRootTask(b, a, start, ok);
        Thread first = new Thread(aTask, "root-a");
        Thread second = new Thread(bTask, "root-b");
        first.setDaemon(true);
        second.setDaemon(true);
        first.start();
        second.start();
        start.countDown();
        first.join(10_000);
        second.join(10_000);
        assertTrue(!first.isAlive() && !second.isAlive());
        assertTrue(ok.get(), "each thread must always see its own scoped project root");
    }

    private static Runnable scopedRootTask(Path root, Path other, CountDownLatch start,
                                           AtomicBoolean ok) {
        return () -> {
            try {
                start.await(5, TimeUnit.SECONDS);
                for (int i = 0; i < 500; i++) {
                    ArtifactLocations.withProjectRoot(root, () -> {
                        if (!root.equals(ArtifactLocations.projectRoot())) {
                            ok.set(false);
                        }
                        Thread.yield();
                        if (!root.equals(ArtifactLocations.projectRoot())) {
                            ok.set(false);
                        }
                        return null;
                    });
                    if (other.equals(ArtifactLocations.projectRoot())) {
                        ok.set(false);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ok.set(false);
            }
        };
    }

    @Test
    void anUndeclaredRepositoryNameIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ArtifactLocations.repositoryBase(Map.of(), "nope"));
    }
}
