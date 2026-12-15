package com.jujin.jeno.project;

import com.jujin.freeway.commons.toml.TomlUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a jeno-native release descriptor ({@code {artifact}-{version}.jeno.toml})
 * into {@link Descriptor} under SPEC.md §3's closed schema. The descriptor is
 * facts only: dependencies in the same value shapes as jeno.toml, an optional
 * java requirement, an optional {@code [retract]} table. Everything that is a
 * rule — repositories, limits, overrides, scripts — is rejected here, because
 * the rules live only in the consumer's jeno.toml.
 *
 * <p>Consistency is part of the schema: the descriptor's name and version
 * must equal what the consumer asked for (they also appear in the file name;
 * the URL check happens where the URL is built).
 */
public final class DescriptorReader {

    private DescriptorReader() {}

    /**
     * Parses one descriptor. {@code expectedName} / {@code expectedVersion}
     * are the artifact the consumer is resolving — a descriptor that declares
     * different ones is a mismatched or mislabeled file.
     */
    public static Descriptor parse(String text, String expectedName, String expectedVersion) {
        return parse(text, expectedName, expectedVersion, null);
    }

    /**
     * The full form: {@code siblingSource} is the actual canonical source
     * (for example {@code jeno:https://repo.example/}) the descriptor came
     * from, where a bare name means another artifact in that same repository.
     */
    public static Descriptor parse(String text, String expectedName, String expectedVersion,
                                   String siblingSource) {
        Map<String, Object> root = TomlUtils.parse(text);
        SchemaSource source = SchemaSource.scan(text);
        String expectedGroup = NativeCoordinate.groupOf(expectedName);
        String expectedShortName = NativeCoordinate.nameOf(expectedName);
        String file = expectedShortName + "-" + expectedVersion + ".jeno.toml";

        for (Map.Entry<String, Object> entry : root.entrySet()) {
            if (!(entry.getValue() instanceof Map)) {
                throw new ProjectException("descriptor " + expectedName + ": " + entry.getKey()
                        + " must be a table — every descriptor entry is a [section] (SPEC.md §3)");
            }
            switch (entry.getKey()) {
                case "project", "java", "deps", "deps-api", "retract" -> { }
                default -> throw new ProjectException(
                        ProjectReader.at(file, source.section(entry.getKey()))
                        + "descriptor " + expectedName + ": unknown section [" + entry.getKey()
                        + "] — a descriptor carries facts only (SPEC.md §3)");
            }
        }

        if (root.containsKey("deps-api")) {
            SchemaSource.Site deps = source.section("deps");
            SchemaSource.Site api = source.section("deps-api");
            if (deps == null || api == null || api.line() <= deps.line()) {
                throw new ProjectException(ProjectReader.at(file, api)
                        + "[deps] must be declared before [deps-api] in a descriptor "
                        + "— [deps-api] only marks exported API deps");
            }
        }

        // Fixed sections follow SPEC.md §3.1: an unknown key is a typo. [deps]
        // and [retract] are tables of user-chosen names — values decide.
        Map<String, Object> projectKeys = optionalSection(root, "project");
        if (projectKeys != null) {
            ProjectReader.checkKeys(projectKeys, source, file, "project",
                    java.util.Set.of("name", "group", "version", "summary", "homepage",
                            "license"), "SPEC.md §3.1");
        }
        Map<String, Object> javaKeys = optionalSection(root, "java");
        if (javaKeys != null) {
            ProjectReader.checkKeys(javaKeys, source, file, "java",
                    java.util.Set.of("version"), "SPEC.md §3.1");
        }

        Map<String, Object> projectSection = section(root, "project");
        String name = requireString(projectSection, "project", "name");
        String version = requireString(projectSection, "project", "version");
        if (!name.equals(expectedShortName)) {
            throw new ProjectException("descriptor declares name '" + name + "' but was fetched as '"
                    + expectedName + "' (native name '" + expectedShortName + "')");
        }
        if (!version.equals(expectedVersion)) {
            throw new ProjectException("descriptor declares version '" + version
                    + "' but was fetched as '" + expectedVersion + "'");
        }

        Integer javaVersion = null;
        Map<String, Object> javaSection = optionalSection(root, "java");
        // SPEC.md §3.1: [java].version is optional, same semantics as §2.1 — an
        // empty [java] means "no target", not a missing required key.
        if (javaSection != null && javaSection.containsKey("version")) {
            javaVersion = requireInteger(javaSection, "java", "version");
        }

        // group is the native namespace, not a display-only metadata field.
        String group = optionalString(projectSection, "project", "group");
        if (expectedGroup == null && group != null) {
            throw new ProjectException("descriptor declares group '" + group
                    + "' but was fetched as unscoped '" + expectedShortName + "'");
        }
        if (expectedGroup != null && !expectedGroup.equals(group)) {
            throw new ProjectException("descriptor declares group '" + group
                    + "' but was fetched as '" + expectedGroup + "/" + expectedShortName + "'");
        }
        String summary = optionalString(projectSection, "project", "summary");
        String homepage = optionalString(projectSection, "project", "homepage");
        String license = optionalString(projectSection, "project", "license");
        if (homepage != null && !ProjectReader.isHttpsUrl(homepage)) {
            throw new ProjectException("descriptor [project].homepage must be an https URL, got "
                    + homepage);
        }

        List<Requirement> requirements = List.of();
        Map<String, Object> depsSection = optionalSection(root, "deps");
        if (depsSection != null) {
            requirements = ProjectReader.extractDescriptorDependencies(depsSection, null,
                    "descriptor", siblingSource, expectedGroup);
        }

        Set<String> apiRequirements = Set.of();
        Map<String, Object> apiDepsSection = optionalSection(root, "deps-api");
        if (apiDepsSection != null) {
            apiRequirements = ProjectReader.apiRequirementIds(apiDepsSection, requirements,
                    null, "descriptor", siblingSource, expectedGroup);
        }

        Map<String, String> retract = new LinkedHashMap<>();
        Map<String, Object> retractSection = optionalSection(root, "retract");
        if (retractSection != null) {
            for (Map.Entry<String, Object> entry : retractSection.entrySet()) {
                if (entry.getKey().equals(expectedVersion)) {
                    throw new ProjectException("descriptor " + expectedName
                            + " retracts its own version " + expectedVersion
                            + " — a release never retracts itself (SPEC.md §3.4)");
                }
                if (!com.jujin.jeno.resolve.Versions.isNativeSemver(entry.getKey())) {
                    throw new ProjectException("descriptor [retract] key '" + entry.getKey()
                            + "' must be a jeno-native semver version (SPEC.md §3.4)");
                }
                retract.put(entry.getKey(), requireString(retractSection, "retract", entry.getKey()));
            }
        }

        return new Descriptor(name, group, version, javaVersion, requirements,
                apiRequirements, retract, summary, homepage, license);
    }

