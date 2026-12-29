package com.jujin.jeno.store;

import com.jujin.jeno.project.DescriptorSource;

/**
 * The jeno-native metadata source: remote descriptors are fetched through the
 * store and pin their sha256 during resolution; local {@code file:}
 * descriptors are read live from disk (lock v5 keeps local rows digest-free).
 */
public final class StoreDescriptorSource implements DescriptorSource {

    private final ArtifactStore store;

    public StoreDescriptorSource(ArtifactStore store) {
        this.store = store;
    }

    @Override
    public String descriptor(String url) {
        return store.readText(url, ArtifactStore.Kind.DESCRIPTOR);
    }
}
