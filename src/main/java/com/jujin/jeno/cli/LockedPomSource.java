package com.jujin.jeno.cli;

import com.jujin.jeno.pom.PomSource;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockedArtifact;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * POMs already pinned by the lock, read by digest from the store.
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
        LockedArtifact row = rows.get(groupId + ":" + artifactId + ":" + version);
        if (row == null || row.metaSha256() == null) {
            throw new IllegalStateException("no locked pom metadata for "
                    + groupId + ":" + artifactId + ":" + version);
        }
        Path pom = store.findByDigest(row.metaSha256(), ArtifactStore.Kind.POM);
        if (pom == null) {
            throw new IllegalStateException("locked pom metadata is not in the store for "
                    + groupId + ":" + artifactId + ":" + version);
        }
        try {
            return Files.readString(pom);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot read locked pom metadata for "
                    + groupId + ":" + artifactId + ":" + version, e);
        }
    }

    private static String coordinate(LockedArtifact row) {
        String[] parts = row.id().split(":", 3);
        return parts.length >= 2
                ? parts[0] + ":" + parts[1] + ":" + row.version() : row.id();
    }
}
