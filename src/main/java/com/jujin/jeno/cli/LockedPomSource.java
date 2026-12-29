package com.jujin.jeno.cli;

import com.jujin.jeno.pom.PomSource;
import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockedArtifact;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * POMs already pinned by the lock, read by digest from the store (local v5
 * rows are read live from their repository directory).
 *
 * <p>This is not a resolver or a metadata fallback: it exists so {@code verify}
 * can run the full resolver without violating its network=NEVER contract. A
 * parent or BOM missing from the lock is unavailable here, and that makes the
 * resolution fail visibly instead of being guessed.
 */
final class LockedPomSource implements PomSource {

    private final ArtifactStore store;
    private final Map<String, LockedArtifact> rows = new HashMap<>();

    LockedPomSource(List<LockedArtifact> locked, ArtifactStore store) {
        this.store = store;
        for (LockedArtifact row : locked) {
            rows.put(coordinate(row), row);
        }
    }

    @Override
    public String pomXml(String groupId, String artifactId, String version,
                         String repositoryBase) {
        String coordinate = groupId + ":" + artifactId + ":" + version;
        LockedArtifact row = rows.get(coordinate);
        if (row != null && row.metaSha256() != null) {
            Path pom = store.findByDigest(row.metaSha256(), ArtifactStore.Kind.POM);
            if (pom == null) {
                throw new LockedMetadataUnavailable("locked metadata for " + coordinate
                        + " is not in the store — run jeno lock with network"
                        + " (or jeno tree) to populate it");
            }
            return readVerified(pom, row.metaSha256(), "locked pom metadata for " + coordinate);
        }
        String url = ArtifactLocations.mavenFile(
                repositoryBase, groupId, artifactId, version, "pom");
        if (row != null && row.sha256() == null && row.isLocal()
                && url.startsWith("file:")) {
            return readLocal(ArtifactLocations.localPath(
                    url, ArtifactLocations.projectRoot()), coordinate);
        }
        byte[] cached = store.readBytesIfCached(url, ArtifactStore.Kind.POM);
        if (cached != null) {
            return new String(cached, java.nio.charset.StandardCharsets.UTF_8);
        }
        throw new LockedMetadataUnavailable("locked metadata for " + coordinate
                + " is not cached — run jeno lock with network (or jeno tree) to populate it");

    }

    private static String readLocal(Path file, String coordinate) {
        try {
            return Files.readString(file);
        } catch (java.io.IOException e) {
            throw new LockedMetadataUnavailable("local metadata for " + coordinate
                    + " is missing at " + file + " — rebuild or republish it");
        }
    }

    private static String readVerified(Path file, String expectedDigest, String what) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (java.io.IOException e) {
            throw new LockedMetadataUnavailable("cannot read " + what + " — " + e.getMessage());
        }
        if (!ArtifactStore.sha256(bytes).equals(expectedDigest)) {
            throw new LockedMetadataUnavailable(what + " is corrupted — the store bytes no"
                    + " longer match jeno.lock; run jeno cache purge, then jeno lock");
        }
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String coordinate(LockedArtifact row) {
        String[] parts = row.id().split(":", 3);
        return parts.length >= 2
                ? parts[0] + ":" + parts[1] + ":" + row.version() : row.id();
    }
}
