package com.jujin.jeno.resolve;

import com.jujin.jeno.cli.LegacyNames;
import com.jujin.jeno.pom.Pom;
import com.jujin.jeno.pom.PomDependency;
import com.jujin.jeno.pom.PomException;
import com.jujin.jeno.pom.PomSource;
import com.jujin.jeno.pom.Poms;
import com.jujin.jeno.project.Descriptor;
import com.jujin.jeno.project.DescriptorReader;
import com.jujin.jeno.project.DependencyExclusion;
import com.jujin.jeno.project.DescriptorSource;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectException;
import com.jujin.jeno.project.Repository;
import com.jujin.jeno.project.Requirement;
import com.jujin.jeno.project.Species;
import com.jujin.jeno.store.StoreException;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The dependency-graph resolver — jeno's three-piece soul in one pass:
 *
 * <ol>
 *   <li><b>Constraint collection</b> — every requirement (declared or
 *       transitive) is gathered with the path that introduced it. Exclusions
 *       are per-path, Maven-style: the same library may arrive under
 *       different exclusion sets, and each set expands its own subtree, so a
 *       subtree removed under one path still enters through another.</li>
 *   <li><b>Semantic-aware MVS</b> — per id, same major takes the max
 *       (Maven ordering); a cross-major demand is a hard conflict with both
 *       paths named. Overrides win first, and retracted jeno-native versions
 *       drop out unless the consumer pinned them directly.</li>
 *   <li><b>Depth budget over the longest path</b> — a node's depth is the
 *       longest chain that reaches it (the honest reading of "how deep is
 *       this library"); cycles are errors, and any node past
 *       {@code max-depth} fails with its full introduction path and the
 *       exits that stay inside the rules.</li>
 * </ol>
 *
 * <p>Strict visibility costs nothing here: the graph keeps the declared
 * artifacts and the closure together, and the build (M3) compiles against
 * the first and runs against the second (DESIGN.md §4.4).
 */
public final class Resolver {

    /** Maven Central's canonical repository base. */
    private static final String CENTRAL_BASE = "https://repo.maven.apache.org/maven2/";

    /**
     * Expansion budget for the collection phase. Exclusion sets are
     * per-path, so pathological graphs can fork combinatorially; a real
     * project never gets near this, and crossing it is a diagnosis, not a
     * hang.
     */
    private static final int MAX_EXPANSIONS = 5_000;

    private Resolver() {}

    public static ResolvedGraph resolve(
            JenoProject project, PomSource pomSource, DescriptorSource descriptorSource) {
        Objects.requireNonNull(project, "project");
        Objects.requireNonNull(pomSource, "pomSource");
        Objects.requireNonNull(descriptorSource, "descriptorSource");
        Session session = new Session(project, pomSource, descriptorSource);
        session.collect();
        Map<String, String> selected = session.select();
        while (session.collectSelected(selected)) {
            selected = session.select();
        }
        return session.graph(selected);
    }

    // ------------------------------------------------------------------
    // one pass of collection, selection and budgeting
    // ------------------------------------------------------------------

    private static final class Session {

        private final JenoProject project;
        private final PomSource pomSource;
        private final DescriptorSource descriptorSource;
        private final Poms.Decoder pomDecoder;

        /** id → (version → metadata); fetched at most once per version. */
        private final Map<String, Map<String, Metadata>> metadataById = new LinkedHashMap<>();
        /** (id, version, exclusion-set) triples whose subtree was already walked. */
        private final Set<Expansion> expanded = new HashSet<>();
        /** Ids that already reported a declared-but-retracted selection. */
        private final Set<String> retractionWarnings = new HashSet<>();
        /** id → species and origin, frozen at the first reference. */
        private final Map<String, Species> speciesById = new LinkedHashMap<>();
        private final Map<String, String> originById = new LinkedHashMap<>();
        /** canonical source identity for each id, and its reverse for aliases. */
        private final Map<String, String> identityById = new LinkedHashMap<>();
        private final Map<String, String> idByIdentity = new LinkedHashMap<>();
        /** id → the requirement shape metadata is fetched with (g/a or owner/repo). */
        private final Map<String, Requirement> templateById = new LinkedHashMap<>();
        /** id + NUL + version → the exact GitHub tag spelling used for that release. */
        private final Map<String, String> ghTagByVersion = new LinkedHashMap<>();
        private final Map<String, List<Constraint>> constraintsById = new LinkedHashMap<>();
        /**
         * The edges the constraints actually walked: parent id → parent
         * version → child ids. Rebuilding edges from metadata would resurrect
         * subtrees a path exclusion removed, so the graph is what the
         * collection phase walked, nothing else.
         */
        private final Map<String, Map<String, Set<String>>> edgesFrom = new LinkedHashMap<>();
        /** parent id → version → children reached through an exported API edge. */
        private final Map<String, Map<String, Set<String>>> apiEdgesFrom = new LinkedHashMap<>();
        /** replacement target id → old ids that were substituted for it. */
        private final Map<String, Set<String>> replacedFrom = new LinkedHashMap<>();
        /** replacement target id → the exact version [replacements] pins it at. */
        private final Map<String, String> replacementPins = new LinkedHashMap<>();
        /** Main artifacts pulled in implicitly by a native :tests declaration. */
        private final Set<String> companionRootIds = new LinkedHashSet<>();
        private int expansions;

        Session(JenoProject project, PomSource pomSource, DescriptorSource descriptorSource) {
            this.project = project;
            this.pomSource = pomSource;
            this.descriptorSource = descriptorSource;
            this.pomDecoder = new Poms.Decoder(pomSource);
            for (Requirement target : project.replacements().values()) {
                replacementPins.putIfAbsent(target.id(), target.version());
            }
        }

        // ----------------------------------------------------------------
        // phase 1 — constraints
        // ----------------------------------------------------------------

        void collect() {
            Deque<Constraint> queue = new ArrayDeque<>();
            // MAIN first: a dev declaration that meets a main artifact one
            // scope later must not flip it to DEV (MAIN wins, Cargo's rule).
            for (Requirement requirement : project.requirements()) {
                addRoot(queue, requirement, "[deps]", true);
            }
            for (Requirement requirement : project.devRequirements()) {
                addRoot(queue, requirement, "[deps-dev]", true);
                if (requirement.nativeTests()) {
                    // The tests jar references the main jar's classes; bring the
                    // main artifact of the same version along as a sibling root
                    // so consumers never have to declare it twice.
                    Requirement companion = requirement.mainCompanion();
                    companionRootIds.add(companion.id());
                    addRoot(queue, companion, "[deps-dev]", true);
                    edgesFrom.computeIfAbsent(requirement.id(), ignored -> new LinkedHashMap<>())
                            .computeIfAbsent(requirement.version(), ignored -> new LinkedHashSet<>())
                            .add(companion.id());
                }
            }
            // annotation processors: their own reach, resolved like any other
            // coordinate so the lockfile pins and verifies them
            for (Requirement requirement : project.processorRequirements()) {
                addRoot(queue, requirement, "[build].processors", false);
            }
            drain(queue);
        }

        /**
         * Queues one declared root. The declaration's replacement (if any)
         * enters the graph in its place, while its [exclusions] stay keyed by
         * the declaration the user wrote. An exclusion set is inherited by
         * every descendant of this root, exactly like a POM's exclusions.
         */
        private void addRoot(Deque<Constraint> queue, Requirement requirement,
                             String group, boolean declared) {
            checkOverride(requirement, group);
            Requirement effective = replace(requirement);
            queue.add(constraint(effective.id(), effective.version(),
                    List.of(display(effective.id(), effective.version())),
                    declared, rootExclusions(requirement.id()), effective));
        }

        /** The [exclusions] declared on one root, in Maven exclusion shape. */
        private static Set<PomDependency.Exclusion> rootExclusions(JenoProject project,
                                                                   String id) {
            List<DependencyExclusion> declared = project.exclusionsFor(id);
            if (declared.isEmpty()) {
                return Set.of();
            }
            Set<PomDependency.Exclusion> exclusions = new LinkedHashSet<>();
            for (DependencyExclusion exclusion : declared) {
                exclusions.add(new PomDependency.Exclusion(
                        exclusion.groupId(), exclusion.artifactId()));
            }
            return Set.copyOf(exclusions);
        }

        private Set<PomDependency.Exclusion> rootExclusions(String id) {
            return rootExclusions(project, id);
        }

        /**
         * Substitutes a requirement whose id is named in [replacements]. The
         * map is already flattened by the manifest parser; the loop still
         * guards hand-built projects against a cycle.
         */
        private Requirement replace(Requirement requirement) {
            Requirement current = requirement;
            Set<String> seen = new HashSet<>();
            while (true) {
                Requirement target = project.replacements().get(current.id());
                if (target == null) {
                    return current;
                }
                if (!seen.add(current.id())) {
                    throw new ResolveException("replacement cycle: "
                            + String.join(" -> ", seen) + " -> " + current.id());
                }
                replacedFrom.computeIfAbsent(target.id(), ignored -> new LinkedHashSet<>())
                        .add(current.id());
                current = target;
            }
        }

        private List<Requirement> effective(List<Requirement> requirements) {
            List<Requirement> mapped = new ArrayList<>(requirements.size());
            for (Requirement requirement : requirements) {
                mapped.add(replace(requirement));
            }
            return mapped;
        }

        /**
         * Expands any selected version that no walked constraint reached yet.
         * An [overrides] pin can select a version none of the original paths
         * referenced, so its own dependencies must be walked before the graph
         * is closed. Returns whether anything new was expanded.
         */
        boolean collectSelected(Map<String, String> selected) {
            Deque<Constraint> queue = new ArrayDeque<>();
            for (Map.Entry<String, String> entry : selected.entrySet()) {
                List<Constraint> constraints = constraintsById.get(entry.getKey());
                if (constraints == null) {
                    continue;
                }
                Set<Set<PomDependency.Exclusion>> seenExclusions = new HashSet<>();
                for (Constraint constraint : constraints) {
                    if (!seenExclusions.add(constraint.exclusions())) {
                        continue;
                    }
                    queue.add(new Constraint(entry.getKey(), entry.getValue(),
                            replaceLast(constraint.path(),
                                    display(entry.getKey(), entry.getValue())),
                            constraint.declared(), constraint.exclusions(),
                            constraint.template()));
                }
            }
            return drain(queue);
        }

        /** Walks queued constraints until every reached subtree is expanded. */
        private boolean drain(Deque<Constraint> queue) {
            boolean expanded = false;
            while (!queue.isEmpty()) {
                Constraint current = queue.poll();
                if (!expand(current)) {
                    continue;  // this version's metadata already expanded under this exclusion set
                }
                expanded = true;
                Metadata metadata = metadata(current.id(), current.version());
                for (Edge edge : metadata.requirements()) {
                    Requirement effective = replace(edge.requirement());
                    if (excluded(current.exclusions(), effective)) {
                        continue;  // an ancestor's exclusion removes this subtree
                    }
                    edgesFrom.computeIfAbsent(current.id(), ignored -> new LinkedHashMap<>())
                            .computeIfAbsent(current.version(), ignored -> new LinkedHashSet<>())
                            .add(effective.id());
                    if (edge.api()) {
                        apiEdgesFrom.computeIfAbsent(current.id(),
                                        ignored -> new LinkedHashMap<>())
                                .computeIfAbsent(current.version(),
                                        ignored -> new LinkedHashSet<>())
                                .add(effective.id());
                    }
                    Set<PomDependency.Exclusion> inherited = new LinkedHashSet<>(current.exclusions());
                    inherited.addAll(edge.exclusions());
                    queue.add(constraint(effective.id(), effective.version(),
                            append(current.path(), display(effective.id(),
                                    effective.version())),
                            false, Set.copyOf(inherited), effective));
                }
            }
            return expanded;
        }

        /**
         * A declared dependency may also be named in [overrides] when the two
         * versions agree: the override then unifies every transitive path on
         * that one version. Different versions are a contradiction.
         */
        private void checkOverride(Requirement requirement, String group) {
            String pinned = project.overrides().get(requirement.id());
            if (pinned == null) {
                return;
            }
            if (!pinned.equals(requirement.version())) {
                throw new ResolveException("'" + requirement.id() + "' is declared at "
                        + requirement.version() + " in " + group + " but pinned at " + pinned
                        + " in [overrides] — make them the same (identical version string)");
            }
        }

        /**
         * Expands one constraint's subtree unless the same version already
         * expanded under the same exclusion set. Central transitives inherit
         * the parent's repository — a corp-hosted library's dependencies live
         * where the library lives.
         */
        private boolean expand(Constraint constraint) {
            if (expansions >= MAX_EXPANSIONS) {
                throw new ResolveException("the dependency graph expanded past " + MAX_EXPANSIONS
                        + " distinct paths — the exclusion sets are forking combinatorially; "
                        + "simplify the exclusions in play");
            }
            if (!expanded.add(new Expansion(constraint.id(), constraint.version(),
                    constraint.exclusions()))) {
                return false;
            }
            expansions++;
            // Metadata is cached per version; the expansion marker is per
            // (version, exclusion set) — they are different facts.
            Map<String, Metadata> byVersion =
                    metadataById.computeIfAbsent(constraint.id(), ignored -> new LinkedHashMap<>());
            if (!byVersion.containsKey(constraint.version())) {
                byVersion.put(constraint.version(), loadMetadata(constraint.id(),
                        constraint.version(), constraint.template()));
            }
            return true;
        }

        private Constraint constraint(
                String id, String version, List<String> path, boolean declared,
                Set<PomDependency.Exclusion> exclusions, Requirement template) {

            Species species = template.species();
            String identity = sourceIdentity(template);
            Species known = speciesById.get(id);
            if (known == null) {
                speciesById.put(id, species);
                originById.put(id, template.origin());
                identityById.put(id, identity);
                templateById.put(id, template);
            } else {
                String knownIdentity = identityById.get(id);
                if (known != species || !Objects.equals(knownIdentity, identity)) {
                    throw new ResolveException("'" + id + "' is referenced as "
                            + knownIdentity + " and " + identity
                            + " — one id, one source; declare one of them or align the source");
                }
            }
            String knownId = idByIdentity.putIfAbsent(identity, id);
            if (knownId != null && !knownId.equals(id)) {
                throw new ResolveException("'" + knownId + "' and '" + id
                        + "' resolve to the same source " + identity
                        + " — one source, one id");
            }
            if (species == Species.GH) {
                String key = id + "\0" + version;
                String previousTag = ghTagByVersion.putIfAbsent(key, template.tag());
                if (previousTag != null && !previousTag.equals(template.tag())) {
                    throw new ResolveException("'" + id + "'@" + version
                            + " is referenced with tags '" + previousTag + "' and '"
                            + template.tag() + "' — one release version, one tag spelling");
                }
            }
            Constraint constraint = new Constraint(id, version, path, declared, exclusions, template);
            constraintsById.computeIfAbsent(id, key -> new ArrayList<>()).add(constraint);
            return constraint;
        }

        /**
         * Canonical source identity for resolution. Manifest aliases are local
         * spelling, not artifact facts: two aliases of one Maven repository (or
         * two spellings of one native base) must not create a false conflict.
         */
        private String sourceIdentity(Requirement template) {
            return switch (template.species()) {
                case CENTRAL -> {
                    if (template.repositoryUrl() != null) {
                        Repository source = Repository.parse(template.repositoryUrl());
                        yield "maven:" + ArtifactLocations.canonicalBase(source)
                                + "/" + template.id();
                    }
                    if (template.repository() == null) {
                        yield "central:" + template.id();
                    }
                    Repository source = project.repos().get(template.repository());
                    if (source == null) {
                        yield "repo:" + template.repository() + "/" + template.id();
                    }
                    yield "repo:" + ArtifactLocations.canonicalLocation(source)
                            + "/" + template.id();
                }
                case GH -> "gh:" + template.owner().toLowerCase(java.util.Locale.ROOT)
                        + "/" + template.repo().toLowerCase(java.util.Locale.ROOT)
                        + (template.classifier() == null ? "" : ":" + template.classifier());
                case NAMED -> {
                    String source = template.repositoryUrl() != null
                            ? template.repositoryUrl()
                            : template.repository() == null ? null
                                : project.repos().get(template.repository()).declaration();
                    if (source == null) {
                        throw new IllegalStateException(
                                "native requirement '" + template.id() + "' has no repository source");
                    }
                    yield "named:" + ArtifactLocations.canonicalLocation(Repository.parse(source))
                            + "/" + template.id();
                }
                case URL -> "url:" + template.url();
            };
        }

        private Metadata metadata(String id, String version) {
            Map<String, Metadata> byVersion = metadataById.get(id);
            Metadata metadata = byVersion == null ? null : byVersion.get(version);
            if (metadata != null) {
                return metadata;
            }
            metadata = loadMetadata(id, version, templateById.get(id));
            metadataById.computeIfAbsent(id, key -> new LinkedHashMap<>()).put(version, metadata);
            return metadata;
        }

        private Metadata loadMetadata(String id, String version, Requirement template) {
            String repositoryBase;
            if (template.repository() != null) {
                repositoryBase = project.repos().get(template.repository()).declaration();
            } else if (template.species() == Species.CENTRAL
                    && template.repositoryUrl() != null) {
                repositoryBase = Repository.parse(template.repositoryUrl()).networkBase();
            } else {
                repositoryBase = ArtifactLocations.centralBase();
            }
            try {
                return switch (template.species()) {
                    case CENTRAL -> {
                        Pom pom = pomDecoder.decode(template.group(), template.artifactId(),
                                version, repositoryBase);
                        List<Edge> edges = pom.dependencies().stream()
                                .map(dependency -> new Edge(
                                        centralRequirement(dependency, template.repository(),
                                                template.repositoryUrl()),
                                        Set.copyOf(dependency.exclusions()), false))
                                .toList();
                        yield new Metadata(edges, Map.of());
                    }
                    case GH -> {
                        // the same entry point jarUrl/metadataUrl use: a mirror
                        // set through -Djeno.github.host must cover the descriptor
                        // fetch too, or it is not a mirror
                        String url = ArtifactLocations.releaseFile(
                                ArtifactLocations.githubHost(), template.owner(),
                                template.repo(), tagFor(id, version, template),
                                version, "jeno.toml");
                        String text = fetchDescriptor(url);
                        if (text == null || text.isBlank()) {
                            throw new ProjectException("no descriptor for "
                                    + template.owner() + "/" + template.repo() + "@" + version
                                    + " was found on the source");
                        }
                        String coordinate = template.nativeCoordinate();
                        String expectedNative = com.jujin.jeno.project.NativeCoordinate
                                .groupOf(coordinate) == null
                                ? template.repo() : coordinate;
                        Descriptor descriptor = DescriptorReader.parse(text,
                                expectedNative, version);
                        List<Edge> edges = descriptor.requirements().stream()
                                .map(requirement -> new Edge(requirement,
                                        Set.<PomDependency.Exclusion>of(),
                                        descriptor.apiRequirements().contains(requirement.id())))
                                .toList();
                        yield new Metadata(edges, descriptor.retract());
                    }
                    case NAMED -> {
                        String base = namedBase(template);
                        String coordinate = template.nativeCoordinate();
                        String url = ArtifactLocations.jenoFile(base, coordinate, version,
                                "jeno.toml");
                        String text = fetchDescriptor(url);
                        if (text == null || text.isBlank()) {
                            throw new ProjectException("no descriptor at " + url
                                    + " — if this repository is Maven-layout, declare "
                                    + "type = \"maven\" in its [repos] entry");
                        }
                        Descriptor descriptor = DescriptorReader.parse(text, coordinate, version,
                                base);
                        List<Edge> edges = descriptor.requirements().stream()
                                .map(requirement -> new Edge(requirement,
                                        Set.<PomDependency.Exclusion>of(),
                                        descriptor.apiRequirements().contains(requirement.id())))
                                .toList();
                        yield new Metadata(edges, descriptor.retract());
                    }
                    case URL -> new Metadata(List.of(), Map.of());  // a bare leaf
                };
            } catch (PomException | ProjectException e) {
                throw new ResolveException(e.getMessage(), e);
            } catch (RuntimeException e) {
                String detail = e.getMessage();
                throw new ResolveException("unable to read the metadata of " + id + "@" + version
                        + (detail == null || detail.isBlank() ? "" : " — " + detail), e);
            }
        }

        /** Descriptor fetch with the old-name hint when the expected file is absent. */
        private String fetchDescriptor(String url) {
            try {
                return descriptorSource.descriptor(url);
            } catch (StoreException e) {
                if (e.httpStatus() == 404) {
                    Path sibling = LegacyNames.siblingDescriptor(url);
                    throw new ProjectException(sibling != null
                            ? LegacyNames.localDescriptor(sibling)
                            : LegacyNames.remoteDescriptor(url));
                }
                throw new ProjectException("cannot fetch descriptor " + url
                        + " — " + e.getMessage(), e);
            }
        }

        /**
         * One Central requirement from a decoded pom dependency. A classifier
         * is part of the identity ({@code group:artifact:classifier}): the base
         * jar and its {@code -native}/{@code -sources} siblings are different
         * artifacts with different URLs, and collapsing them onto one id would
         * make the graph pick one at random.
         */
        private static Requirement centralRequirement(PomDependency dependency,
                                                      String repository,
                                                      String repositoryUrl) {
            String classifier = dependency.classifier();
            boolean plain = classifier == null || classifier.isBlank();
            String id = plain
                    ? dependency.key()
                    : dependency.key() + ":" + classifier;
            return new Requirement(id, Species.CENTRAL, dependency.groupId(),
                    dependency.artifactId(), dependency.version(), repository,
                    repositoryUrl, null, null, null, null, plain ? null : classifier);
        }

        /** Whether any inherited exclusion removes this target from the subtree. */
        private static boolean excluded(Set<PomDependency.Exclusion> exclusions, Requirement target) {
            if (exclusions.isEmpty() || target.species() != Species.CENTRAL) {
                return false;
            }
            return exclusions.stream().anyMatch(exclusion ->
                    (exclusion.groupId().equals("*") || exclusion.groupId().equals(target.group()))
                            && (exclusion.artifactId().equals("*")
                                    || exclusion.artifactId().equals(target.artifactId())));
        }

        /** Transitive Central requirements inherit the parent's repository. */
        private static Requirement inherit(Requirement requirement, Constraint parent) {
            if (requirement.species() != Species.CENTRAL || requirement.repository() != null
                    || requirement.repositoryUrl() != null) {
                return requirement;
            }
            return new Requirement(requirement.id(), requirement.species(),
                    requirement.group(), requirement.artifactId(), requirement.version(),
                    parent.template().repository(), parent.template().repositoryUrl(),
                    null, null, null, requirement.classifier());
        }

        // ----------------------------------------------------------------
        // phase 2 — semantic-aware MVS
        // ----------------------------------------------------------------

        Map<String, String> select() {
            Map<String, String> selected = new LinkedHashMap<>();
            for (Map.Entry<String, List<Constraint>> entry : constraintsById.entrySet()) {
                String id = entry.getKey();
                List<Constraint> constraints = entry.getValue();
                String forced = project.overrides().get(id);
                if (forced == null) {
                    forced = replacementPins.get(id);
                }
                if (forced != null) {
                    requireShape(id, forced, speciesById.get(id));
                    selected.put(id, forced);
                    metadata(id, forced);  // a pinned version no path referenced still needs its facts
                    String retractReason = null;
                    for (Constraint constraint : constraints) {
                        if (constraint.version().equals(forced)) {
                            continue;
                        }
                        String reason = metadata(id, constraint.version())
                                .retract().get(forced);
                        if (reason != null) {
                            retractReason = reason;
                            break;
                        }
                    }
                    if (retractReason != null && retractionWarnings.add(id)) {
                        System.err.println("warning: '" + id + "' is explicitly pinned at retracted version "
                                + forced + (retractReason.isBlank() ? "" : " — " + retractReason));
                    }
                    continue;
                }

                List<String> candidates = constraints.stream()
                        .map(Constraint::version)
                        .distinct()
                        .toList();

                // Retracted jeno-native versions drop out — unless the consumer
                // pinned one directly (explicit choice beats author retraction).
                Set<String> retracted = new HashSet<>();
                Map<String, String> retractReasons = new LinkedHashMap<>();
                Set<String> declaredVersions = new HashSet<>();
                for (Constraint constraint : constraints) {
                    metadata(id, constraint.version()).retract()
                            .forEach(retractReasons::putIfAbsent);
                    retracted.addAll(retractReasons.keySet());
                    if (constraint.declared()) {
                        declaredVersions.add(constraint.version());
                    }
                }
                List<String> surviving = candidates.stream()
                        .filter(version -> !retracted.contains(version)
                                || declaredVersions.contains(version))
                        .toList();
                if (surviving.isEmpty()) {
                    throw new ResolveException("'" + id + "' has no surviving version — every "
                            + "candidate (" + String.join(", ", candidates) + ") is retracted by its author");
                }
                String chosen = maximum(id, surviving, constraints);
                selected.put(id, chosen);
                if (declaredVersions.contains(chosen) && retracted.contains(chosen)
                        && retractionWarnings.add(id)) {
                    String reason = retractReasons.get(chosen);
                    System.err.println("warning: '" + id + "' is explicitly pinned at retracted version "
                            + chosen + (reason == null || reason.isBlank() ? "" : " — " + reason));
                }
            }
            return selected;
        }

        /**
         * Same major takes the max; a cross-major demand is a hard conflict —
         * silent max-wins across a major is exactly the NoSuchMethodError
         * trap jeno exists to close. Central versions without an extractable
         * major fall back to plain max-wins.
         */
        private String maximum(String id, List<String> candidates, List<Constraint> constraints) {
            List<Integer> majors = candidates.stream().map(Versions::majorOf).toList();
            if (majors.stream().allMatch(Objects::nonNull)) {
                Set<Integer> distinct = new HashSet<>(majors);
                if (distinct.size() > 1) {
                    StringBuilder conflict = new StringBuilder();
                    for (String candidate : candidates) {
                        Constraint via = constraints.stream()
                                .filter(constraint -> constraint.version().equals(candidate))
                                .findFirst()
                                .orElse(constraints.getFirst());
                        conflict.append("\n  ").append(display(id, candidate))
                                .append(" — required via ").append(via.path());
                    }
                    throw new ResolveException("'" + id + "' is required across majors "
                            + distinct.stream().sorted().toList() + ":" + conflict
                            + "\nexits: align the versions of your dependencies, or pin one in [overrides]");
                }
            }
            String best = candidates.getFirst();
            Species species = speciesById.get(id);
            boolean nativeOrder = species == Species.GH || species == Species.NAMED;
            for (String candidate : candidates) {
                int compared = nativeOrder
                        ? Versions.compareNative(candidate, best)
                        : Versions.compare(candidate, best);
                if (compared > 0) {
                    best = candidate;
                }
            }
            return best;
        }

        private void requireShape(String id, String version, Species species) {
            if (version == null || version.isBlank()
                    || version.chars().anyMatch(c -> Character.isWhitespace(c)
                            || Character.isISOControl(c))
                    || version.contains("/") || version.contains("\\")) {
                throw new ResolveException("[overrides]." + id + " = \"" + version
                        + "\" — overrides pin one exact version without whitespace or"
                        + " path separators");
            }
            if ((species == Species.GH || species == Species.NAMED)
                    && !Versions.isNativeSemver(version)) {
                throw new ResolveException("[overrides]." + id + " = \"" + version
                        + "\" — a jeno-native override must be semver (1.2.3, 1.2.3-rc1)");
            }
            if (species == Species.CENTRAL
                    && (version.contains("${") || version.startsWith("[") || version.startsWith("(")
                            || version.endsWith("-SNAPSHOT"))) {
                throw new ResolveException("[overrides]." + id + " = \"" + version
                        + "\" — overrides pin one exact released version");
            }
        }

        // ----------------------------------------------------------------
        // phase 3 — the closed graph, its depths, its budget
        // ----------------------------------------------------------------

        ResolvedGraph graph(Map<String, String> selected) {
            Map<String, List<String>> children = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : selected.entrySet()) {
                Map<String, Set<String>> byVersion = edgesFrom.get(entry.getKey());
                Set<String> targets = byVersion == null
                        ? Set.of()
                        : byVersion.getOrDefault(entry.getValue(), Set.of());
                children.put(entry.getKey(), List.copyOf(targets));
            }

            Set<String> declaredIds = new HashSet<>();
            for (Requirement requirement : project.requirements()) {
                declaredIds.add(replace(requirement).id());
            }
            for (Requirement requirement : project.devRequirements()) {
                declaredIds.add(replace(requirement).id());
            }
            Set<String> apiDeclaredIds = new HashSet<>();
            for (Requirement requirement : project.requirements()) {
                if (project.apiRequirements().contains(requirement.id())) {
                    apiDeclaredIds.add(replace(requirement).id());
                }
            }

            // Scope: an artifact reachable from any MAIN root is MAIN; only
            // artifacts exclusively reachable from [deps-dev] are DEV. The
            // walk runs over the walked edges — the same graph the lockfile
            // records.
            Set<String> mainReachable = reachable(children, effective(project.requirements()));
            Set<String> devReachable = reachable(children, effective(project.devRequirements()));
            devReachable.addAll(companionRootIds);
            Set<String> processorReachable =
                    reachable(children, effective(project.processorRequirements()));
            Set<String> apiReachable = apiReachable(selected);
            Set<String> apiExported = new HashSet<>(apiReachable);
            apiExported.removeIf(id -> declaredIds.contains(id)
                    && !apiDeclaredIds.contains(id));


            Set<String> depthRoots = new HashSet<>(declaredIds);
            depthRoots.addAll(companionRootIds);
            Depths depths = new Depths(selected, children, depthRoots);
            depths.verifyAcyclic();
            for (String id : selected.keySet()) {
                depths.depth(id);
            }

            String offender = null;
            int offenderDepth = -1;
            for (String id : selected.keySet()) {
                int depth = depths.depth(id);
                if (depth > project.maxDepth() && depth > offenderDepth) {
                    offender = id;
                    offenderDepth = depth;
                }
            }
            if (offender != null) {
                throw new ResolveException("dependency " + display(offender, selected.get(offender))
                        + " enters the graph at depth " + offenderDepth
                        + " (budget is " + project.maxDepth() + "):\n  "
                        + String.join(" -> ", depths.longestPath(offender))
                        + "\nexits: swap it for a smaller (zero-dependency) library, or raise "
                        + "[limits].max-depth in jeno.toml");
            }

            List<ResolvedGraph.ResolvedArtifact> artifacts = new ArrayList<>();
            for (String id : new TreeMap<>(selected).keySet()) {
                String version = selected.get(id);
                Requirement template = templateById.get(id);
                Species species = speciesById.get(id);
                String source = switch (species) {
                    case CENTRAL -> {
                        if (template.repository() != null) {
                            Repository declared = project.repos().get(template.repository());
                            String declaration = declared.declaration();
                            yield declared.layout() == Repository.Layout.MAVEN
                                    && !declaration.startsWith("maven:")
                                    ? "maven:" + declaration : declaration;
                        }
                        yield template.repositoryUrl() != null
                                ? template.repositoryUrl()
                                : "central";
                    }
                    case GH -> originById.get(id);
                    case NAMED -> template.repositoryUrl() != null
                            ? template.repositoryUrl()
                            : project.repos().get(template.repository()).declaration();
                    case URL -> "url";
                };
                artifacts.add(new ResolvedGraph.ResolvedArtifact(id, version, species, source,
                        jarUrl(id, template, version), metadataUrl(id, template, version),
                        depths.depth(id), declaredIds.contains(id),
                        mainReachable.contains(id) ? Scope.MAIN
                                : devReachable.contains(id) ? Scope.DEV
                                : processorReachable.contains(id) ? Scope.PROCESSOR
                                : Scope.DEV,
                        apiExported.contains(id),
                        processorReachable.contains(id)));
            }
            List<ResolvedGraph.ResolvedArtifact> direct = artifacts.stream()
                    .filter(ResolvedGraph.ResolvedArtifact::declared)
                    .toList();
            Map<String, Set<String>> apiEdges = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Set<String>>> parent : apiEdgesFrom.entrySet()) {
                Set<String> walked = new LinkedHashSet<>(
                        children.getOrDefault(parent.getKey(), List.of()));
                Set<String> atSelectedVersion = parent.getValue().getOrDefault(
                        selected.get(parent.getKey()), Set.of());
                walked.retainAll(atSelectedVersion);
                if (!walked.isEmpty()) {
                    apiEdges.put(parent.getKey(), Set.copyOf(walked));
                }
            }
            return new ResolvedGraph(List.copyOf(artifacts), direct,
                    Map.copyOf(children), Map.copyOf(apiEdges), replacementOrigins(selected));
        }

        /** Replacement origins limited to targets that actually entered the graph. */
        private Map<String, Set<String>> replacementOrigins(Map<String, String> selected) {
            Map<String, Set<String>> origins = new LinkedHashMap<>();
            for (Map.Entry<String, Set<String>> entry : replacedFrom.entrySet()) {
                if (selected.containsKey(entry.getKey()) && !entry.getValue().isEmpty()) {
                    origins.put(entry.getKey(), Set.copyOf(entry.getValue()));
                }
            }
            return Map.copyOf(origins);
        }

        /**
         * Artifacts reachable from a MAIN declaration by following only
         * {@code [deps-api]} edges. Direct artifacts are already visible; the
         * returned set is filtered against declared ids before being written
         * to the lock as {@code api = true}.
         */
        private Set<String> apiReachable(Map<String, String> selected) {
            Set<String> reached = new HashSet<>();
            Deque<String> frontier = new ArrayDeque<>();
            for (Requirement requirement : project.requirements()) {
                String root = replace(requirement).id();
                if (reached.add(root)) {
                    frontier.add(root);
                }
            }
            while (!frontier.isEmpty()) {
                String parent = frontier.poll();
                Map<String, Set<String>> byVersion = apiEdgesFrom.get(parent);
                if (byVersion == null) {
                    continue;
                }
                for (String child : byVersion.getOrDefault(selected.get(parent), Set.of())) {
                    if (reached.add(child)) {
                        frontier.add(child);
                    }
                }
            }
            return reached;
        }

        /** Everything reachable from a set of roots over the walked edges. */
        private static Set<String> reachable(Map<String, List<String>> children,
                                             List<Requirement> roots) {
            Set<String> reached = new HashSet<>();
            Deque<String> frontier = new ArrayDeque<>();
            for (Requirement requirement : roots) {
                if (reached.add(requirement.id())) {
                    frontier.add(requirement.id());
                }
            }
            while (!frontier.isEmpty()) {
                String current = frontier.poll();
                for (String child : children.getOrDefault(current, List.of())) {
                    if (reached.add(child)) {
                        frontier.add(child);
                    }
                }
            }
            return reached;
        }

        /**
         * The canonical base for a native requirement. Manifest aliases are
         * resolved through this project's [repos]; descriptor-absolute
         * requirements already carry a canonical jeno declaration and must not
         * depend on a consumer-local alias.
         */
        private String namedBase(Requirement template) {
            if (template.repositoryUrl() != null) {
                return template.repositoryUrl();
            }
            if (template.repository() != null) {
                Repository declared = project.repos().get(template.repository());
                if (declared != null) {
                    return declared.declaration();
                }
            }
            throw new ResolveException("native requirement '" + template.id()
                    + "' has no repository source");
        }

        /** The repository a requirement names, or null for Central's default. */
        private Repository repository(Requirement template) {
            if (template.repository() != null) {
                return project.repos().get(template.repository());
            }
            if (template.repositoryUrl() != null) {
                return Repository.parse(template.repositoryUrl());
            }
            return null;
        }

        /** The base a POM fetch uses: the https base, or the directory itself. */
        private String fetchBase(String repositoryName) {
            return repositoryName == null
                    ? ArtifactLocations.centralBase()
                    : ArtifactLocations.fetchBase(project.repos().get(repositoryName));
        }

        private String tagFor(String id, String version, Requirement template) {
            String recorded = ghTagByVersion.get(id + "\0" + version);
            if (recorded != null) {
                return recorded;
            }
            String declared = template.tag();
            String prefix = declared != null && !declared.isEmpty()
                    && (declared.charAt(0) == 'v' || declared.charAt(0) == 'V')
                    ? String.valueOf(declared.charAt(0)) : "";
            return prefix + version;
        }

        private String jarUrl(String id, Requirement template, String version) {
            Repository named = repository(template);
            return switch (template.species()) {
                case CENTRAL -> named == null
                        ? ArtifactLocations.mavenFile(ArtifactLocations.centralBase(),
                                template.group(), template.artifactId(), version,
                                template.classifier(), "jar")
                        : ArtifactLocations.mavenFile(named, template.group(),
                                template.artifactId(), version, template.classifier(), "jar");
                case GH -> ArtifactLocations.releaseFile(ArtifactLocations.githubHost(),
                        template.owner(), template.repo(), tagFor(id, version, template),
                        version, template.classifier(), "jar");
                case NAMED -> ArtifactLocations.jenoFile(named, template.nativeCoordinate(),
                        version, template.classifier(), "jar");
                case URL -> template.url();
            };
        }

        private String metadataUrl(String id, Requirement template, String version) {
            Repository named = repository(template);
            return switch (template.species()) {
                case CENTRAL -> named == null
                        ? ArtifactLocations.mavenFile(ArtifactLocations.centralBase(),
                                template.group(), template.artifactId(), version, "pom")
                        : ArtifactLocations.mavenFile(named, template.group(),
                                template.artifactId(), version, "pom");
                case GH -> ArtifactLocations.releaseFile(ArtifactLocations.githubHost(),
                        template.owner(), template.repo(), tagFor(id, version, template),
                        version, "jeno.toml");
                case NAMED -> ArtifactLocations.jenoFile(named, template.nativeCoordinate(),
                        version, "jeno.toml");
                case URL -> null;  // a bare leaf has no metadata
            };
        }

        // ----------------------------------------------------------------
        // shared bits
        // ----------------------------------------------------------------

        private static String display(String id, String version) {
            return id + "@" + version;
        }

        private static List<String> append(List<String> path, String step) {
            List<String> appended = new ArrayList<>(path);
            appended.add(step);
            return List.copyOf(appended);
        }

        private static List<String> replaceLast(List<String> path, String step) {
            if (path.isEmpty()) {
                return List.of(step);
            }
            List<String> replaced = new ArrayList<>(path);
            replaced.set(replaced.size() - 1, step);
            return List.copyOf(replaced);
        }

        private record Edge(Requirement requirement, Set<PomDependency.Exclusion> exclusions,
                            boolean api) {

            Edge {
                if (exclusions == null) {
                    exclusions = Set.of();
                }
                exclusions = Set.copyOf(exclusions);
            }
        }

        private record Metadata(List<Edge> requirements, Map<String, String> retract) {

            Metadata {
                if (requirements == null) {
                    requirements = List.of();
                }
                requirements = List.copyOf(requirements);
                if (retract == null) {
                    retract = Map.of();
                }
                retract = Map.copyOf(retract);
            }
        }

        private record Constraint(
                String id,
                String version,
                List<String> path,
                boolean declared,
                Set<PomDependency.Exclusion> exclusions,
                Requirement template) {

            Constraint {
                if (exclusions == null) {
                    exclusions = Set.of();
                }
                exclusions = Set.copyOf(exclusions);
                if (path == null) {
                    path = List.of();
                }
                path = List.copyOf(path);
            }
        }

        private record Expansion(String id, String version,
                                 Set<PomDependency.Exclusion> exclusions) {
            Expansion {
                exclusions = Set.copyOf(exclusions);
            }
        }

        /**
         * Longest-path depths with an explicit cycle sweep: a node's depth is
         * the longest chain from the declared roots — the honest measure of
         * "how deep is this library" — and a cycle makes that measure
         * undefined, so a cycle is an error, not a loop to survive.
         */
        private static final class Depths {

            private final Map<String, String> selected;
            private final Map<String, List<String>> children;
            private final Set<String> declaredIds;
            private final Map<String, List<String>> parents = new LinkedHashMap<>();
            private final Map<String, Integer> depths = new LinkedHashMap<>();

            Depths(Map<String, String> selected, Map<String, List<String>> children,
                   Set<String> declaredIds) {
                this.selected = selected;
                this.children = children;
                this.declaredIds = declaredIds;
                for (Map.Entry<String, List<String>> entry : children.entrySet()) {
                    for (String target : entry.getValue()) {
                        parents.computeIfAbsent(target, key -> new ArrayList<>())
                                .add(entry.getKey());
                    }
                }
            }

            void verifyAcyclic() {
                // Kahn's algorithm computes the longest-path depths in O(V+E)
                // without recursion, so a deep graph cannot overflow the stack.
                Map<String, Integer> remainingParents = new LinkedHashMap<>();
                Map<String, Integer> maxParentDepth = new LinkedHashMap<>();
                Deque<String> queue = new ArrayDeque<>();
                for (String id : selected.keySet()) {
                    int count = parents.getOrDefault(id, List.of()).size();
                    remainingParents.put(id, count);
                    if (count == 0) {
                        queue.add(id);
                    }
                }
                while (!queue.isEmpty()) {
                    String id = queue.poll();
                    int depth;
                    if (declaredIds.contains(id)) {
                        depth = 1;  // a direct dependency sits at depth 1, always
                    } else {
                        List<String> ownParents = parents.getOrDefault(id, List.of());
                        depth = ownParents.isEmpty()
                                ? 1 : maxParentDepth.getOrDefault(id, 0) + 1;
                    }
                    depths.put(id, depth);
                    for (String child : children.getOrDefault(id, List.of())) {
                        maxParentDepth.merge(child, depth, Math::max);
                        int left = remainingParents.merge(child, -1, Integer::sum);
                        if (left == 0) {
                            queue.add(child);
                        }
                    }
                }
                if (depths.size() != selected.size()) {
                    List<String> cycle = findCycle();
                    throw new ResolveException("circular dependency: "
                            + String.join(" -> ", cycle.stream()
                                    .map(node -> display(node, selected.get(node)))
                                    .toList())
                            + "\nexits: break the cycle by swapping one of its members");
                }
            }

            /** Follow unprocessed parents until a node repeats, giving parent→child order. */
            private List<String> findCycle() {
                String start = null;
                for (String id : selected.keySet()) {
                    if (!depths.containsKey(id)) {
                        start = id;
                        break;
                    }
                }
                List<String> chain = new ArrayList<>();
                Map<String, Integer> position = new LinkedHashMap<>();
                String current = start;
                while (current != null && !position.containsKey(current)) {
                    position.put(current, chain.size());
                    chain.add(current);
                    String next = null;
                    for (String parent : parents.getOrDefault(current, List.of())) {
                        if (!depths.containsKey(parent)) {
                            next = parent;
                            break;
                        }
                    }
                    if (next == null) {
                        break;
                    }
                    current = next;
                }
                if (current == null || !position.containsKey(current)) {
                    return chain.isEmpty() ? List.of("(unresolved)") : List.copyOf(chain);
                }
                List<String> cycle = new ArrayList<>(
                        chain.subList(position.get(current), chain.size()));
                java.util.Collections.reverse(cycle);
                cycle.add(cycle.getFirst());
                return cycle;
            }

            int depth(String id) {
                Integer memo = depths.get(id);
                if (memo != null) {
                    return memo;
                }
                int depth;
                if (declaredIds.contains(id)) {
                    depth = 1;  // a direct dependency sits at depth 1, always
                } else {
                    List<String> ownParents = parents.getOrDefault(id, List.of());
                    int deepest = 0;
                    for (String parent : ownParents) {
                        deepest = Math.max(deepest, depth(parent));
                    }
                    depth = ownParents.isEmpty() ? 1 : deepest + 1;
                }
                depths.put(id, depth);
                return depth;
            }

            /** One longest chain to {@code id}, from a depth-1 root down. */
            List<String> longestPath(String id) {
                List<String> path = new ArrayList<>();
                path.add(display(id, selected.get(id)));
                String current = id;
                while (!declaredIds.contains(current)
                        && !parents.getOrDefault(current, List.of()).isEmpty()) {
                    int target = depths.get(current) - 1;
                    String next = parents.get(current).stream()
                            .filter(parent -> depths.get(parent) == target)
                            .findFirst()
                            .orElse(null);
                    if (next == null) {
                        break;
                    }
                    path.add(display(next, selected.get(next)));
                    current = next;
                }
                return List.copyOf(path.reversed());
            }
        }
    }
}
