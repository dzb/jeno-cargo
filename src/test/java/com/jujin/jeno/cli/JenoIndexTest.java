package com.jujin.jeno.cli;

import com.jujin.jeno.project.Repository;
import com.jujin.jeno.resolve.ArtifactLocations;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JenoIndexTest {

    @TempDir
    Path dir;

    @org.junit.jupiter.api.BeforeEach
    void isolatePaths() {
        com.jujin.jeno.store.Paths.useForTesting(dir.resolve("store"),
                dir.resolve("sources"), dir.resolve("locks"));
    }

    @AfterEach
    void resetProjectRoot() {
        ArtifactLocations.useProjectRoot(Path.of("").toAbsolutePath());
        com.jujin.jeno.store.Paths.resetForTesting();
    }

    @Test
    void parsesAndSortsVersions() {
        JenoIndex.Index index = JenoIndex.parse("""
            schemaVersion = 1
            name = "widget"
            versions = ["1.2.0", "1.0.0", "1.1.0"]
            """, "widget", "memory");

        assertEquals(List.of("1.0.0", "1.1.0", "1.2.0"), index.versions());
        assertEquals("""
            schemaVersion = 1
            name = "widget"
            versions = ["1.0.0", "1.1.0", "1.2.0"]
            """, JenoIndex.render(index));
    }

    @Test
    void localUpdateIsReadableAndIdempotent() {
        Repository repository = Repository.parse("mine",
                "jeno:local:" + dir.resolve("repo"));
        JenoIndex.update(repository, "widget", "1.0.0");
        JenoIndex.update(repository, "widget", "1.2.0");
        JenoIndex.update(repository, "widget", "1.2.0");

        JenoIndex.Index index = JenoIndex.read(repository, "widget");
        assertEquals(List.of("1.0.0", "1.2.0"), index.versions());
        assertTrue(Files.isRegularFile(
                dir.resolve("repo/widget/index.jeno.toml")));
    }

    @Test
    void concurrentLocalUpdatesDoNotLoseVersions() throws Exception {
        Repository repository = Repository.parse("mine",
                "jeno:local:" + dir.resolve("concurrent-repo"));
        int count = 8;
        var start = new java.util.concurrent.CountDownLatch(1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread[] workers = new Thread[count];
        for (int i = 0; i < count; i++) {
            String version = "1.0." + i;
            workers[i] = new Thread(() -> {
                try {
                    start.await();
                    JenoIndex.update(repository, "widget", version);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });
            workers[i].start();
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join(10_000);
            assertTrue(!worker.isAlive(), "update worker finished");
        }
        assertEquals(null, failure.get(),
                failure.get() == null ? "" : failure.get().toString());
        assertEquals(List.of("1.0.0", "1.0.1", "1.0.2", "1.0.3",
                        "1.0.4", "1.0.5", "1.0.6", "1.0.7"),
                JenoIndex.read(repository, "widget").versions());
    }

    @Test
    void groupedCoordinatesLiveUnderTheGroupPath() {
        Repository repository = Repository.parse("mine",
                "jeno:local:" + dir.resolve("repo"));
        JenoIndex.update(repository, "jujin8/widget", "1.0.0");

        assertTrue(Files.isRegularFile(
                dir.resolve("repo/jujin8/widget/index.jeno.toml")));
        JenoIndex.Index index = JenoIndex.read(repository, "jujin8/widget");
        assertEquals("widget", index.name());
        assertEquals(List.of("1.0.0"), index.versions());
    }

    @Test
    void missingAndMalformedIndexesHaveDistinctOutcomes() {
        Repository repository = Repository.parse("mine",
                "jeno:local:" + dir.resolve("repo"));
        assertThrows(JenoIndex.IndexUnavailable.class,
                () -> JenoIndex.read(repository, "widget"));

        Path index = dir.resolve("repo/widget/index.jeno.toml");
        try {
            Files.createDirectories(index.getParent());
            Files.writeString(index, "schemaVersion = 1\nname = \"widget\"\nversions = [\"bad\"]\n");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        assertThrows(JenoIndex.IndexException.class,
                () -> JenoIndex.read(repository, "widget"));
    }

    @Test
    void artifactNamesCannotEscapeTheRepositoryPath() {
        Repository repository = Repository.parse("mine",
                "jeno:local:" + dir.resolve("repo"));
        assertThrows(JenoIndex.IndexException.class,
                () -> JenoIndex.read(repository, "../widget"));
    }
}
