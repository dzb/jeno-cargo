package com.jujin.jeno.cli;

import com.jujin.jeno.project.DescriptorSource;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockedArtifact;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Descriptors already pinned by the lock; never fetches or guesses one. */
final class LockedDescriptorSource implements DescriptorSource {

    private final ArtifactStore store;
    private final Map<String, String> digests = new HashMap<>();

    LockedDescriptorSource(List<LockedArtifact> locked, ArtifactStore store) {
        this.store = store;
        for (LockedArtifact row : locked) {
            if (row.metaSha256() == null) {
                continue;
            }
            String url = row.url();
            if (url.endsWith(".jar")) {
                digests.put(url.substring(0, url.length() - 4) + ".jeno.toml",
                        row.metaSha256());
            }
        }
    }

    @Override
    public String descriptor(String url) {
        String digest = digests.get(url);
        if (digest == null) {
            throw new IllegalStateException("no locked descriptor metadata for " + url);
        }
        Path descriptor = store.findByDigest(digest, ArtifactStore.Kind.DESCRIPTOR);
        if (descriptor == null) {
            throw new IllegalStateException("locked descriptor metadata is not in the store for "
                    + url);
        }
        try {
            return Files.readString(descriptor);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot read locked descriptor metadata for " + url, e);
        }
    }
}
