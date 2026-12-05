package com.jujin.jeno.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OldJarCleanupTest {

    @TempDir
    Path dir;

    @Test
    void removesOldVersionedJarsButKeepsConfigAndOtherNames() throws Exception {
        Path lib = Files.createDirectories(dir.resolve("lib"));
        Path current = Files.writeString(lib.resolve("app-1.0.0.jar"), "current");
        Files.writeString(lib.resolve("app-0.9.0.jar"), "old");
        Files.writeString(lib.resolve("app-1.0.0-rc.1.jar"), "old rc");
        Files.writeString(lib.resolve("app-config.jar"), "config");
        Files.writeString(lib.resolve("other-1.0.0.jar"), "other");

        OldJarCleanup.clean(current);

        assertTrue(Files.exists(current));
        assertFalse(Files.exists(lib.resolve("app-0.9.0.jar")));
        assertFalse(Files.exists(lib.resolve("app-1.0.0-rc.1.jar")));
        assertTrue(Files.exists(lib.resolve("app-config.jar")));
        assertTrue(Files.exists(lib.resolve("other-1.0.0.jar")));
    }

    @Test
    void leavesJarsOutsideLibAndClassDirectoriesAlone() throws Exception {
        Path classes = Files.createDirectories(dir.resolve("classes"));
        Path currentClasses = Files.writeString(classes.resolve("app-1.0.0.jar"), "current");
        Files.writeString(classes.resolve("app-0.9.0.jar"), "old");
        OldJarCleanup.clean(currentClasses);
        assertTrue(Files.exists(classes.resolve("app-0.9.0.jar")));

        Path bin = Files.createDirectories(dir.resolve("bin"));
        Path currentBin = Files.writeString(bin.resolve("app-1.0.0.jar"), "current");
        Files.writeString(bin.resolve("app-0.9.0.jar"), "old");
        OldJarCleanup.clean(currentBin);
        assertTrue(Files.exists(bin.resolve("app-0.9.0.jar")));
    }

    @Test
    void handlesANameWithHyphensAndPrereleaseVersion() throws Exception {
        Path lib = Files.createDirectories(dir.resolve("lib"));
        Path current = Files.writeString(lib.resolve("my-app-1.0.0-rc.1.jar"), "current");
        Files.writeString(lib.resolve("my-app-0.9.9.jar"), "old");

        OldJarCleanup.clean(current);

        assertTrue(Files.exists(current));
        assertFalse(Files.exists(lib.resolve("my-app-0.9.9.jar")));
    }
}
