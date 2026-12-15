package com.jujin.jeno.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DistOutputTest {

    @TempDir
    Path dir;

    @Test
    void clearingASymlinkDeletesTheLinkNeverItsTarget() throws Exception {
        Path target = Files.createDirectories(dir.resolve("outside"));
        Path kept = Files.writeString(target.resolve("keep.txt"), "keep");
        Path link = dir.resolve("dist-link");
        Files.createSymbolicLink(link, target);

        DistOutput.clear(link);

        assertFalse(Files.exists(link));
        assertTrue(Files.exists(kept), "the link target tree is untouched");
        assertTrue(Files.isDirectory(target));
    }

    @Test
    void theDeliverablesDirectoryCannotBeASymlink() throws Exception {
        Path outside = Files.createDirectories(dir.resolve("outside-dist"));
        Path target = Files.createDirectories(dir.resolve("target"));
        Files.createSymbolicLink(target.resolve("dist"), outside);

        java.io.IOException error = assertThrows(java.io.IOException.class,
                () -> DistOutput.dist(dir));
        assertTrue(error.getMessage().contains("symbolic link"), error.getMessage());
        assertTrue(Files.isDirectory(outside));
    }
}
