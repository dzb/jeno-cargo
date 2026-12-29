package com.jujin.jeno.store;

import com.jujin.jeno.pom.PomSource;
import com.jujin.jeno.resolve.ArtifactLocations;

/**
 * The metadata source: remote poms are fetched through the store and pin
 * their sha256 during resolution; local {@code file:} poms are read live from
 * disk (lock v5 keeps local rows digest-free).
 */
public final class StorePomSource implements PomSource {

    private final ArtifactStore store;

    public StorePomSource(ArtifactStore store) {
        this.store = store;
    }

    @Override
    public String pomXml(String groupId, String artifactId, String version, String repositoryBase) {
        String url = ArtifactLocations.mavenFile(repositoryBase, groupId, artifactId, version, "pom");
        return store.readText(url, ArtifactStore.Kind.POM);
    }
}
