package com.jujin.jeno.project;

/**
 * One declaration-level exclusion pattern from {@code [exclusions]} — the
 * {@code group:artifact} pair a dependency's transitive subtree must not bring
 * in. Either side may be the {@code *} wildcard, exactly like Maven's
 * {@code <exclusion>}. A classifier is not part of the pattern: excluding an
 * artifact excludes all of its classifiers.
 */
public record DependencyExclusion(String groupId, String artifactId) {

    public DependencyExclusion {
        if (groupId == null || groupId.isBlank()
                || artifactId == null || artifactId.isBlank()) {
            throw new IllegalArgumentException("exclusion needs a groupId and an artifactId");
        }
    }

    /** Whether this pattern names the given artifact coordinate. */
    public boolean matches(String group, String artifact) {
        return ("*".equals(groupId) || groupId.equals(group))
                && ("*".equals(artifactId) || artifactId.equals(artifact));
    }

    /** The canonical {@code group:artifact} spelling. */
    public String key() {
        return groupId + ":" + artifactId;
    }
}
