package com.jujin.jeno.project;

import com.jujin.jeno.cli.LegacyNames;
import com.jujin.freeway.commons.toml.TomlUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads jeno.toml into {@link JenoProject} under SPEC.md §2's closed schema:
 * only the frozen sections and keys exist, every value type is checked, and
 * anything outside the subset — an unknown section, an unquoted version, a
 * malformed coordinate, a non-https repository — fails with the rule named.
 * A misspelled {@code [dep]} is an error, never a silently empty table.
 *
 * <p>Value shapes decide the species (see {@link Requirement}): a bare
 * version is Central (the key must be {@code group:artifact}), a
 * {@code gh:} shorthand is a GitHub release (semver tag,
 * {@code v} optional), {@code maven:https://…/@version} is an absolute Maven
 * source, and a {@code https://…jar} URL is a bare leaf. The same extraction
 * serves descriptor files via {@link DescriptorReader}.
 */
public final class ProjectReader {

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]*");
    private static final Pattern COORDINATE_PART = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern NATIVE_VALUE = Pattern.compile("gh:([^/\\s]+)/([^@\\s]+)@(.+)");
    private static final Pattern TAG = Pattern.compile("[vV]?(\\d+\\.\\d+\\.\\d+(-[0-9A-Za-z.]+)?)");
    private static final Pattern OWNER = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern MAIN_CLASS =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    /**
     * The sections whose keys are fixed: SPEC.md §2.1 lists every field, so a
     * key outside the list is a typo, never an extension point. Sections that
     * are tables of user-chosen names ({@code [deps]}, {@code [repos]},
     * {@code [scripts]}, {@code [overrides]}) validate value shapes instead.
     */
    private static final Map<String, Set<String>> FIXED_KEYS = Map.of(
            "project", Set.of("name", "group", "version", "main", "summary", "homepage",
                    "license"),
            "java", Set.of("version"),
            "limits", Set.of("max-depth"),
            "build", Set.of("parameters", "processors", "resources"),
            "coverage", Set.of("agent", "cli", "exec", "report", "minLines", "minBranches"),
            "test", Set.of("include", "exclude", "jvmArgs", "env",
                    "includeTags", "excludeTags", "rerunFailing"),
            "toolchain", Set.of("jars"));

    private static final String SPEC_SECTION = "SPEC.md §2.1";

    private ProjectReader() {}

    public static JenoProject parse(String text) {
        return parse(text, "jeno.toml", SPEC_SECTION);
    }

    /**
     * The same parse, labelled for error messages — {@code file} is the name
     * the user typed or the descriptor that was fetched, {@code spec} the
     * section of SPEC.md that decided the schema.
     */
    static JenoProject parse(String text, String file, String spec) {
        Map<String, Object> root = TomlUtils.parse(text);
        SchemaSource source = SchemaSource.scan(text);

        for (Map.Entry<String, Object> entry : root.entrySet()) {
            if (!(entry.getValue() instanceof Map)) {
                throw new ProjectException(entry.getKey()
                        + " must be a table — every jeno.toml entry is a [section] (SPEC.md §2)");
            }
            switch (entry.getKey()) {
                case "project", "java", "deps", "deps-dev", "deps-api", "repos", "limits",
                     "overrides", "replacements", "exclusions", "scripts", "build", "test",
                     "toolchain", "coverage" -> { }

                case "dev-deps" -> throw new ProjectException(at(file,
                        source.section(entry.getKey()))
                        + "[dev-deps] was renamed to [deps-dev] — dependencies come first, "
                        + "the qualifier after; repository-group tables are removed, so move "
                        + "each declaration to [deps-dev] with a repo:version value");

                default -> throw new ProjectException(at(file, source.section(entry.getKey()))
                        + "unknown section [" + entry.getKey()
                        + "] — jeno.toml is a closed schema (SPEC.md §2)");
            }
        }

        // [deps-api] is a marker table, not a second place to declare a
        // dependency. Keeping the declarations first makes that origin clear
        // and lets add/remove maintain one source of truth.
        if (root.containsKey("deps-api")) {
            SchemaSource.Site deps = source.section("deps");
            SchemaSource.Site api = source.section("deps-api");
            if (deps == null || api == null || api.line() <= deps.line()) {
                throw new ProjectException(at(file, api)
                        + "[deps] must be declared before [deps-api] — [deps] is the "
                        + "declaration table; [deps-api] only marks exported API deps");
            }
        }

        // Fixed sections list every field in SPEC.md §2.1: an unknown key is a
        // misspelling that used to be dropped silently.
        for (Map.Entry<String, Set<String>> fixed : FIXED_KEYS.entrySet()) {
            Map<String, Object> fixedSection = optionalSection(root, fixed.getKey());
            if (fixedSection != null) {
                checkKeys(fixedSection, source, file, fixed.getKey(), fixed.getValue(), spec);
            }
        }

        Map<String, Object> projectSection = section(root, "project");
        String name = requireString(projectSection, "project", "name");
        if (!NAME.matcher(name).matches()) {
            throw new ProjectException("[project].name '" + name + "' must match [a-z][a-z0-9-]*");
        }
        String group = projectSection.containsKey("group")
                ? requireString(projectSection, "project", "group") : null;
        if (group != null && !NativeCoordinate.isValidGroup(group)) {
            throw new ProjectException("[project].group '" + group
                    + "' must be a namespace id (letters, digits, dot, dash, underscore; "
                    + "reverse DNS is allowed but not required)");
        }
        String version = requireString(projectSection, "project", "version");
        if (unsafeText(version) || version.contains("/") || version.contains("\\")) {
            throw new ProjectException("[project].version must not contain whitespace, control"
                    + " characters or path separators");
        }
        String main = projectSection.containsKey("main")
                ? requireString(projectSection, "project", "main") : null;
        if (main != null && !MAIN_CLASS.matcher(main).matches()) {
            throw new ProjectException("[project].main '" + main
                    + "' must be a Java class name (for example com.example.Main)");
        }
        // identity facts — optional; they travel into the published descriptor
        String summary = projectSection.containsKey("summary")
                ? requireString(projectSection, "project", "summary") : null;
        if (summary != null && summary.chars().anyMatch(Character::isISOControl)) {
            throw new ProjectException("[project].summary must not contain control characters");
        }
        String homepage = projectSection.containsKey("homepage")
                ? requireString(projectSection, "project", "homepage") : null;
        if (homepage != null && !isHttpsUrl(homepage)) {
            throw new ProjectException("[project].homepage must be an https URL, got " + homepage);
        }
        String license = projectSection.containsKey("license")
                ? requireString(projectSection, "project", "license") : null;
        if (license != null && license.chars().anyMatch(Character::isISOControl)) {
            throw new ProjectException("[project].license must not contain control characters");
        }

        Integer javaVersion = null;
        Map<String, Object> javaSection = optionalSection(root, "java");
        // SPEC.md §2.1: [java].version is optional — absent means "no target",
        // so an empty [java] section must not fail.
        if (javaSection != null && javaSection.containsKey("version")) {
            javaVersion = requireInteger(javaSection, "java", "version", 1, 100);
        }

        Map<String, Repository> repos = new LinkedHashMap<>();
        Map<String, Object> reposSection = optionalSection(root, "repos");
        if (reposSection != null) {
            for (Map.Entry<String, Object> entry : reposSection.entrySet()) {
                if (!NAME.matcher(entry.getKey()).matches()) {
                    throw new ProjectException("[repos." + entry.getKey()
                            + "] must match [a-z][a-z0-9-]*");
                }
                // gh: is a species prefix, matched before any repository lookup.
                // Letting [repos] take that name would make "gh:owner/repo@v1"
                // silently mean a repository named gh — a dependency that can
                // never resolve as itself.
                if (entry.getKey().equals("gh") || entry.getKey().equals("gitee")) {
                    throw new ProjectException(at(file, source.section("repos." + entry.getKey()))
                            + "[repos." + entry.getKey() + "] is reserved for the "
                            + entry.getKey() + ": prefix — pick another name");
                }
                repos.put(entry.getKey(), repository(entry.getKey(), entry.getValue(),
                        reposSection, source, file));
            }
        }

        List<Requirement> requirements = List.of();
        Set<String> urlIds = new LinkedHashSet<>();
        Map<String, Object> depsSection = optionalSection(root, "deps");
        if (depsSection != null) {
            requirements = extractDependencies(depsSection, repos, "jeno.toml");
            for (Requirement requirement : requirements) {
                if (requirement.species() == Species.URL) {
                    urlIds.add(requirement.id());
                }
            }
        }

        Set<String> apiRequirements = Set.of();
        Map<String, Object> apiDepsSection = optionalSection(root, "deps-api");
        if (apiDepsSection != null) {
            apiRequirements = apiRequirementIds(apiDepsSection, requirements, repos,
                    "jeno.toml", null);
        }

        // [deps-dev] — test-only requirements. The prefix is the dependency
        // category and the suffix is its role: deps, deps-dev, deps-api.
        // Same declaration rules as [deps], and an id may not appear on both
        // sides — one declaration, one scope.
        List<Requirement> devRequirements = List.of();
        Map<String, Object> devDepsSection = optionalSection(root, "deps-dev");
        if (devDepsSection != null) {
            devRequirements = extractDependencies(devDepsSection, repos, "jeno.toml",
                    null, "deps-dev");
            Set<String> mainIds = new LinkedHashSet<>();
            for (Requirement requirement : requirements) {
                mainIds.add(requirement.id());
            }
            for (Requirement requirement : devRequirements) {
                if (mainIds.contains(requirement.id())) {
                    throw new ProjectException("dependency '" + requirement.id()
                            + "' is declared in both [deps] and [deps-dev] — pick one scope; "
                            + "a main dependency is already on the test classpath");
                }
                if (requirement.species() == Species.URL) {
                    urlIds.add(requirement.id());
                }
            }
        }

        Map<String, String> overrides = new LinkedHashMap<>();
        Map<String, Object> overridesSection = optionalSection(root, "overrides");
        if (overridesSection != null) {
            for (Map.Entry<String, Object> entry : overridesSection.entrySet()) {
                if (entry.getKey().isBlank() || unsafeText(entry.getKey())
                        || entry.getKey().contains("\\")) {
                    throw new ProjectException("[overrides] dependency name '" + entry.getKey()
                            + "' must not be blank or contain whitespace/control characters");
                }
                if (urlIds.contains(entry.getKey())) {
                    throw new ProjectException("[overrides]." + entry.getKey()
                            + " — a URL dependency has no version to override");
                }
                String pinned = requireString(overridesSection, "overrides", entry.getKey());
                requireConcreteVersion(entry.getKey(), pinned, "overrides");
                overrides.put(entry.getKey(), pinned);
            }
        }

        Map<String, String> scripts = new LinkedHashMap<>();
        Map<String, Object> scriptsSection = optionalSection(root, "scripts");
        if (scriptsSection != null) {
            for (Map.Entry<String, Object> entry : scriptsSection.entrySet()) {
                if (entry.getKey().isBlank()
                        || entry.getKey().chars().anyMatch(Character::isISOControl)) {
                    throw new ProjectException("[scripts] name '" + entry.getKey()
                            + "' must not be blank or contain control characters");
                }
                scripts.put(entry.getKey(), requireString(scriptsSection, "scripts", entry.getKey()));
            }
        }

        int maxDepth = 2;
        Map<String, Object> limitsSection = optionalSection(root, "limits");
        // SPEC.md §2.1: max-depth is optional, default 2 — an empty [limits] is
        // legal, only a declared-and-wrong value fails.
        if (limitsSection != null && limitsSection.containsKey("max-depth")) {
            maxDepth = requireInteger(limitsSection, "limits", "max-depth", 1, 255);
        }

        List<String> buildParameters = new ArrayList<>();
        List<String> processors = new ArrayList<>();
        Map<String, String> buildResources = new LinkedHashMap<>();
        Map<String, Object> buildSection = optionalSection(root, "build");
        if (buildSection != null) {
            for (Map.Entry<String, Object> entry : buildSection.entrySet()) {
                switch (entry.getKey()) {
                    case "parameters" -> {
                        for (String flag : stringArray(entry.getValue(), "[build].parameters")) {
                            buildParameters.add(flag);
                        }
                    }
                    case "processors" -> {
                        for (String coordinate : stringArray(entry.getValue(),
                                "[build].processors")) {
                            processors.add(coordinate);
                        }
                    }
                    case "resources" -> {
                        if (!(entry.getValue() instanceof Map<?, ?> resourcesTable)) {
                            throw new ProjectException(at(file, source.key("build", "resources"))
                                    + "[build.resources] must be a table of destination = "
                                    + "\"source-directory\" entries");
                        }
                        for (Map.Entry<?, ?> resource : resourcesTable.entrySet()) {
                            String destination = String.valueOf(resource.getKey());
                            SchemaSource.Site site = source.key("build.resources", destination);
                            if (!validResourceDestination(destination)) {
                                throw new ProjectException(at(file, site)
                                        + "[build.resources] destination '" + destination
                                        + "' must be a relative path of segments matching "
                                        + "[A-Za-z0-9._-] (no '..', no leading or trailing '/')");
                            }
                            if (!(resource.getValue() instanceof String sourceDir)
                                    || sourceDir.isBlank()) {
                                throw new ProjectException(at(file, site)
                                        + "[build.resources]." + destination
                                        + " must be a non-blank source directory string");
                            }
                            if (unsafeText(sourceDir)) {
                                throw new ProjectException(at(file, site)
                                        + "[build.resources]." + destination
                                        + " must not contain whitespace or control characters");
                            }
                            buildResources.put(destination, sourceDir);
                        }
                    }
                    default -> throw new ProjectException("[build]." + entry.getKey()
                            + " — the supported keys are 'parameters' (javac flags), "
                            + "'processors' (annotation-processor coordinates) and "
                            + "'resources' (extra resource directories)");
                }
            }
        }

        // [build].processors entries are "group:artifact:version" coordinates —
        // the version is mandatory there because a processor is a build tool,
        // not a library whose version the consumer should choose
        List<Requirement> processorRequirements = new ArrayList<>();
        for (String coordinate : processors) {
            int first = coordinate.indexOf(':');
            int second = first < 0 ? -1 : coordinate.indexOf(':', first + 1);
            if (second < 0 || second == coordinate.length() - 1
                    || coordinate.indexOf(':', second + 1) >= 0) {
                throw new ProjectException("[build].processors entry '" + coordinate
                        + "' must be group:artifact:version");
            }
            String processorId = coordinate.substring(0, second);
            String processorVersion = coordinate.substring(second + 1);
            processorRequirements.add(
                    requirement(processorId, processorVersion, "build.processors",
                            Map.of(), false));
        }

        // [test].include / [test].exclude: typed and closed here, so TestCommand
        // consumes validated patterns instead of re-reading (and swallowing) the file
        List<String> testInclude = List.of();
        List<String> testExclude = List.of();
        List<String> testJvmArgs = List.of();
        Map<String, String> testEnv = Map.of();
        List<String> testIncludeTags = List.of();
        List<String> testExcludeTags = List.of();
        int testRerunFailing = 0;
        Map<String, Object> testSection = optionalSection(root, "test");
        if (testSection != null) {
            testInclude = stringArrayAt(testSection, source, file, "test", "include");
            testExclude = stringArrayAt(testSection, source, file, "test", "exclude");
            testJvmArgs = stringArrayAt(testSection, source, file, "test", "jvmArgs");
            testIncludeTags = stringArrayAt(testSection, source, file, "test", "includeTags");
            testExcludeTags = stringArrayAt(testSection, source, file, "test", "excludeTags");
            testEnv = stringMapAt(testSection, source, file, "test", "env");
            if (testSection.containsKey("rerunFailing")) {
                testRerunFailing = requireInteger(testSection, "test", "rerunFailing", 0, 10);
            }
        }

        // [toolchain].jars: packaging metadata, not another dependency group.
        // The ids must already be in the locked closure; BundleCommand rejects
        // a stale list rather than silently shipping the wrong split.
        List<String> toolchain = new ArrayList<>();
        Map<String, Object> toolchainSection = optionalSection(root, "toolchain");
        if (toolchainSection != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (String id : stringArrayAt(toolchainSection, source, file, "toolchain", "jars")) {
                if (!seen.add(id)) {
                    throw new ProjectException("[toolchain].jars lists '" + id
                            + "' twice — each toolchain artifact is named once");
                }
                toolchain.add(id);
            }
        }

        CoverageConfig coverage = null;
        Map<String, Object> coverageSection = optionalSection(root, "coverage");
        if (coverageSection != null) {
            String agent = requireString(coverageSection, "coverage", "agent");
            String cli = requireString(coverageSection, "coverage", "cli");
            String exec = coverageSection.containsKey("exec")
                    ? requireString(coverageSection, "coverage", "exec") : "target/jacoco.exec";
            String report = coverageSection.containsKey("report")
                    ? requireString(coverageSection, "coverage", "report") : "target/coverage";
            double minLines = coverageSection.containsKey("minLines")
                    ? requirePercent(coverageSection, "coverage", "minLines") : 0.0;
            double minBranches = coverageSection.containsKey("minBranches")
                    ? requirePercent(coverageSection, "coverage", "minBranches") : 0.0;
            coverage = new CoverageConfig(agent, cli, exec, report, minLines, minBranches);
        }

        // [exclusions] and [replacements] are resolver rules over the declared
        // roots: the first removes a root's unwanted transitive subtrees, the
        // second substitutes a coordinate with a different one everywhere it
        // appears. Both are validated against the declarations already parsed.
        Map<String, String> declaredGroups = new LinkedHashMap<>();
        Map<String, String> declaredVersions = new LinkedHashMap<>();
        for (Requirement requirement : requirements) {
            declaredGroups.put(requirement.id(), "[deps]");
            declaredVersions.put(requirement.id(), requirement.version());
        }
        for (Requirement requirement : devRequirements) {
            declaredGroups.putIfAbsent(requirement.id(), "[deps-dev]");
            declaredVersions.putIfAbsent(requirement.id(), requirement.version());
        }
        for (Requirement requirement : processorRequirements) {
            declaredGroups.putIfAbsent(requirement.id(), "[build].processors");
            declaredVersions.putIfAbsent(requirement.id(), requirement.version());
        }
        Map<String, List<DependencyExclusion>> exclusions = parseExclusions(
                optionalSection(root, "exclusions"), declaredGroups, source, file);
        Map<String, Requirement> replacements = parseReplacements(
                optionalSection(root, "replacements"), overrides, declaredGroups,
                declaredVersions, repos, source, file);

        return new JenoProject(name, group, version, main, javaVersion, maxDepth, requirements,
                apiRequirements, overrides, scripts, repos, buildParameters, devRequirements,
                summary, homepage, license, processors, processorRequirements,
                testInclude, testExclude, testJvmArgs, testEnv,
                testIncludeTags, testExcludeTags, testRerunFailing, toolchain,
                exclusions, replacements, buildResources, coverage);
    }

    private static double requirePercent(Map<String, Object> section, String sectionName,
                                         String key) {
        Object value = section.get(key);
        if (!(value instanceof Long number)) {
            throw new ProjectException("[" + sectionName + "]." + key
                    + " must be an integer percentage between 0 and 100");
        }
        if (number < 0 || number > 100) {
            throw new ProjectException("[" + sectionName + "]." + key
                    + " must be between 0 and 100, got " + value);
        }
        return number.doubleValue();
    }

    private static boolean validResourceDestination(String destination) {
        if (destination == null || destination.isBlank()
                || destination.startsWith("/") || destination.endsWith("/")
                || destination.contains("\\")) {
            return false;
        }
        for (String segment : destination.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")
                    || !segment.matches("[A-Za-z0-9._-]+")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses {@code [exclusions]}: each entry maps a declared root dependency
     * to the {@code group:artifact} patterns removed from its subtree. The key
     * must name a declaration in {@code [deps]}, {@code [deps-dev]} or
     * {@code [build].processors}; unknown roots are typos, not silent no-ops.
     */
    private static Map<String, List<DependencyExclusion>> parseExclusions(
            Map<String, Object> section, Map<String, String> declaredGroups,
            SchemaSource source, String file) {
        if (section == null) {
            return Map.of();
        }
        Map<String, List<DependencyExclusion>> exclusions = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : section.entrySet()) {
            String owner = entry.getKey();
            SchemaSource.Site site = source.key("exclusions", owner);
            if (!declaredGroups.containsKey(owner)) {
                throw new ProjectException(at(file, site) + "[exclusions]." + owner
                        + " must name a dependency declared in [deps], [deps-dev] or "
                        + "[build].processors — declared: "
                        + (declaredGroups.isEmpty() ? "(none)"
                                : String.join(", ", declaredGroups.keySet())));
            }
            if (!(entry.getValue() instanceof List<?> entries)) {
                throw new ProjectException(at(file, site) + "[exclusions]." + owner
                        + " must be a string array of group:artifact patterns");
            }
            Set<DependencyExclusion> patterns = new LinkedHashSet<>();
            for (Object raw : entries) {
                if (!(raw instanceof String text) || text.isBlank()) {
                    throw new ProjectException(at(file, site) + "[exclusions]." + owner
                            + " entries must be non-blank group:artifact strings");
                }
                if (unsafeText(text)) {
                    throw new ProjectException(at(file, site) + "[exclusions]." + owner
                            + " entry '" + text + "' must not contain whitespace or "
                            + "control characters");
                }
                String[] parts = text.split(":", -1);
                if (parts.length != 2 || !exclusionPart(parts[0]) || !exclusionPart(parts[1])) {
                    throw new ProjectException(at(file, site) + "[exclusions]." + owner
                            + " entry '" + text + "' must be group:artifact — either side "
                            + "may be '*' (for example dom4j:dom4j, *:slf4j-api or *:*)");
                }
                patterns.add(new DependencyExclusion(parts[0], parts[1]));
            }
            exclusions.put(owner, List.copyOf(patterns));
        }
        return exclusions;
    }

    private static boolean exclusionPart(String part) {
        return part.equals("*") || COORDINATE_PART.matcher(part).matches();
    }

    /**
     * Parses {@code [replacements]}: each entry maps an old coordinate to a
     * Maven coordinate {@code group:artifact:version} (optionally prefixed by a
     * {@code type = "maven"} repository alias, {@code repo:group:artifact:version}).
     * Chains are flattened and cycles rejected; the resulting map always points
     * at a final, non-replaced coordinate.
     */
    private static Map<String, Requirement> parseReplacements(
            Map<String, Object> section, Map<String, String> overrides,
            Map<String, String> declaredGroups, Map<String, String> declaredVersions,
            Map<String, Repository> repos, SchemaSource source, String file) {
        if (section == null) {
            return Map.of();
        }
        Map<String, Requirement> raw = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : section.entrySet()) {
            String oldId = entry.getKey();
            SchemaSource.Site site = source.key("replacements", oldId);
            if (oldId.isBlank() || unsafeText(oldId) || oldId.contains("\\")) {
                throw new ProjectException(at(file, site) + "[replacements] coordinate '"
                        + oldId + "' must not be blank or contain whitespace/control characters");
            }
            try {
                mavenKey(oldId, "replacements", "a replaced coordinate's");
            } catch (ProjectException e) {
                throw new ProjectException(at(file, site) + e.getMessage());
            }
            if (!(entry.getValue() instanceof String value) || value.isBlank()) {
                throw new ProjectException(at(file, site) + "[replacements]." + oldId
                        + " must be a coordinate string like \"group:artifact:version\"");
            }
            if (unsafeText(value)) {
                throw new ProjectException(at(file, site) + "[replacements]." + oldId
                        + " must not contain whitespace or control characters");
            }
            Requirement target = replacementTarget(oldId, value, repos, file, site);
            if (target.id().equals(oldId)) {
                throw new ProjectException(at(file, site) + "[replacements]." + oldId
                        + " replaces a coordinate with itself — use [overrides] to change "
                        + "its version");
            }
            raw.put(oldId, target);
        }

        Map<String, Requirement> flattened = new LinkedHashMap<>();
        for (String oldId : raw.keySet()) {
            Set<String> trail = new LinkedHashSet<>();
            String current = oldId;
            Requirement target = raw.get(current);
            while (true) {
                if (!trail.add(current)) {
                    throw new ProjectException("[replacements] contains a cycle: "
                            + String.join(" -> ", trail) + " -> " + current);
                }
                current = target.id();
                Requirement next = raw.get(current);
                if (next == null) {
                    flattened.put(oldId, target);
                    break;
                }
                target = next;
            }
        }

        Map<String, String> originByTarget = new LinkedHashMap<>();
        for (Map.Entry<String, Requirement> entry : flattened.entrySet()) {
            String oldId = entry.getKey();
            Requirement target = entry.getValue();
            String previous = originByTarget.putIfAbsent(target.id(), oldId);
            if (previous != null && !flattened.get(previous).equals(target)) {
                throw new ProjectException("[replacements]." + previous + " and [replacements]."
                        + oldId + " both replace with '" + target.id()
                        + "' at different versions or sources — make them the same");
            }
            if (overrides.containsKey(oldId)) {
                throw new ProjectException("[overrides]." + oldId + " — '" + oldId
                        + "' is replaced by '" + target.id()
                        + "'; pin the replacement coordinate instead");
            }
            String pinned = overrides.get(target.id());
            if (pinned != null && !pinned.equals(target.version())) {
                throw new ProjectException("[replacements]." + oldId + " pins '" + target.id()
                        + "' at " + target.version() + " but [overrides] pins it at " + pinned
                        + " — make them the same");
            }
            String group = declaredGroups.get(target.id());
            if (group != null && !declaredVersions.get(target.id()).equals(target.version())) {
                throw new ProjectException("[replacements]." + oldId + " pins '" + target.id()
                        + "' at " + target.version() + " but " + group + " declares it at "
                        + declaredVersions.get(target.id()) + " — make them the same");
            }
        }
        return flattened;
    }

    /** One replacement target: {@code g:a:v} (Central) or {@code repo:g:a:v} (Maven repo). */
    private static Requirement replacementTarget(String oldId, String raw,
            Map<String, Repository> repos, String file, SchemaSource.Site site) {
        String[] parts = raw.split(":", -1);
        String repository = null;
        String group;
        String artifact;
        String version;
        if (parts.length == 3) {
            group = parts[0];
            artifact = parts[1];
            version = parts[2];
        } else if (parts.length == 4) {
            repository = parts[0];
            if (!NAME.matcher(repository).matches()) {
                throw new ProjectException(at(file, site) + "[replacements]." + oldId
                        + " = \"" + raw + "\" — the repository prefix must match "
                        + "[a-z][a-z0-9-]*");
            }
            if (!repos.containsKey(repository)) {
                throw new ProjectException(at(file, site) + "[replacements]." + oldId
                        + " = \"" + raw + "\" names repository '" + repository
                        + "' which is not declared in [repos] — declared: "
                        + (repos.isEmpty() ? "(none)" : String.join(", ", repos.keySet())));
            }
            if (repos.get(repository).layout() != Repository.Layout.MAVEN) {
                throw new ProjectException(at(file, site) + "[replacements]." + oldId
                        + " = \"" + raw + "\" — replacement repository '" + repository
                        + "' must use type = \"maven\"");
            }
            group = parts[1];
            artifact = parts[2];
            version = parts[3];
        } else {
            throw new ProjectException(at(file, site) + "[replacements]." + oldId
                    + " = \"" + raw + "\" must be group:artifact:version (or "
                    + "repo:group:artifact:version for a Maven repository from [repos])");
        }
        if (!COORDINATE_PART.matcher(group).matches()
                || !COORDINATE_PART.matcher(artifact).matches()) {
            throw new ProjectException(at(file, site) + "[replacements]." + oldId
                    + " = \"" + raw + "\" must name a Maven group:artifact coordinate");
        }
        requireConcreteVersion(oldId, version, "replacements");
        String id = group + ":" + artifact;
        return new Requirement(id, Species.CENTRAL, group, artifact, version, repository,
                null, null, null, null, null, null);
    }

    /**
     * Parses a {@code [deps-api]} marker table. Every entry must name an
     * existing {@code [deps]} declaration and carry the exact same value; the
     * table is an API-visibility annotation, never a second declaration.
     */
    static Set<String> apiRequirementIds(Map<String, Object> apiSection,
                                         List<Requirement> base,
                                         Map<String, Repository> repos,
                                         String where,
                                         String sibling) {
        return apiRequirementIds(apiSection, base, repos, where, sibling, null);
    }

    static Set<String> apiRequirementIds(Map<String, Object> apiSection,
                                         List<Requirement> base,
                                         Map<String, Repository> repos,
                                         String where,
                                         String sibling,
                                         String siblingGroup) {
        for (Map.Entry<String, Object> entry : apiSection.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?>) {
                throw new ProjectException("[deps-api]." + entry.getKey()
                        + " is not a direct id = value marker; dependency values carry their "
                        + "repository as repo:version");
            }
        }
        List<Requirement> marked = extractDescriptorDependencies(apiSection, repos, where,
                sibling, siblingGroup);
        Map<String, Requirement> declared = new LinkedHashMap<>();
        for (Requirement requirement : base) {
            declared.put(requirement.id(), requirement);
        }
        Set<String> ids = new LinkedHashSet<>();
        for (Requirement requirement : marked) {
            Requirement original = declared.get(requirement.id());
            if (original == null) {
                throw new ProjectException("[deps-api]." + requirement.id()
                        + " must first be declared in [deps] — [deps] is the declaration "
                        + "table; [deps-api] only marks exported API deps");
            }
            if (!original.equals(requirement)) {
                throw new ProjectException("[deps-api]." + requirement.id()
                        + " must repeat the [deps] declaration exactly; [deps-api] is a "
                        + "marker, not a second version/source");
            }
            ids.add(requirement.id());
        }
        return Set.copyOf(ids);
    }

    /**
     * Parses one dependency declaration the way {@code jeno add} receives it —
     * the same shapes and rules as the {@code [deps]} table, without a file.
     */
    public static Requirement parseRequirement(String key, String value) {
        // add validates the shape here; whether the named repository is declared
        // is checked when the edited manifest is parsed for real
        return requirement(key, value, "jeno add", Map.of(), false);
    }

    // ------------------------------------------------------------------
    // [deps] — shared with the descriptor reader
    // ------------------------------------------------------------------

    /**
     * Extracts the requirements of one dependency table. Repository selection
     * is a value fact ({@code repo:version}); nested {@code [deps.repo]} and
     * {@code [deps-dev.repo]} tables are deliberately rejected.
     */
    static List<Requirement> extractDependencies(
            Map<String, Object> deps, Map<String, Repository> repos, String where) {
        return extractDependencies(deps, repos, where, null, "deps", null);
    }

    /** The full form: {@code sibling} is set when the file came from an jeno: repository. */
    static List<Requirement> extractDependencies(
            Map<String, Object> deps, Map<String, Repository> repos, String where, String sibling) {
        return extractDependencies(deps, repos, where, sibling, "deps", null);
    }

    /** Descriptor siblings inherit the descriptor's group namespace when bare. */
    static List<Requirement> extractDescriptorDependencies(
            Map<String, Object> deps, Map<String, Repository> repos, String where,
            String sibling, String siblingGroup) {
        return extractDependencies(deps, repos, where, sibling, "deps", siblingGroup);
    }

    /** The same extraction under a named dependency root ({@code deps-dev}). */
    static List<Requirement> extractDependencies(
            Map<String, Object> deps, Map<String, Repository> repos, String where,
            String sibling, String dependencySection) {
        return extractDependencies(deps, repos, where, sibling, dependencySection, null);
    }

    private static List<Requirement> extractDependencies(
            Map<String, Object> deps, Map<String, Repository> repos, String where,
            String sibling, String dependencySection, String siblingGroup) {

        List<Requirement> requirements = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (Map.Entry<String, Object> entry : deps.entrySet()) {
            String key = entry.getKey();
            if (entry.getValue() instanceof Map<?, ?>) {
                throw new ProjectException("[" + where + "] [" + dependencySection + "." + key
                        + "] — repository-group dependency tables were removed; declare the "
                        + "dependency inside [" + dependencySection + "] with a value like "
                        + "\"repo:version\"");
            }
            Requirement parsed = requirement(key, entry.getValue(), where, repos, true,
                    sibling, siblingGroup);
            if (parsed.nativeTests()
                    && !(where.equals("jeno.toml") && dependencySection.equals("deps-dev"))) {
                if (where.equals("descriptor")) {
                    throw new ProjectException("[" + where + "] '" + key
                            + "' — a descriptor carries main dependencies only; the "
                            + "native :tests variant is a test-only dependency declared in "
                            + "the consumer's [deps-dev]");
                }
                throw new ProjectException("[" + where + "] [" + dependencySection + "] '"
                        + key + "' — a native :tests variant is test-only; declare it in "
                        + "[deps-dev] instead");
            }
            add(requirements, ids, parsed, where, dependencySection);
        }
        return List.copyOf(requirements);
    }

    private static void add(List<Requirement> out, Set<String> ids, Requirement requirement,
                            String where, String dependencySection) {
        if (!ids.add(requirement.id())) {
            throw new ProjectException("[" + where + "] dependency '" + requirement.id()
                    + "' is declared twice — an id may appear once across all ["
                    + dependencySection + "] sections");
        }
        out.add(requirement);
    }

    /**
     * One {@code [repos]} entry. Only the explicit {@code type}/{@code url}
     * table shape is accepted; string declarations are a removed feature and
     * produce a structured migration error.
     */
    private static Repository repository(String name, Object value,
                                         Map<String, Object> reposSection,
                                         SchemaSource source, String file) {
        if (value instanceof String legacy) {
            throw new ProjectException(at(file, source.key("repos", name))
                    + "[repos." + name + "] = \"" + legacy + "\" — string repository "
                    + "declarations were removed; write a structured table instead:\n"
                    + "  [repos." + name + "]\n"
                    + "  type = \"maven\"   # omit type for the default Jeno layout\n"
                    + "  url = \"…\"");
        }
        if (!(value instanceof Map<?, ?> table)) {
            throw new ProjectException(at(file, source.key("repos", name))
                    + "[repos." + name + "] must be a table with type/url");
        }
        for (Object key : table.keySet()) {
            if (!key.equals("type") && !key.equals("url") && !key.equals("insecure")) {
                throw new ProjectException(at(file, source.key("repos." + name,
                        String.valueOf(key)))
                        + "[repos." + name + "]." + key
                        + " is not a key — allowed: type, url, insecure");
            }
        }
        Object typeValue = table.get("type");
        if (typeValue != null && !(typeValue instanceof String)) {
            throw new ProjectException(at(file, source.key("repos." + name, "type"))
                    + "[repos." + name + "].type must be \"maven\" or \"jeno\"");
        }
        // jeno-native is the product's default layout. Maven is the explicit
        // foreign layout; the structured table has no string-declaration path.
        String type = typeValue == null ? "jeno" : (String) typeValue;
        Object insecureValue = table.get("insecure");
        if (insecureValue != null && !(insecureValue instanceof Boolean)) {
            throw new ProjectException(at(file, source.key("repos." + name, "insecure"))
                    + "[repos." + name + "].insecure must be true or false");
        }
        boolean insecure = Boolean.TRUE.equals(insecureValue);
        Object urlValue = table.get("url");
        if (!(urlValue instanceof String url) || url.isBlank()) {
            throw new ProjectException(at(file, source.section("repos." + name))
                    + "[repos." + name + "] needs a url = \"https://…\" or a directory");
        }
        try {
            return Repository.of(name, type, url, insecure);
        } catch (IllegalArgumentException e) {
            throw new ProjectException(at(file, source.key("repos." + name, "type"))
                    + "[repos." + name + "] — " + e.getMessage());
        }
    }

    /** One {@code key = value} entry, classified by the value's shape. */
    static Requirement requirement(String key, Object value, String where,
                                   Map<String, Repository> repos, boolean checkRepos) {
        return requirement(key, value, where, repos, checkRepos, null, null);
    }

    /**
     * The full form. {@code sibling} is the jeno-native repository a descriptor
     * was fetched from: a bare name there addresses another artifact in that same
     * repository — a descriptor cannot name repositories (they are rules), but it
     * can say "the sibling called gadget, version 0.9.0".
     */
    static Requirement requirement(String key, Object value, String where,
                                   Map<String, Repository> repos, boolean checkRepos,
                                   String sibling) {
        return requirement(key, value, where, repos, checkRepos, sibling, null);
    }

    private static Requirement requirement(String key, Object value, String where,
                                           Map<String, Repository> repos, boolean checkRepos,
                                           String sibling, String siblingGroup) {
        if (sibling != null && value instanceof String raw
                && !raw.isBlank() && !raw.startsWith("gh:") && !raw.startsWith("https://")
                && !raw.startsWith("http://") && !raw.contains(":") && !key.contains(":")) {
            return nativeInNamedRepository(key, raw, null, sibling, where, siblingGroup);
        }
        if (key.isBlank() || unsafeText(key) || key.contains("\\")) {
            throw new ProjectException("[" + where + "] dependency name '" + key
                    + "' must not be blank or contain whitespace/control characters");
        }
        if (!(value instanceof String raw) || raw.isBlank()) {
            throw new ProjectException("[" + where + "] '" + key
                    + "' must be a quoted string (a version, gh: shorthand, or jar URL)");
        }
        if (unsafeText(raw)) {
            throw new ProjectException("[" + where + "] '" + key
                    + "' must not contain whitespace or control characters");
        }

        if (raw.startsWith("gitee:")) {
            throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                    + "\"' — the gitee: species was removed (Gitee release assets need a "
                    + "token even to read). Use the release jar URL directly "
                    + "(\"https://gitee.com/<owner>/<repo>/releases/download/<tag>/<artifact>.jar\"), "
                    + "or publish to your own host and declare it in [repos]");
        }

        if (raw.startsWith("gh:")) {
            Matcher matcher = NATIVE_VALUE.matcher(raw);
            if (!matcher.matches()) {
                throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                        + "\"' must be in the form gh:owner/repo@tag");
            }
            String owner = matcher.group(1);
            String repo = matcher.group(2);
            String tag = matcher.group(3);
            Matcher tagMatcher = TAG.matcher(tag);
            if (!tagMatcher.matches()) {
                throw new ProjectException("[" + where + "] '" + key + "' uses tag '" + tag
                        + "' — a Jeno-native tag is an optional v plus semver (v1.2.3, 1.2.3-rc1)");
            }
            if (!OWNER.matcher(owner).matches() || !OWNER.matcher(repo).matches()) {
                throw new ProjectException("[" + where + "] '" + key
                        + "' — owner and repo must match " + OWNER.pattern());
            }
            String ghBase = nativeBaseKey(key, where, "gh:");
            String ghClassifier = ghBase.equals(key) ? null : TESTS_CLASSIFIER;
            return new Requirement(key, Species.GH, null, null, tagMatcher.group(1),
                    null, null, owner, repo, tag, ghClassifier);
        }

        if (raw.startsWith(LegacyNames.REPOSITORY_PREFIX)) {
            throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                    + "\"' — " + LegacyNames.repositoryPrefix(raw));
        }
        if (raw.startsWith("maven:https://") || raw.startsWith("maven:http://")) {
            return absoluteMaven(key, raw, where);
        }

        if (raw.startsWith("https://") || raw.startsWith("http://")) {
            if (raw.endsWith(".jar")) {
                if (!raw.startsWith("https://")) {
                    throw new ProjectException("[" + where + "] '" + key
                            + "' — a bare jar URL must use https, got '" + raw + "'");
                }
                java.net.URI uri;
                try {
                    uri = java.net.URI.create(raw);
                } catch (IllegalArgumentException e) {
                    throw new ProjectException("[" + where + "] '" + key
                            + "' — invalid jar URL: " + e.getMessage());
                }
                if (uri.getRawUserInfo() != null) {
                    throw new ProjectException("[" + where + "] '" + key
                            + "' — a dependency URL must not embed credentials; put them in"
                            + " credentials.toml instead");
                }
                if (uri.getHost() == null || uri.getHost().isBlank()) {
                    throw new ProjectException("[" + where + "] '" + key
                            + "' — a bare jar URL must be an absolute URL with a host");
                }
                // A URL leaf has no version concept; the internal sentinel keeps
                // lock/display code total without pretending the URL is a version.
                return new Requirement(key, Species.URL, null, null, "url", null,
                        raw, null, null, null);
            }
            Requirement absolute = absoluteNative(key, raw, where);
            if (absolute != null) {
                return absolute;
            }
            if (raw.startsWith("https://")) {
                throw new ProjectException("[" + where + "] '" + key
                        + "' — a URL dependency must end in .jar, or be an absolute "
                        + "native source of the form https://repo.example/@1.2.3");
            }
            throw new ProjectException("[" + where + "] '" + key + "' — plain http is only "
                    + "accepted as a literal private-network absolute native source "
                    + "(http://<private-ip>/repo/@1.2.3)");
        }

        // "name:version" names a repository (SPEC.md §2.1, value shapes): the
        // colon-prefix has to look like a repository name and carry a version.
        // Anything else — "1.2.3", or a prefix that is not a repo name — stays a
        // Central version below.
        int namedColon = raw.indexOf(':');
        if (namedColon > 0) {
            String name = raw.substring(0, namedColon);
            String version = raw.substring(namedColon + 1).strip();
            if (NAME.matcher(name).matches() && !version.isEmpty()) {
                if (repos == null) {
                    throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                            + "\"' — descriptors cannot declare repository aliases; use an "
                            + "absolute native source such as "
                            + "\"https://repo.example/@1.2.3\" when the dependency is "
                            + "outside the descriptor's repository (SPEC.md §3.2)");
                }
                boolean namedJeno = repos != null && checkRepos
                        && repos.get(name) != null
                        && repos.get(name).layout() == Repository.Layout.JENO;
                if (namedJeno || (!checkRepos && !key.contains(":"))) {
                    // "repo:version": a named jeno-native repository, keyed by
                    // the native coordinate (group/name or bare name)
                    Repository named = repos.get(name);
                    return nativeInNamedRepository(key, version, name,
                            named == null ? null : named.declaration(), where, null);
                }
                if (checkRepos && !repos.containsKey(name)) {
                    throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                            + "\"' names repository '" + name + "' which is not declared in "
                            + "[repos] — declared: " + (repos.isEmpty() ? "(none)"
                                    : String.join(", ", repos.keySet())));
                }
                if (version.contains(" ") || version.contains("\t")) {
                    throw new ProjectException("[" + where + "] '" + key
                            + "' — a version must not contain whitespace");
                }
                MavenKey coordinate = mavenKey(key, where, "a repository dependency's");
                requireConcreteVersion(key, version, where);
                return new Requirement(key, Species.CENTRAL, coordinate.group(),
                        coordinate.artifact(), version, name, null, null, null, null, null,
                        coordinate.classifier());
            }
        }

        // A bare value is a Central version; the key is group:artifact or
        // group:artifact:classifier (for example tests / linux-x86_64).
        MavenKey coordinate = mavenKey(key, where, "a Central dependency's");
        requireConcreteVersion(key, raw, where);
        return new Requirement(key, Species.CENTRAL, coordinate.group(),
                coordinate.artifact(), raw, null, null, null, null, null, null,
                coordinate.classifier());
    }

    private record MavenKey(String group, String artifact, String classifier) {}

    /** Parses {@code group:artifact[:classifier]} for a Maven dependency key. */
    private static MavenKey mavenKey(String key, String where, String kind) {
        String[] parts = key.split(":", -1);
        if (parts.length < 2 || parts.length > 3
                || !COORDINATE_PART.matcher(parts[0]).matches()
                || !COORDINATE_PART.matcher(parts[1]).matches()
                || (parts.length == 3 && !COORDINATE_PART.matcher(parts[2]).matches())) {
            throw new ProjectException("[" + where + "] '" + key
                    + "' — " + kind + " key must be 'group:artifact' or "
                    + "'group:artifact:classifier'");
        }
        return new MavenKey(parts[0], parts[1], parts.length == 3 ? parts[2] : null);
    }

    /**
     * Parse the descriptor-safe absolute Maven form:
     * {@code maven:https://nexus.example/repository/@1.2.3}. The key remains
     * the Maven coordinate ({@code group:artifact[:classifier]}), while the repository URL
     * is a portable fact rather than a local alias. Local Maven sources are
     * rejected in this form for the same replayability reason as local native
     * sources; consumers with a local path must declare a repository alias.
     */
    private static Requirement absoluteMaven(String key, String raw, String where) {
        MavenKey coordinate = mavenKey(key, where, "an absolute Maven dependency's");
        String location = raw.substring("maven:".length());
        int at = location.lastIndexOf('@');
        if (at <= location.indexOf("://") + 2) {
            throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                    + "\"' — absolute Maven source needs a version after the final @");
        }
        String base = location.substring(0, at);
        String version = location.substring(at + 1).strip();
        Matcher tag = TAG.matcher(version);
        if (!tag.matches()) {
            throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                    + "\"' — absolute Maven source version must be semver after the final @");
        }
        Repository repository;
        try {
            repository = Repository.parse("maven:" + base);
        } catch (IllegalArgumentException e) {
            throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                    + "\"' — the part before @ must be an absolute Maven repository URL: "
                    + e.getMessage());
        }
        if (repository.layout() != Repository.Layout.MAVEN
                || repository.transport() != Repository.Transport.NETWORK) {
            throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                    + "\"' — absolute Maven source must be a network Maven repository "
                    + "(maven:https://…/@version or private maven:http://…/@version)");
        }
        return new Requirement(key, Species.CENTRAL, coordinate.group(),
                coordinate.artifact(), tag.group(1), null,
                repository.declaration(), null, null, null, null, coordinate.classifier());
    }

    /**
     * Parse the descriptor-safe absolute native form:
     * {@code https://repo.example/base/@1.2.3}. The last {@code @} separates the
     * repository base from the version; the URL before it is a Jeno repository,
     * never a literal jar URL. Local sources are intentionally not accepted in
     * this form because a published descriptor must be replayable on another
     * machine.
     */
    private static Requirement absoluteNative(String key, String raw, String where) {
        int at = raw.lastIndexOf('@');
        if (at <= raw.indexOf("://") + 2) {
            return null;
        }
        String base = raw.substring(0, at);
        String version = raw.substring(at + 1).strip();
        Matcher tag = TAG.matcher(version);
        if (!tag.matches()) {
            throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                    + "\"' — absolute native source version must be semver after the final @ "
                    + "(1.2.3 or 1.2.3-rc1)");
        }
        Repository repository;
        try {
            repository = Repository.parse("jeno:" + base);
        } catch (IllegalArgumentException e) {
            throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                    + "\"' — the part before @ must be an absolute Jeno repository URL: "
                    + e.getMessage());
        }
        if (repository.layout() != Repository.Layout.JENO || repository.isLocal()) {
            throw new ProjectException("[" + where + "] '" + key + " = \"" + raw
                    + "\"' — absolute native source must be a network Jeno repository "
                    + "(https://…/@version or private http://…/@version)");
        }
        return nativeInNamedRepository(key, tag.group(1), null,
                repository.declaration(), where, null);
    }

    /**
     * A dependency on a native release inside an {@code jeno:} repository: the key
     * is the native coordinate ({@code group/name} or a legacy bare name), the
     * version is semver, and metadata comes from the descriptor beside the jar —
     * the same parse path as
     * gh:. {@code repository} is the manifest alias when one is available;
     * {@code repositoryUrl} is the canonical source used by descriptors and
     * aliases alike.
     */
    private static Requirement nativeInNamedRepository(String key, String version,
                                                       String repository, String repositoryUrl,
                                                       String where, String siblingGroup) {
        String baseKey = nativeBaseKey(key, where, "a Jeno-native repository");
        String classifier = baseKey.equals(key) ? null : TESTS_CLASSIFIER;
        if (baseKey.contains(":")) {
            throw new ProjectException("[" + where + "] '" + key + "' — a dependency from a "
                    + "Jeno-native repository is addressed by group/name (or a bare name "
                    + "for an unscoped legacy artifact), not Maven group:artifact");
        }
        String coordinate = baseKey.contains("/") || siblingGroup == null
                ? baseKey : NativeCoordinate.of(siblingGroup, baseKey);
        String group = NativeCoordinate.groupOf(coordinate);
        if (group != null && !NativeCoordinate.isValidGroup(group)) {
            throw new ProjectException("[" + where + "] dependency group '" + group
                    + "' must match [A-Za-z0-9][A-Za-z0-9._-]*");
        }
        if (!NativeCoordinate.isValidCoordinate(coordinate)) {
            throw new ProjectException("[" + where + "] dependency name '" + key
                    + "' must be a native coordinate: group/name or a bare "
                    + "[a-z][a-z0-9-]* name");
        }
        String stripped = version == null ? "" : version.strip();
        Matcher tag = TAG.matcher(stripped);
        if (!tag.matches()) {
            throw new ProjectException("[" + where + "] '" + key + "' uses version '"
                    + stripped + "' — a Jeno-native repository holds semver releases "
                    + "(1.2.3, 1.2.3-rc1)");
        }
        String id = classifier == null ? coordinate : coordinate + ":" + classifier;
        return new Requirement(id, Species.NAMED, null, null, tag.group(1),
                repository, repositoryUrl, null, null, null, null, classifier);
    }

    /** The classifier suffix the native publish pipeline knows how to ship. */
    static final String TESTS_CLASSIFIER = "tests";

    /**
     * Splits a declared native key into its coordinate and an optional
     * {@code :tests} companion suffix. The suffix is only meaningful for
     * native species (a Maven {@code group:artifact} key never reaches here).
     */
    private static String nativeBaseKey(String key, String where, String kind) {
        if (!key.endsWith(":" + TESTS_CLASSIFIER)) {
            return key;
        }
        String base = key.substring(0, key.length() - TESTS_CLASSIFIER.length() - 1);
        if (base.isBlank() || base.contains(":")) {
            throw new ProjectException("[" + where + "] '" + key + "' — a " + kind
                    + " dependency key is a native coordinate (group/name or a bare name), "
                    + "optionally followed by :tests");
        }
        return base;
    }

    private static boolean unsafeText(String text) {
        return text.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c));
    }

    /** A strict https homepage: absolute URL with a host and no embedded credentials. */
    static boolean isHttpsUrl(String value) {
        if (value == null || unsafeText(value)) {
            return false;
        }
        try {
            java.net.URI uri = java.net.URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getHost() != null && !uri.getHost().isBlank()
                    && uri.getRawUserInfo() == null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static void requireConcreteVersion(String key, String version, String where) {
        if (version.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))
                || version.contains("/") || version.contains("\\")) {
            throw new ProjectException("[" + where + "] '" + key
                    + "' — a version must not contain whitespace, control characters"
                    + " or path separators");
        }
        if (version.contains("${")) {
            throw new ProjectException("[" + where + "] '" + key
                    + "' — jeno.toml does not interpolate properties; versions are literal");
        }
        if (version.startsWith("[") || version.startsWith("(")) {
            throw new ProjectException("[" + where + "] '" + key
                    + "' — version ranges are not supported; Jeno pins exact versions");
        }
        if (version.endsWith("-SNAPSHOT")) {
            throw new ProjectException("[" + where + "] '" + key
                    + "' — snapshot versions are not supported");
        }
    }

    // ------------------------------------------------------------------
    // typed accessors
    // ------------------------------------------------------------------

    private static Map<String, Object> section(Map<String, Object> root, String name) {
        Map<String, Object> section = optionalSection(root, name);
        if (section == null) {
            throw new ProjectException("[" + name + "] is required");
        }
        return section;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> optionalSection(Map<String, Object> root, String name) {
        Object value = root.get(name);
        return value == null ? null : (Map<String, Object>) value;
    }

    /** A non-empty array of non-blank strings — {@code [build]} keys share this shape. */
    private static List<String> stringArray(Object value, String where) {
        if (!(value instanceof List<?> entries)) {
            throw new ProjectException(where + " must be a string array");
        }
        List<String> result = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof String text) || text.isBlank()) {
                throw new ProjectException(where + " entries must be non-blank strings");
            }
            result.add(text);
        }
        return result;
    }

    /**
     * The same shape check, with the key's line and column on failure — used by
     * {@code [test]}, whose patterns used to be read a second time (and errors
     * swallowed) by {@code TestCommand}.
     */
    private static List<String> stringArrayAt(Map<String, Object> section, SchemaSource source,
                                              String file, String sectionName, String key) {
        Object value = section.get(key);
        if (value == null) {
            return List.of();
        }
        String where = "[" + sectionName + "]" + "." + key;
        SchemaSource.Site site = source.key(sectionName, key);
        if (!(value instanceof List<?> entries)) {
            throw new ProjectException(at(file, site) + where + " must be a string array");
        }
        List<String> result = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof String text) || text.isBlank()) {
                throw new ProjectException(at(file, site) + where
                        + " entries must be non-blank strings");
            }
            result.add(text);
        }
        return result;
    }

    /**
     * A string-to-string table with the key's line and column on failure —
     * used by {@code [test].env}, whose names are arbitrary environment
     * variables rather than schema keys. Empty values are legal.
     */
    private static Map<String, String> stringMapAt(Map<String, Object> section,
                                                   SchemaSource source, String file,
                                                   String sectionName, String key) {
        Object value = section.get(key);
        if (value == null) {
            return Map.of();
        }
        String where = "[" + sectionName + "]" + "." + key;
        SchemaSource.Site site = source.key(sectionName, key);
        if (!(value instanceof Map<?, ?> entries)) {
            throw new ProjectException(at(file, site) + where
                    + " must be a table of NAME = \"value\" strings");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : entries.entrySet()) {
            String name = String.valueOf(entry.getKey());
            SchemaSource.Site entrySite = source.key(sectionName + "." + key, name);
            if (entrySite == null) {
                entrySite = site;
            }
            if (name.isBlank() || name.contains("=")
                    || name.chars().anyMatch(Character::isISOControl)) {
                throw new ProjectException(at(file, entrySite) + where + " name '" + name
                        + "' must be non-blank and contain no '=' or control characters");
            }
            if (!(entry.getValue() instanceof String text)) {
                throw new ProjectException(at(file, entrySite) + where + "." + name
                        + " must be a string");
            }
            result.put(name, text);
        }
        return Map.copyOf(result);
    }

    private static String requireString(Map<String, Object> section, String sectionName, String key) {
        Object value = section.get(key);
        if (!(value instanceof String string) || string.isBlank()) {
            throw new ProjectException("[" + sectionName + "]." + key + " must be a non-blank string");
        }
        return string;
    }

    private static int requireInteger(
            Map<String, Object> section, String sectionName, String key, int min, int max) {
        Object value = section.get(key);
        if (!(value instanceof Long integer)) {
            throw new ProjectException("[" + sectionName + "]." + key + " must be an integer");
        }
        if (integer < min || integer > max) {
            throw new ProjectException("[" + sectionName + "]." + key + " must be between "
                    + min + " and " + max + ", got " + integer);
        }
        return integer.intValue();
    }

    // ------------------------------------------------------------------
    // closed-schema key checks — positions come from SchemaSource
    // ------------------------------------------------------------------

    /** Rejects every key outside one fixed section's list, naming the line. */
    static void checkKeys(Map<String, Object> section, SchemaSource source, String file,
                          String sectionName, Set<String> allowed, String spec) {
        for (String key : section.keySet()) {
            if (!allowed.contains(key)) {
                throw unknownKey(file, source, sectionName, key, allowed, spec);
            }
        }
    }

    private static ProjectException unknownKey(String file, SchemaSource source, String sectionName,
                                               String key, Set<String> allowed, String spec) {
        StringBuilder message = new StringBuilder(at(file, source.key(sectionName, key)));
        message.append('[').append(sectionName).append("]").append('.').append(key)
                .append(" is not a key — allowed: ")
                .append(String.join(", ", allowed.stream().sorted().toList()));
        String guess = nearest(key, allowed);
        if (guess != null) {
            message.append("; did you mean '").append(guess).append("'?");
        }
        message.append(" (").append(spec).append(')');
        return new ProjectException(message.toString());
    }

    /**
     * {@code file:line:column: } — the prefix every schema error carries. A key
     * the scan could not place falls back to the file name alone, so the
     * message never loses the rule it is naming.
     */
    static String at(String file, SchemaSource.Site site) {
        return site == null ? file + ": "
                : file + ":" + site.line() + ":" + site.column() + ": ";
    }

    /** The allowed key closest to a typo, when it is close enough to suggest. */
    private static String nearest(String key, Set<String> candidates) {
        String best = null;
        int bestDistance = 3;  // two edits or fewer is a typo, not a different name
        for (String candidate : candidates) {
            int distance = editDistance(key, candidate);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = candidate;
            }
        }
        return best;
    }

    private static int editDistance(String left, String right) {
        int[] previous = new int[right.length() + 1];
        int[] current = new int[right.length() + 1];
        for (int j = 0; j <= right.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= left.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= right.length(); j++) {
                int substitution = left.charAt(i - 1) == right.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1),
                        previous[j - 1] + substitution);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[right.length()];
    }
}
