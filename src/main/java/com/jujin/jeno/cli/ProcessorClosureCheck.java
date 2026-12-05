package com.jujin.jeno.cli;

import com.jujin.jeno.pom.Pom;
import com.jujin.jeno.pom.PomDependency;
import com.jujin.jeno.pom.PomSource;
import com.jujin.jeno.pom.Poms;
import com.jujin.jeno.project.Descriptor;
import com.jujin.jeno.project.DescriptorReader;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.Requirement;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockedArtifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Recomputes the processor closure from metadata already in the store.
 *
 * <p>{@code build} and {@code test} must not download metadata while checking
 * that a lock is fresh: their capabilities are network=NEVER and writes=TARGET.
 * This class therefore reads only content-addressed files the lock already
 * names. A row whose metadata is absent is left unverified — it is not a
 * network error and it must not suppress checks on the other rows.
 *
 * <p>The graph is deliberately conservative. We only walk dependency edges
 * that the cached metadata actually declares; a processor=true row that cannot
 * be reached because an intermediate row is uncached remains untouched. Rows
 * that are reached are checked individually.
 */
final class ProcessorClosureCheck {

    private ProcessorClosureCheck() {}

    /** Returns a lock-out-of-date message, or null when every reachable row agrees. */
    static String problem(JenoProject project, List<LockedArtifact> locked,
                          ArtifactStore store) {
        if (project.processorRequirements().isEmpty()) {
            return null;
        }
        Map<String, LockedArtifact> rows = new LinkedHashMap<>();
        for (LockedArtifact row : locked) {
            rows.put(row.id(), row);
        }
        for (Requirement requirement : project.processorRequirements()) {
            LockedArtifact row = rows.get(requirement.id());
            if (row == null || !row.processor()) {
                return "processor '" + requirement.id() + "' is declared in [build].processors"
                        + " but jeno.lock has no processor closure for it — run jeno lock";
            }
        }

        Map<String, Metadata> metadata = new HashMap<>();
        Map<String, List<String>> edges = new HashMap<>();
        for (LockedArtifact row : locked) {
            Metadata meta = Metadata.load(row, store);
            if (meta == null) {
                continue;
            }
            metadata.put(row.id(), meta);
            List<String> children = children(row, meta, locked, store);
            if (children != null) {
                edges.put(row.id(), children);
            }
        }

        Set<String> reachable = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        for (Requirement requirement : project.processorRequirements()) {
            if (reachable.add(requirement.id())) {
                queue.add(requirement.id());
            }
        }
        while (!queue.isEmpty()) {
            String id = queue.removeFirst();
            for (String child : edges.getOrDefault(id, List.of())) {
                if (rows.containsKey(child) && reachable.add(child)) {
                    queue.add(child);
                }
            }
        }

        for (String id : reachable) {
            if (!metadata.containsKey(id)) {
                continue;  // this row cannot be verified locally; leave it alone
            }
            LockedArtifact row = rows.get(id);
            if (!row.processor()) {
                return "jenolock is out of date — processor closure row '" + id
                        + "' lacks processor = true; run jeno lock";
            }
        }
        return null;
    }

    /**
     * Metadata kind/path for a row, read directly from the content-addressed
     * store. Never calls {@link ArtifactStore#ensure}.
     */
    private record Metadata(Kind kind, Path path) {
        enum Kind { POM, DESCRIPTOR }

        static Metadata load(LockedArtifact row, ArtifactStore store) {
            if (row.metaSha256() == null) {
                return null;
            }
            Path pom = store.findByDigest(row.metaSha256(), ArtifactStore.Kind.POM);
            if (pom != null) {
                return new Metadata(Kind.POM, pom);
            }
            Path descriptor = store.findByDigest(row.metaSha256(),
                    ArtifactStore.Kind.DESCRIPTOR);
            return descriptor == null ? null : new Metadata(Kind.DESCRIPTOR, descriptor);
        }
    }

    private static List<String> children(LockedArtifact row, Metadata meta,
                                         List<LockedArtifact> locked, ArtifactStore store) {
        try {
            if (meta.kind() == Metadata.Kind.DESCRIPTOR) {
                Descriptor descriptor;
                try {
                    descriptor = DescriptorReader.parse(
                            Files.readString(meta.path()), row.id(), row.version(), row.source());
                } catch (IOException e) {
                    return null;
                }
                List<String> children = new ArrayList<>();
                for (Requirement requirement : descriptor.requirements()) {
                    children.add(requirement.id());
                }
                return children;
            }
            Map<String, String> poms = new HashMap<>();
            for (LockedArtifact candidate : locked) {
                Metadata candidateMeta = Metadata.load(candidate, store);
                if (candidateMeta != null && candidateMeta.kind() == Metadata.Kind.POM) {
                    poms.put(coordinate(candidate), candidateMeta.path().toString());
                }
            }
            PomSource source = (groupId, artifactId, version, repositoryBase) -> {
                String path = poms.get(groupId + ":" + artifactId + ":" + version);
                if (path == null) {
                    throw new MetadataUnavailable();
                }
                try {
                    return Files.readString(Path.of(path));
                } catch (IOException e) {
                    throw new MetadataUnavailable();
                }
            };
            String[] parts = coordinate(row).split(":", 3);
            Pom pom = Poms.decode(parts[0], parts[1], parts[2], row.source(), source);
            List<String> children = new ArrayList<>();
            for (PomDependency dependency : pom.dependencies()) {
                children.add(dependency.key());
            }
            return children;
        } catch (RuntimeException e) {
            // Missing/unreadable metadata or an unsupported cached POM: leave
            // this row's outgoing edges unknown rather than turning a local
            // freshness check into a fetch or a bogus POM error.
            return null;
        }
    }

    private static String coordinate(LockedArtifact row) {
        String[] parts = row.id().split(":", 3);
        return parts.length >= 2 ? parts[0] + ":" + parts[1] + ":" + row.version() : row.id();
    }

    private static final class MetadataUnavailable extends RuntimeException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;
        MetadataUnavailable() {
            super(null, null, false, false);
        }
    }
}
