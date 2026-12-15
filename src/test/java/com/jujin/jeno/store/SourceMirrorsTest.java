package com.jujin.jeno.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceMirrorsTest {

    @TempDir
    Path dir;

    @AfterEach
    void reset() {
        System.clearProperty("jeno.mirrors");
        SourceMirrors.reloadForTesting();
    }

    @Test
    void theLongestPrefixWinsAndListsPreserveFallbackOrder() throws Exception {
        Path mirrors = dir.resolve("mirrors.toml");
        Files.writeString(mirrors, """
            [mirrors]
            "https://origin.example/" = "https://mirror.example/"
            "https://origin.example/freeway/" = ["https://freeway-mirror.example/", "https://freeway-mirror-2.example/"]
            """);
        System.setProperty("jeno.mirrors", mirrors.toString());
        SourceMirrors.reloadForTesting();

        assertEquals(List.of("https://mirror.example/lib/1/lib-1.jar"),
                SourceMirrors.candidates("https://origin.example/lib/1/lib-1.jar"));
        assertEquals(List.of(
                        "https://freeway-mirror.example/lib/1/lib-1.jar",
                        "https://freeway-mirror-2.example/lib/1/lib-1.jar"),
                SourceMirrors.candidates("https://origin.example/freeway/lib/1/lib-1.jar"));
        assertEquals(List.of("https://unrelated.example/lib/1/lib-1.jar"),
                SourceMirrors.candidates("https://unrelated.example/lib/1/lib-1.jar"));
        assertEquals(List.of("file:vendor/lib/1/lib-1.jar"),
                SourceMirrors.candidates("file:vendor/lib/1/lib-1.jar"));
    }

    @Test
    void malformedMirrorConfigIsRejected() throws Exception {
        Path mirrors = dir.resolve("bad-mirrors.toml");
        Files.writeString(mirrors, "[other]\nx = 1\n");
        System.setProperty("jeno.mirrors", mirrors.toString());
        SourceMirrors.reloadForTesting();
        IllegalArgumentException section = assertThrows(IllegalArgumentException.class,
                () -> SourceMirrors.candidates("https://origin.example/lib.jar"));
        assertTrue(section.getMessage().contains("unknown section [other]"),
                section.getMessage());

        Files.writeString(mirrors, """
            [mirrors]
            "ftp://origin.example/" = "https://mirror.example/"
            """);
        SourceMirrors.reloadForTesting();
        IllegalArgumentException scheme = assertThrows(IllegalArgumentException.class,
                () -> SourceMirrors.candidates("https://origin.example/lib.jar"));
        assertTrue(scheme.getMessage().contains("http"), scheme.getMessage());

        Files.writeString(mirrors, """
            [mirrors]
            "https://origin.example/?x=1" = "https://mirror.example/"
            """);
        SourceMirrors.reloadForTesting();
        IllegalArgumentException query = assertThrows(IllegalArgumentException.class,
                () -> SourceMirrors.candidates("https://origin.example/lib.jar"));
        assertTrue(query.getMessage().contains("query or fragment"), query.getMessage());

        Files.writeString(mirrors, """
            [mirrors]
            "https://origin.example" = "https://mirror.example/?x=1"
            """);
        SourceMirrors.reloadForTesting();
        IllegalArgumentException replacement = assertThrows(IllegalArgumentException.class,
                () -> SourceMirrors.candidates("https://origin.example/lib.jar"));
        assertTrue(replacement.getMessage().contains("query or fragment"),
                replacement.getMessage());

        Files.writeString(mirrors, """
            [mirrors]
            "https://origin.example" = "https://mirror.example/"
            "https://origin.example/" = "https://mirror2.example/"
            """);
        SourceMirrors.reloadForTesting();
        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class,
                () -> SourceMirrors.candidates("https://origin.example/lib.jar"));
        assertTrue(duplicate.getMessage().contains("duplicates"), duplicate.getMessage());
    }
}
