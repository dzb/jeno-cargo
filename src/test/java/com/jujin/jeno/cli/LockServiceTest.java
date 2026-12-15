package com.jujin.jeno.cli;

import com.jujin.jeno.resolve.ResolvedGraph;
import com.jujin.jeno.store.ArtifactStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LockServiceTest {

    @TempDir
    Path dir;

    @Test
    void aFailedLockWriteRemovesAManifestThatDidNotExistBefore() throws Exception {
        Path lock = Files.createDirectories(dir.resolve("jeno.lock"));
        // a non-empty directory cannot be replaced by a file, so the lock write fails
        Files.writeString(lock.resolve("keep.txt"), "x");
        LockService service = new LockService(
                new ArtifactStore(dir.resolve("store")), null, null);
        LockService.Prepared prepared = new LockService.Prepared(
                new ResolvedGraph(List.of(), List.of(), Map.of()),
                "[project]\nname = \"demo\"\nversion = \"0.1.0\"\n",
                "# empty\n");

        assertThrows(IllegalStateException.class, () -> service.commit(dir, prepared));

        assertFalse(Files.exists(dir.resolve("jeno.toml")),
                "rollback restores the absence of a manifest it created");
        assertTrue(Files.isDirectory(dir.resolve("jeno.lock")));
    }
}
