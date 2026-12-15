package com.jujin.jeno.pom;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decodes Maven {@code pom.xml} documents into jeno's own model. This is the
 * compatibility layer of DESIGN.md §5: it exists so jeno can pull libraries
 * from Maven Central, not because Maven's semantics are a goal. What it
 * supports is exactly what decoding a Central artifact needs:
 *
 * <ul>
 *   <li><b>Parent chains</b> — versions live in parents, so a pom with a
 *       {@code <parent>} is resolved recursively; coordinates, properties,
 *       packaging and managed dependencies inherit; cycles fail.</li>
 *   <li><b>Property interpolation</b> — {@code ${...}} resolved to a fixpoint
 *       against the merged properties plus {@code project.*} /
 *       {@code project.parent.*} builtins ({@code pom.*} aliases included);
 *       the {@code ${revision}} CI-friendly version pattern works. An
 *       unresolvable property in a field jeno needs is an error, not a silent
 *       literal.</li>
 *   <li><b>Dependency management</b> — own entries override the parent's;
 *       BOM imports ({@code <type>pom</type> <scope>import</scope>}) fill
 *       only the gaps left by own and inherited entries, first import
 *       winning; a managed entry supplies version, scope (when the dependency
 *       declares none) and exclusions (merged with the dependency's own).</li>
 *   <li><b>Transitive scopes</b> — the decoded dependency list holds exactly
 *       what another project inherits: {@code compile} and {@code runtime},
 *       non-optional. {@code test}/{@code provided}/{@code system} never
 *       propagate, so they are dropped here.</li>
 * </ul>
 *
 * <p>Everything outside the subset is rejected and named (DESIGN.md §5.2):
 * version ranges, snapshot versions, unsupported packaging and dependency
 * types, version mismatches between a pom and its coordinate. Poms never
 * point jeno at other repositories — the {@code <repositories>} section is
 * ignored, repository selection belongs to jeno.toml alone.
 */
public final class Poms {

    private Poms() {}

    /**
     * Decodes {@code group:artifact:version} into the effective model, pulling
     * parent poms and BOM imports through {@code source} as needed.
     */
    public static Pom decode(String groupId, String artifactId, String version,
                             String repositoryBase, PomSource source) {
        return new Decoder(source).decode(groupId, artifactId, version, repositoryBase);
    }

    /**
     * A decode session that remembers completed effective POMs (including
     * shared parents and BOM imports) so a resolution pass parses each POM
     * once instead of once per dependent artifact. Not thread-safe; create one
     * per resolver session.
     */
    public static final class Decoder {
        private final PomSource source;
        private final Map<String, Effective> cache = new LinkedHashMap<>();

        public Decoder(PomSource source) {
            this.source = Objects.requireNonNull(source, "source");
        }

        public synchronized Pom decode(String groupId, String artifactId, String version,
                                       String repositoryBase) {
            requireConcrete(groupId, artifactId, version, "the requested artifact");
            Effective effective = load(groupId, artifactId, version, repositoryBase,
                    source, new LinkedHashSet<>(), cache);
            return new Pom(effective.groupId(), artifactId, effective.version(),
                    effective.packaging(), effective.dependencies());
        }
    }

    // ------------------------------------------------------------------
    // decoding
    // ------------------------------------------------------------------

    private static Effective load(
            String groupId, String artifactId, String version, String repositoryBase,
            PomSource source, Set<String> chain, Map<String, Effective> cache) {

        String self = key(groupId, artifactId, version);
        if (chain.contains(self)) {
            throw new PomException("circular parent chain reaching " + self + " via "
                    + String.join(" -> ", chain));
        }
        String cacheKey = repositoryBase + "\n" + self;
        Effective cached = cache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        Set<String> branch = new LinkedHashSet<>(chain);
        branch.add(self);

        String xml;
        try {
            xml = source.pomXml(groupId, artifactId, version, repositoryBase);
        } catch (RuntimeException e) {
            throw new PomException("unable to fetch the pom for " + self
                    + messageSuffix(e), e);
        }
        if (xml == null) {
            throw new PomException("no pom for " + self + " was found on the source");
        }
        if (xml.isBlank()) {
            throw new PomException("pom for " + self + " is empty");
        }
        RawPom raw;
        try {
            raw = toRaw(PomXml.parse(xml));
        } catch (PomException e) {
            throw new PomException("cannot decode the pom for " + self + ": " + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new PomException("unable to read the pom for " + self
                    + messageSuffix(e), e);
        }

        Effective parent = null;
        String parentGroupId = null;
        String parentVersion = null;
        if (raw.parent() != null) {
            RawPom.Parent declared = raw.parent();
            requireConcrete(declared.groupId(), declared.artifactId(), declared.version(),
                    "the parent of " + self);
            parent = load(declared.groupId(), declared.artifactId(), declared.version(),
                    repositoryBase, source, branch, cache);
            parentGroupId = declared.groupId();
            parentVersion = declared.version();
        }

        // Coordinates: own first, then the parent's — artifactId is never inherited.
        if (blank(raw.artifactId())) {
            throw new PomException("pom for " + self + " has no artifactId");
        }
        String effectiveGroupId = firstNonBlank(raw.groupId(),
                parentGroupId, groupId);
        String effectiveVersion = firstNonBlank(raw.version(), parentVersion, version);

        Map<String, String> properties = new LinkedHashMap<>(
                parent == null ? Map.of() : parent.properties());
        properties.putAll(raw.properties());
        properties.put("project.groupId", effectiveGroupId);
        properties.put("project.artifactId", artifactId);
        properties.put("project.version", effectiveVersion);
        if (parent != null) {
            properties.put("project.parent.groupId", parentGroupId);
            properties.put("project.parent.artifactId", raw.parent().artifactId());
            properties.put("project.parent.version", parentVersion);
        }
        for (String name : List.copyOf(properties.keySet())) {
            if (name.startsWith("project.")) {
                properties.putIfAbsent("pom." + name.substring("project.".length()),
                        properties.get(name));
            }
        }
        Map<String, String> resolved = resolveProperties(properties);

        // The pom must agree with the coordinate it was fetched under — this
        // is what catches relocations and mislabeled artifacts early.
        String interpolatedVersion = interpolate(effectiveVersion, resolved);
        requireConcrete(groupId, artifactId, interpolatedVersion, "the version of " + self);
        if (!interpolatedVersion.equals(version)) {
            throw new PomException("pom for " + self + " declares version '"
                    + interpolatedVersion + "' but was fetched as '" + version
                    + "' — relocations are not supported");
        }
        String interpolatedGroupId = interpolate(effectiveGroupId, resolved);
        if (!interpolatedGroupId.equals(groupId)) {
            throw new PomException("pom for " + self + " declares groupId '"
                    + interpolatedGroupId + "' but was fetched as '" + groupId + "'");
        }
        String interpolatedArtifactId = interpolate(raw.artifactId(), resolved);
        if (blank(interpolatedArtifactId) || interpolatedArtifactId.contains("${")) {
            throw new PomException("pom for " + self + " declares unresolvable artifactId '"
                    + raw.artifactId() + "'");
        }
        if (!interpolatedArtifactId.equals(artifactId)) {
            throw new PomException("pom for " + self + " declares artifactId '"
                    + interpolatedArtifactId + "' but was fetched as '" + artifactId + "'");
        }

        // Maven's default packaging is jar and is never inherited from the
        // parent: a child of a pom-packaging parent without its own <packaging>
        // still produces a jar.
        String packaging = normalizePackaging(interpolate(
                firstNonBlank(raw.packaging(), "jar"), resolved), self);

        Map<String, Managed> managed = management(raw, parent, resolved, repositoryBase,
                source, branch, cache);
        List<PomDependency> dependencies = dependencies(raw.dependencies(), managed, resolved, self);

        Effective effective = new Effective(interpolatedGroupId, artifactId, interpolatedVersion,
                packaging, resolved, managed, dependencies);
        cache.put(cacheKey, effective);
        return effective;
    }

    /** Own managed entries override the parent's; BOM imports fill only gaps. */
    private static Map<String, Managed> management(
            RawPom raw, Effective parent, Map<String, String> resolved,
            String repositoryBase, PomSource source, Set<String> chain,
            Map<String, Effective> cache) {

        Map<String, Managed> managed = new LinkedHashMap<>(
                parent == null ? Map.of() : parent.managed());
        Map<String, Managed> own = new LinkedHashMap<>();
        List<Effective> importedBoms = new ArrayList<>();
        for (RawPom.RawDependency entry : raw.managedDependencies()) {
            String groupId = requireField(entry.groupId(), "a managed dependency", "groupId");
            String artifactId = requireField(entry.artifactId(), "a managed dependency", "artifactId");
            String scope = interpolate(entry.scope(), resolved);
            String type = interpolate(entry.type(), resolved);
            String classifier = interpolate(entry.classifier(), resolved);
            String version = interpolate(entry.version(), resolved);
            if ("pom".equals(type) && "import".equals(scope)) {
                requireConcrete(groupId, artifactId, version, "the imported BOM");
                importedBoms.add(load(groupId, artifactId, version, repositoryBase, source, chain,
                        cache));
            } else {
                // An unmanaged entry nobody uses must not reject the whole POM
                // (undertow-parent manages ${version.jakarta...} without using
                // it here). Keep the raw value; dependencies() validates it at
                // the point where a dependency actually consumes it.
                // Maven keys a managed entry by group:artifact:type:classifier,
                // not by coordinate alone: log4j's parent manages log4j-api
                // (compile) and log4j-api as a test-jar in the same section,
                // and collapsing them made the test entry win.
                own.put(managedKey(groupId, artifactId, type, classifier),
                        new Managed(version, scope,
                                exclusions(entry, resolved, "a managed dependency")));
            }
        }
        managed.putAll(own);
        for (Effective bom : importedBoms) {
            bom.managed().forEach(managed::putIfAbsent);
        }
        return managed;
    }

    /**
     * The dependencies another project inherits from this pom: compile and
     * runtime only, non-optional, versions resolved through management.
     */
    private static List<PomDependency> dependencies(
            List<RawPom.RawDependency> rawDependencies, Map<String, Managed> managed,
            Map<String, String> resolved, String self) {

        List<PomDependency> result = new ArrayList<>();
        for (RawPom.RawDependency raw : rawDependencies) {
            String groupId = requireField(
                    interpolate(raw.groupId(), resolved), "a dependency of " + self, "groupId");
            String artifactId = requireField(
                    interpolate(raw.artifactId(), resolved), "a dependency of " + self, "artifactId");
            boolean optional = raw.optional() != null && raw.optional().equalsIgnoreCase("true");
            if (optional) {
                // Optional dependencies do not propagate to consumers.
                continue;
            }
            if (groupId.contains("${")) {
                throw new PomException("dependency " + groupId + ":" + artifactId + " of " + self
                        + " uses unresolvable property '" + groupId + "' in groupId");
            }
            if (artifactId.contains("${")) {
                throw new PomException("dependency " + groupId + ":" + artifactId + " of " + self
                        + " uses unresolvable property '" + artifactId + "' in artifactId");
            }
            String declaredScope = interpolate(raw.scope(), resolved);
            // The managed lookup needs the type/classifier, but the type is only
            // validated for dependencies that survive the scope filter: Maven
            // poms (log4j's among them) declare provided/zip helper artifacts
            // that jeno never follows, and rejecting their type would fail the
            // whole pom for a dependency that was about to be dropped anyway.
            String rawType = interpolate(raw.type(), resolved);
            String classifier = blank(raw.classifier()) ? null : interpolate(raw.classifier(), resolved);
            if (classifier != null && classifier.contains("${")) {
                throw new PomException("dependency " + groupId + ":" + artifactId + " of " + self
                        + " uses unresolvable property '" + classifier + "' in classifier");
            }
            if (classifier != null && !COORDINATE_PART.matcher(classifier).matches()) {
                throw new PomException("dependency " + groupId + ":" + artifactId + " of " + self
                        + " has an invalid classifier '" + classifier + "'");
            }
            Managed byManagement = managed.get(managedKey(groupId, artifactId, rawType, classifier));

            // The effective scope is decided before the version: a managed entry
            // supplies the scope whenever the dependency omits it, whether or not
            // it also supplied the version (Maven's rule). log4j-core 2.14.1 is
            // the case that proved this — its junit-vintage-engine dependency
            // names a version but no scope, and the parent manages it as "test".
            String effectiveScope = declaredScope;
            if (blank(effectiveScope) && byManagement != null
                    && !blank(byManagement.scope())) {
                effectiveScope = byManagement.scope();
            }
            String scope;
            if (blank(effectiveScope)) {
                scope = "compile";
            } else {
                scope = switch (effectiveScope) {
                    case "compile", "runtime" -> effectiveScope;
                    // test/provided/system never propagate transitively; import
                    // belongs to dependency management, not dependencies.
                    case "test", "provided", "system", "import" -> null;
                    default -> throw new PomException("dependency " + key(groupId, artifactId)
                            + " of " + self + " has unknown scope '" + effectiveScope + "'");
                };
                if (scope == null) {
                    continue;
                }
            }
            String type = normalizeType(rawType, groupId, artifactId, self);
            String effectiveClassifier = effectiveClassifier(rawType, classifier);
            List<PomDependency.Exclusion> exclusions = exclusions(raw, resolved, self);
            if (byManagement != null) {
                // managed exclusions apply whenever the entry matches, not only
                // when it also supplied the version
                List<PomDependency.Exclusion> merged = new ArrayList<>(exclusions);
                byManagement.exclusions().stream()
                        .filter(e -> !merged.contains(e))
                        .forEach(merged::add);
                exclusions = List.copyOf(merged);
            }

            String version = interpolate(raw.version(), resolved);
            if (blank(version)) {
                if (byManagement == null) {
                    throw new PomException("dependency " + key(groupId, artifactId) + " of "
                            + self + " has no version and none is managed");
                }
                version = byManagement.version();
                requireConcrete(groupId, artifactId, version,
                        "the dependency (version supplied by the managed entry)");
            } else {
                requireConcrete(groupId, artifactId, version, "the dependency");
            }
            result.add(new PomDependency(groupId, artifactId, version, scope, type,
                    effectiveClassifier, exclusions));
        }
        return List.copyOf(result);
    }

    private static final Pattern EXCLUSION_PART =
            Pattern.compile("\\*|[A-Za-z0-9_.-]+");

    private static List<PomDependency.Exclusion> exclusions(
            RawPom.RawDependency raw, Map<String, String> resolved, String what) {
        List<PomDependency.Exclusion> exclusions = new ArrayList<>();
        for (RawPom.RawDependency.Exclusion exclusion : raw.exclusions()) {
            String groupId = interpolate(exclusion.groupId(), resolved);
            String artifactId = interpolate(exclusion.artifactId(), resolved);
            if (blank(groupId) || blank(artifactId)) {
                throw new PomException("an exclusion of " + what
                        + " must have both groupId and artifactId");
            }
            if (!EXCLUSION_PART.matcher(groupId).matches()
                    || !EXCLUSION_PART.matcher(artifactId).matches()) {
                throw new PomException("an exclusion of " + what
                        + " has an invalid coordinate '" + groupId + ":" + artifactId + "'");
            }
            exclusions.add(new PomDependency.Exclusion(groupId, artifactId));
        }
        return List.copyOf(exclusions);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static RawPom toRaw(PomXml.Node project) {
        RawPom.Parent parent = null;
        PomXml.Node parentNode = project.first("parent");
        if (parentNode != null) {
            parent = new RawPom.Parent(
                    parentNode.child("groupId").text(),
                    parentNode.child("artifactId").text(),
                    parentNode.child("version").text());
        }

        Map<String, String> properties = new LinkedHashMap<>();
        PomXml.Node propertySection = project.first("properties");
        if (propertySection != null) {
            for (PomXml.Node property : propertySection.children()) {
                properties.put(property.name(), property.text());
            }
        }

        return new RawPom(
                parent,
                project.text("groupId"),
                project.text("artifactId"),
                project.text("version"),
                project.text("packaging"),
                Map.copyOf(properties),
                dependencies(project.first("dependencies")),
                managed(project.first("dependencyManagement")));
    }

    private static List<RawPom.RawDependency> dependencies(PomXml.Node section) {
        if (section == null) {
            return List.of();
        }
        List<RawPom.RawDependency> result = new ArrayList<>();
        for (PomXml.Node dependency : section.all("dependency")) {
            result.add(toRawDependency(dependency));
        }
        return List.copyOf(result);
    }

    private static List<RawPom.RawDependency> managed(PomXml.Node dependencyManagement) {
        if (dependencyManagement == null) {
            return List.of();
        }
        return dependencies(dependencyManagement.first("dependencies"));
    }

    private static RawPom.RawDependency toRawDependency(PomXml.Node dependency) {
        List<RawPom.RawDependency.Exclusion> exclusions = new ArrayList<>();
        PomXml.Node exclusionSection = dependency.first("exclusions");
        if (exclusionSection != null) {
            for (PomXml.Node exclusion : exclusionSection.all("exclusion")) {
                exclusions.add(new RawPom.RawDependency.Exclusion(
                        exclusion.text("groupId"), exclusion.text("artifactId")));
            }
        }
        return new RawPom.RawDependency(
                dependency.text("groupId"),
                dependency.text("artifactId"),
                dependency.text("version"),
                dependency.text("type"),
                dependency.text("classifier"),
                dependency.text("scope"),
                dependency.text("optional"),
                List.copyOf(exclusions));
    }

    private static String normalizePackaging(String packaging, String self) {
        return switch (packaging) {
            case "jar", "bundle" -> "jar";
            case "pom" -> "pom";
            default -> throw new PomException("pom for " + self + " has unsupported packaging '"
                    + packaging + "' (supported: jar, bundle, pom)");
        };
    }

    private static String normalizeType(String type, String groupId, String artifactId, String self) {
        return switch (blank(type) ? "jar" : type) {
            case "jar", "bundle", "test-jar" -> "jar";
            case "pom" -> "pom";
            default -> throw new PomException("dependency " + key(groupId, artifactId) + " of "
                    + self + " has unsupported type '" + type
                    + "' (supported: jar, bundle, test-jar, pom)");
        };
    }

    /**
     * Maven's {@code test-jar} type is the main jar's {@code tests} classifier
     * (the published test-classes jar). An explicit classifier wins if present.
     */
    private static String effectiveClassifier(String rawType, String classifier) {
        String type = blank(rawType) ? "jar" : rawType;
        if ("test-jar".equals(type) && blank(classifier)) {
            return "tests";
        }
        return blank(classifier) ? null : classifier;
    }

    /**
     * Resolves the property map to a fixpoint — properties may reference each
     * other — so a value that still contains {@code ${...}} after this is
     * unresolvable and surfaces where it is used.
     */
    private static Map<String, String> resolveProperties(Map<String, String> properties) {
        Map<String, String> current = new LinkedHashMap<>(properties);
        for (int round = 0; round < 10; round++) {
            boolean changed = false;
            for (Map.Entry<String, String> entry : current.entrySet()) {
                String value = entry.getValue();
                if (value != null && value.contains("${")) {
                    String next = interpolate(value, current);
                    if (!next.equals(value)) {
                        entry.setValue(next);
                        changed = true;
                    }
                }
            }
            if (!changed) {
                return current;
            }
        }
        return current;
    }

    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([^}]+)}");

    /** Replaces known {@code ${...}} references; unknown ones stay verbatim. */
    private static String interpolate(String raw, Map<String, String> properties) {
        if (raw == null || !raw.contains("${")) {
            return raw;
        }
        Matcher matcher = PROPERTY.matcher(raw);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String replacement = properties.get(matcher.group(1));
            matcher.appendReplacement(out, replacement == null
                    ? Matcher.quoteReplacement(matcher.group(0))
                    : Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static final Pattern COORDINATE_PART = Pattern.compile("[A-Za-z0-9_.-]+");

    private static void requireConcrete(String groupId, String artifactId, String version, String what) {
        String named = what + " (" + key(groupId, artifactId) + ")";
        if (groupId == null || !COORDINATE_PART.matcher(groupId).matches()
                || artifactId == null || !COORDINATE_PART.matcher(artifactId).matches()) {
            throw new PomException(named + " has an invalid Maven coordinate");
        }
        if (version == null || version.isBlank()) {
            throw new PomException(named + " has no version");
        }
        if (version.contains("${")) {
            throw new PomException(named + " uses unresolvable property '" + version + "'");
        }
        if (version.contains("/") || version.contains("\\")) {
            throw new PomException(named + " has a version with a path separator: '"
                    + version + "'");
        }
        if (version.startsWith("[") || version.startsWith("(")) {
            throw new PomException(named + " uses version range '" + version
                    + "' — version ranges are not supported; Jeno pins exact versions");
        }
        if (version.endsWith("-SNAPSHOT")) {
            throw new PomException(named + " uses snapshot version '" + version
                    + "' — snapshots are not supported");
        }
    }

    private static String requireField(String value, String what, String field) {
        if (blank(value)) {
            throw new PomException(what + " has no " + field);
        }
        return value;
    }

    private static String key(String groupId, String artifactId) {
        return groupId + ":" + artifactId;
    }

    /**
     * Maven's managed-dependency key: {@code groupId:artifactId:type[:classifier]}.
     * Defaults are jar and no classifier, and {@code bundle} packs as a jar.
     */
    private static String managedKey(String groupId, String artifactId, String type,
                                     String classifier) {
        String raw = blank(type) ? "jar" : type;
        String pack = "bundle".equals(raw) || "test-jar".equals(raw) ? "jar" : raw;
        String effective = effectiveClassifier(raw, classifier);
        String suffix = blank(effective) ? "" : ":" + effective;
        return groupId + ":" + artifactId + ":" + pack + suffix;
    }

    private static String key(String groupId, String artifactId, String version) {
        return groupId + ":" + artifactId + ":" + version;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (!blank(value)) {
                return value;
            }
        }
        return null;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String messageSuffix(Throwable failure) {
        String message = failure == null ? null : failure.getMessage();
        return message == null || message.isBlank() ? "" : " — " + message;
    }

    /**
     * The internal decode result: everything a child needs from its parent
     * (properties, packaging, managed entries) plus the public dependency
     * list. Owned by this package; only {@link #decode} turns it into a
     * {@link Pom}.
     */
    private record Effective(
            String groupId,
            String artifactId,
            String version,
            String packaging,
            Map<String, String> properties,
            Map<String, Managed> managed,
            List<PomDependency> dependencies) {
    }

    /** One managed entry: a resolved version plus the scope and exclusions it supplies. */
    private record Managed(String version, String scope, List<PomDependency.Exclusion> exclusions) {

        Managed {
            if (exclusions == null) {
                exclusions = List.of();
            }
            exclusions = List.copyOf(exclusions);
        }
    }
}