    private static String optionalString(Map<String, Object> section, String sectionName, String key) {
        Object value = section.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String string) || string.isBlank()) {
            throw new ProjectException("descriptor [" + sectionName + "]." + key
                    + " must be a non-blank string when present");
        }
        if (string.chars().anyMatch(Character::isISOControl)) {
            throw new ProjectException("descriptor [" + sectionName + "]." + key
                    + " must not contain control characters");
        }
        return string;
    }

    private static Map<String, Object> section(Map<String, Object> root, String name) {
        Object value = root.get(name);
        if (!(value instanceof Map)) {
            throw new ProjectException("descriptor " + name + " section is required");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> section = (Map<String, Object>) value;
        return section;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> optionalSection(Map<String, Object> root, String name) {
        Object value = root.get(name);
        return value == null ? null : (Map<String, Object>) value;
    }

    private static String requireString(Map<String, Object> section, String sectionName, String key) {
        Object value = section.get(key);
        if (!(value instanceof String string) || string.isBlank()) {
            throw new ProjectException("descriptor [" + sectionName + "]." + key
                    + " must be a non-blank string");
        }
        return string;
    }

    private static Integer requireInteger(Map<String, Object> section, String sectionName, String key) {
        Object value = section.get(key);
        if (!(value instanceof Long integer)) {
            throw new ProjectException("descriptor [" + sectionName + "]." + key
                    + " must be an integer");
        }
        if (integer < 1 || integer > 100) {
            throw new ProjectException("descriptor [" + sectionName + "]." + key
                    + " must be between 1 and 100, got " + integer);
        }
        return integer.intValue();
    }
}
