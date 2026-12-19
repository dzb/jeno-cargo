package com.jujin.jeno.resolve;

import com.jujin.jeno.project.Species;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The resolution result: every artifact in the closed graph, selected at
 * exactly one version each (SPEC.md §4.2), with the facts the lockfile, the
 * build and the tree commands need. {@link #artifacts()} is the full closure
 * (the runtime classpath's content), sorted by id; {@link #direct()} is the
 * declared subset — the compile classpath's content (SPEC.md §4.4's strict
 * visibility is "free" here: jeno builds both lists from one graph);
 * {@link #edges()} is the walked graph — parent id to child ids — which is
 * what {@code jeno tree} / {@code jeno why} render. {@link #apiEdges()} is the
 * subset of those edges carrying an explicit {@code [deps-api]} marker; it lets
 * the inspect commands distinguish an implementation edge from an API edge.
 *
 * @param source      where the artifact comes from: {@code central}, an
 *                    jeno-native origin ({@code gh:owner/repo}), or a named
 *                    repository's base URL — the lockfile's {@code source}
 * @param jarUrl      the artifact's download URL
 * @param metadataUrl the pom or descriptor URL (null for bare URL leaves)
 * @param scope       {@link Scope#MAIN} (production reach) or
 *                    {@link Scope#DEV} (test-only reach — never compiled
 *                    against, never packaged, never published)
 * @param replacedFrom replacement target id → old ids substituted by
 *                     {@code [replacements]}; empty when no replacement fired
 */
public record ResolvedGraph(
        List<ResolvedArtifact> artifacts,
        List<ResolvedArtifact> direct,
        Map<String, List<String>> edges,
        Map<String, Set<String>> apiEdges,
        Map<String, Set<String>> replacedFrom) {

    /** Back-compat for callers that only need the walked edge set. */
    public ResolvedGraph(List<ResolvedArtifact> artifacts,
                         List<ResolvedArtifact> direct,
                         Map<String, List<String>> edges) {
        this(artifacts, direct, edges, Map.of(), Map.of());
    }

    /** Back-compat for callers that predate replacement markers. */
    public ResolvedGraph(List<ResolvedArtifact> artifacts,
                         List<ResolvedArtifact> direct,
                         Map<String, List<String>> edges,
                         Map<String, Set<String>> apiEdges) {
        this(artifacts, direct, edges, apiEdges, Map.of());
    }

    public ResolvedGraph {
        if (artifacts == null) {
            artifacts = List.of();
        }
        artifacts = List.copyOf(artifacts);
        if (direct == null) {
            direct = List.of();
        }
        direct = List.copyOf(direct);
        if (edges == null) {
            edges = Map.of();
        }
        edges = Map.copyOf(edges);
        if (apiEdges == null) {
            apiEdges = Map.of();
        }
        apiEdges = Map.copyOf(apiEdges);
        if (replacedFrom == null) {
            replacedFrom = Map.of();
        }
        replacedFrom = Map.copyOf(replacedFrom);
    }

    /** The artifacts a build/run/package sees — everything except dev-only ones. */
    public List<ResolvedArtifact> mainArtifacts() {
        return artifacts.stream().filter(a -> a.scope() == Scope.MAIN).toList();
    }

    /**
     * The compile classpath: declared MAIN requirements plus artifacts reached
     * through an explicit {@code [deps-api]} edge from one of those roots.
     * Ordinary transitive implementation dependencies stay off this list;
     * dev declarations never appear here.
     */
    public List<ResolvedArtifact> compileArtifacts() {
        Map<String, ResolvedArtifact> visible = new java.util.LinkedHashMap<>();
        for (ResolvedArtifact artifact : direct) {
            if (artifact.scope() == Scope.MAIN) {
                visible.put(artifact.id(), artifact);
            }
        }
        for (ResolvedArtifact artifact : artifacts) {
            if (artifact.scope() == Scope.MAIN && artifact.api()) {
                visible.putIfAbsent(artifact.id(), artifact);
            }
        }
        return List.copyOf(visible.values());
    }

    public record ResolvedArtifact(
            String id,
            String version,
            Species species,
            String source,
            String jarUrl,
            String metadataUrl,
            int depth,
            boolean declared,
            Scope scope,
            boolean api,
            boolean processor) {

        /** Back-compat: artifacts built by older callers are MAIN and non-API. */
        public ResolvedArtifact {
            if (scope == null) {
                scope = Scope.MAIN;
            }
            if (scope == Scope.PROCESSOR) {
                processor = true;
            }
        }

        public ResolvedArtifact(String id, String version, Species species, String source,
                                String jarUrl, String metadataUrl, int depth, boolean declared,
                                Scope scope) {
            this(id, version, species, source, jarUrl, metadataUrl, depth, declared, scope,
                    false, scope == Scope.PROCESSOR);
        }

        public ResolvedArtifact(String id, String version, Species species, String source,
                                String jarUrl, String metadataUrl, int depth, boolean declared,
                                Scope scope, boolean api) {
            this(id, version, species, source, jarUrl, metadataUrl, depth, declared, scope,
                    api, scope == Scope.PROCESSOR);
        }

        public ResolvedArtifact(String id, String version, Species species, String source,
                                String jarUrl, String metadataUrl, int depth, boolean declared) {
            this(id, version, species, source, jarUrl, metadataUrl, depth, declared,
                    Scope.MAIN, false);
        }

        /** The lockfile's {@code id} line value, {@code id@version}. */
        public String locked() {
            return id + "@" + version;
        }
    }
}
