package com.jujin.jeno.project;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A parsed jeno.toml — SPEC.md §2's closed schema as data. Values that were
 * validated: coordinate shapes, semver tags, https URLs, the depth budget.
 * Everything downstream (resolver, lockfile, build) consumes this record and
 * never re-reads the file.
 *
 * @param group           the {@code [project].group} native namespace ({@code jujin8},
 *                        {@code com.jujin8}, …); null when unscoped. It is
 *                        the logical native namespace: a scoped artifact is
 *                        addressed as {@code group/name}, and physical
 *                        repositories use the group path plus the short name.
 *                        Reverse DNS is allowed but not required.
 * @param javaVersion     the {@code [java].version} major, or null when unset
 * @param maxDepth        the dependency-chain budget, 1–255, default 2
 * @param repos           named repositories (name → {@link Repository}: a location
 *                        plus a layout), plus nothing for Central — Central is
 *                        always the implicit default
 * @param processors      {@code [build].processors} — annotation-processor
 *                        coordinates, resolved as their own closure and put on
 *                        javac's {@code -processorpath}; empty means javac's
 *                        default (the classpath)
 * @param apiRequirements ids marked in {@code [deps-api]}: direct dependencies
 *                        whose types are part of this library's exported API.
 *                        They must already be declared in {@code [deps]};
 *                        consumers get them on the compile classpath through
 *                        an explicit API edge, never by leaking all transitive
 *                        dependencies.
 * @param devRequirements {@code [deps-dev]} — test-only requirements; they
 *                        resolve into jeno.lock but never reach the compile
 *                        visibility, the runtime classpath or a published
 *                        descriptor (Cargo-style test-only dependencies)
 * @param toolchain       {@code [toolchain].jars} — artifact ids that are
 *                        build/test machinery, not part of the running
 *                        program. They are excluded from the merged uber-jar
 *                        and, when {@code bundle --toolchain} is used, shipped
 *                        under {@code lib/toolchain/}. This is packaging
 *                        metadata only; it does not change resolution or
 *                        visibility.
 * @param exclusions       {@code [exclusions]}: declared root id → patterns
 *                        removed from its transitive subtree
 * @param replacements     {@code [replacements]}: old dependency id → replacement
 *                        target requirement (chains already flattened)
 * @param buildResources   {@code [build.resources]}: output prefix → extra source dir
 * @param coverage         {@code [coverage]}: native coverage command configuration,
 *                        or null when the section is absent
 */
public record JenoProject(
        String name,
        String group,
        String version,
        String main,
        Integer javaVersion,
        int maxDepth,
        List<Requirement> requirements,
        Set<String> apiRequirements,
        Map<String, String> overrides,
        Map<String, String> scripts,
        Map<String, Repository> repos,
        List<String> buildParameters,
        List<Requirement> devRequirements,
        String summary,
        String homepage,
        String license,
        List<String> processors,
        List<Requirement> processorRequirements,
        List<String> testInclude,
        List<String> testExclude,
        List<String> testJvmArgs,
        Map<String, String> testEnv,
        List<String> testIncludeTags,
        List<String> testExcludeTags,
        int testRerunFailing,
        List<String> toolchain,
        Map<String, List<DependencyExclusion>> exclusions,
        Map<String, Requirement> replacements,
        Map<String, String> buildResources,
        CoverageConfig coverage) {

    public JenoProject {
        if (requirements == null) {
            requirements = List.of();
        }
        requirements = List.copyOf(requirements);
        if (apiRequirements == null) {
            apiRequirements = Set.of();
        }
        apiRequirements = Set.copyOf(apiRequirements);
        if (devRequirements == null) {
            devRequirements = List.of();
        }
        devRequirements = List.copyOf(devRequirements);
        if (overrides == null) {
            overrides = Map.of();
        }
        overrides = Map.copyOf(overrides);
        if (scripts == null) {
            scripts = Map.of();
        }
        scripts = Map.copyOf(scripts);
        if (repos == null) {
            repos = Map.of();
        }
        repos = Map.copyOf(repos);
        if (buildParameters == null) {
            buildParameters = List.of();
        }
        buildParameters = List.copyOf(buildParameters);
        if (processors == null) {
            processors = List.of();
        }
        processors = List.copyOf(processors);
        if (processorRequirements == null) {
            processorRequirements = List.of();
        }
        processorRequirements = List.copyOf(processorRequirements);
        if (testInclude == null) {
            testInclude = List.of();
        }
        testInclude = List.copyOf(testInclude);
        if (testExclude == null) {
            testExclude = List.of();
        }
        testExclude = List.copyOf(testExclude);
        if (testJvmArgs == null) {
            testJvmArgs = List.of();
        }
        testJvmArgs = List.copyOf(testJvmArgs);
        if (testEnv == null) {
            testEnv = Map.of();
        }
        testEnv = Map.copyOf(testEnv);
        if (testIncludeTags == null) {
            testIncludeTags = List.of();
        }
        testIncludeTags = List.copyOf(testIncludeTags);
        if (testExcludeTags == null) {
            testExcludeTags = List.of();
        }
        testExcludeTags = List.copyOf(testExcludeTags);
        if (testRerunFailing < 0) {
            throw new IllegalArgumentException("testRerunFailing must be >= 0");
        }
        if (toolchain == null) {
            toolchain = List.of();
        }
        toolchain = List.copyOf(toolchain);
        if (exclusions == null) {
            exclusions = Map.of();
        }
        Map<String, List<DependencyExclusion>> exclusionsCopy = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, List<DependencyExclusion>> entry : exclusions.entrySet()) {
            exclusionsCopy.put(entry.getKey(), entry.getValue() == null
                    ? List.of() : List.copyOf(entry.getValue()));
        }
        exclusions = Map.copyOf(exclusionsCopy);
        if (replacements == null) {
            replacements = Map.of();
        }
        replacements = Map.copyOf(replacements);
        if (buildResources == null) {
            buildResources = Map.of();
        }
        buildResources = java.util.Collections.unmodifiableMap(
                new java.util.LinkedHashMap<>(buildResources));
    }

    /** {@code [coverage]}, or null when the section is absent. */
    public CoverageConfig coverage() {
        return coverage;
    }

    /** The exclusions declared for one root dependency, in declaration order. */
    public List<DependencyExclusion> exclusionsFor(String id) {
        return exclusions.getOrDefault(id, List.of());
    }

    /** The replacement target for a dependency id, or null when it is not replaced. */
    public Requirement replacementFor(String id) {
        return replacements.get(id);
    }

    /**
     * The requirement that actually enters the graph: its replacement when one
     * is declared for the id, otherwise the declaration itself.
     */
    public Requirement effective(Requirement requirement) {
        Requirement replacement = replacements.get(requirement.id());
        return replacement == null ? requirement : replacement;
    }
}
