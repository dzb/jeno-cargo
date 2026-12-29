package com.jujin.jeno.cli;

import com.jujin.jeno.project.DescriptorSource;
import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockedArtifact;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Descriptors already pinned by the lock (local v5 rows are read live); never
 * fetches or guesses one.
 */
final class LockedDescriptorSource implements DescriptorSource {

    private final ArtifactStore store;
    private final Map<String, String> digests = new HashMap<>();
    private final Map<String, Path> localFiles = new HashMap<>();

    LockedDescriptorSource(List<LockedArtifact> locked, ArtifactStore store) {
        this.store = store;
        for (LockedArtifact row : locked) {
            if (row.metaSha256() == null) {
                if (row.sha256() == null && row.isLocal()) {
                    String key = descriptorKey(row.url());
                    if (key.startsWith("file:")) {
                        localFiles.putIfAbsent(key, ArtifactLocations.localPath(
                                key, ArtifactLocations.projectRoot()));
                    }
                }
                continue;
            }
            digests.putIfAbsent(descriptorKey(row.url()), row.metaSha256());
        }
    }

    @Override
    public String descriptor(String url) {
        String key = descriptorKey(url);
        Path local = localFiles.get(key);
        if (local != null) {
            try {
                return Files.readString(local);
            } catch (java.io.IOException e) {
                throw new LockedMetadataUnavailable("local metadata for " + key
                        + " is missing at " + local + " — rebuild or republish it");
            }
        }
        String digest = digests.get(key);
        if (digest != null) {
            Path descriptor = store.findByDigest(digest, ArtifactStore.Kind.DESCRIPTOR);
            if (descriptor == null) {
                throw new LockedMetadataUnavailable("locked metadata for " + key
                        + " is not in the store — run jeno lock with network"
                        + " (or jeno tree) to populate it");
            }
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(descriptor);
            } catch (java.io.IOException e) {
                throw new LockedMetadataUnavailable(
                        "cannot read locked descriptor metadata for " + key
                                + " — " + e.getMessage());
            }
            if (!ArtifactStore.sha256(bytes).equals(digest)) {
                throw new LockedMetadataUnavailable("locked descriptor metadata for " + key
                        + " is corrupted — the store bytes no longer match jeno.lock;"
                        + " run jeno cache purge, then jeno lock");
            }
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        }
        byte[] cached = store.readBytesIfCached(key, ArtifactStore.Kind.DESCRIPTOR);
        if (cached != null) {
            return new String(cached, java.nio.charset.StandardCharsets.UTF_8);
        }
        throw new LockedMetadataUnavailable("locked metadata for " + key
                + " is not cached — run jeno lock with network (or jeno tree) to populate it");
    }

    /** Map the jar URL to the sibling descriptor URL, dropping query/fragment. */
    static String descriptorKey(String url) {
        int query = url.indexOf('?');
        int fragment = url.indexOf('#');
        int cut = query < 0 ? fragment : fragment < 0 ? query : Math.min(query, fragment);
        String base = cut < 0 ? url : url.substring(0, cut);
        return base.endsWith(".jar")
                ? base.substring(0, base.length() - 4) + ".jeno.toml" : url;
    }
}
