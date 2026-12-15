package com.jujin.jeno.project;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for the jeno-native release descriptor (SPEC.md §3): facts
 * only, name/version consistency enforced, retraction never self-inflicted.
 */
class DescriptorReaderTest {

    private static final String DESCRIPTOR = """
        [project]
        name = "mylib"
        version = "1.2.0"

        [java]
        version = 21

        [deps]
        "com.example:lib-a" = "1.0.0"

        [retract]
        "1.1.0" = "regression in the serializer, use 1.2.0"
        """;

    @Test
    void parsesFactsOnly() {
        Descriptor descriptor = DescriptorReader.parse(DESCRIPTOR, "mylib", "1.2.0");

        assertEquals("mylib", descriptor.name());
        assertEquals("1.2.0", descriptor.version());
        assertEquals(21, descriptor.javaVersion());
        assertEquals(1, descriptor.requirements().size());
        assertEquals("regression in the serializer, use 1.2.0",
                descriptor.retract().get("1.1.0"), "a retraction carries its reason");
    }

    @Test
    void descriptorApiMarkersTravelWithTheRelease() {
        Descriptor descriptor = DescriptorReader.parse("""
            [project]
            name = "mylib"
            version = "1.2.0"

            [deps]
            "org.slf4j:slf4j-api" = "2.0.18"

            [deps-api]
            "org.slf4j:slf4j-api" = "2.0.18"
            """, "mylib", "1.2.0");

        assertEquals(java.util.Set.of("org.slf4j:slf4j-api"),
                descriptor.apiRequirements());
    }

    @Test
    void descriptorDependenciesCanCarryAClassifier() {
        Descriptor descriptor = DescriptorReader.parse("""
            [project]
            name = "mylib"
            version = "1.2.0"

            [deps]
            "com.example:core:tests" = "2.0.0"

            [deps-api]
            "com.example:core:tests" = "2.0.0"
            """, "mylib", "1.2.0");

        Requirement requirement = descriptor.requirements().getFirst();
        assertEquals("com.example:core:tests", requirement.id());
        assertEquals("tests", requirement.classifier());
        assertEquals(java.util.Set.of("com.example:core:tests"),
                descriptor.apiRequirements());
    }

    @Test
    void nameAndVersionMustMatchWhatWasFetched() {
        ProjectException name = assertThrows(ProjectException.class,
            () -> DescriptorReader.parse(DESCRIPTOR, "other", "1.2.0"));
        assertTrue(name.getMessage().contains("declares name 'mylib'"), "got: " + name.getMessage());

        ProjectException version = assertThrows(ProjectException.class,
            () -> DescriptorReader.parse(DESCRIPTOR, "mylib", "1.3.0"));
        assertTrue(version.getMessage().contains("declares version '1.2.0'"),
                "got: " + version.getMessage());
    }

    @Test
    void anEmptyJavaSectionMeansNoTarget() {
        // SPEC.md §3.1: [java].version is optional (same semantics as §2.1)
        Descriptor descriptor = DescriptorReader.parse("""
            [project]
            name = "mylib"
            version = "1.2.0"

            [java]
            """, "mylib", "1.2.0");

        assertNull(descriptor.javaVersion(), "an empty [java] must not demand a version");
    }

    @Test
    void aDescriptorCannotNameARepositoryInAValue() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> DescriptorReader.parse("""
                [project]
                name = "mylib"
                version = "1.2.0"

                [deps]
                "com.corp:lib" = "corp:2.1.0"
                """, "mylib", "1.2.0"));

        assertTrue(error.getMessage().contains("cannot declare repository aliases"),
                error.getMessage());
    }

    @Test
    void descriptorCanCarryAnAbsoluteNativeSourceWithoutARepoTable() {
        Descriptor descriptor = DescriptorReader.parse("""
            [project]
            name = "mylib"
            version = "1.2.0"

            [deps]
            "freeway-db" = "https://dzb.github.io/freeway/@2.0.2"
            """, "mylib", "1.2.0");

        Requirement requirement = descriptor.requirements().get(0);
        assertEquals(Species.NAMED, requirement.species());
        assertEquals("jeno:https://dzb.github.io/freeway/", requirement.repositoryUrl());
        assertEquals("2.0.2", requirement.version());
    }

    @Test
    void descriptorBareNamesInheritTheActualSiblingSource() {
        Descriptor descriptor = DescriptorReader.parse("""
            [project]
            name = "mylib"
            version = "1.2.0"

            [deps]
            "freeway-db" = "2.0.2"
            """, "mylib", "1.2.0", "jeno:https://mirror.example/freeway/");

        Requirement requirement = descriptor.requirements().get(0);
        assertEquals(Species.NAMED, requirement.species());
        assertEquals("jeno:https://mirror.example/freeway/", requirement.repositoryUrl());
    }

    @Test
    void groupedDescriptorInfersSiblingNamespaceAndValidatesGroup() {
        String descriptor = """
            [project]
            name = "freeway-db"
            group = "jujin8"
            version = "2.0.2"

            [deps]
            "freeway-commons" = "2.0.2"
            """;
        Descriptor parsed = DescriptorReader.parse(descriptor,
                "jujin8/freeway-db", "2.0.2", "jeno:https://repo.example/");

        assertEquals("jujin8", parsed.group());
        assertEquals("jujin8/freeway-commons", parsed.requirements().getFirst().id());

        ProjectException mismatch = assertThrows(ProjectException.class,
                () -> DescriptorReader.parse(descriptor,
                        "other/freeway-db", "2.0.2", "jeno:https://repo.example/"));
        assertTrue(mismatch.getMessage().contains("group"), mismatch.getMessage());
    }

    @Test
    void descriptorsRejectUnknownKeysWithTheirPosition() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> DescriptorReader.parse("""
                [project]
                name = "mylib"
                version = "1.2.0"
                sumary = "a library"
                """, "mylib", "1.2.0"));

        assertTrue(error.getMessage().contains("mylib-1.2.0.jeno.toml:4:1"),
                "the file, line and column are named, got: " + error.getMessage());
        assertTrue(error.getMessage().contains("[project].sumary is not a key"),
                "got: " + error.getMessage());
        assertTrue(error.getMessage().contains("did you mean 'summary'?"),
                "got: " + error.getMessage());
    }

    @Test
    void descriptorsRejectRuleSections() {
        assertThrows(ProjectException.class,
            () -> DescriptorReader.parse("""
                [project]
                name = "mylib"
                version = "1.2.0"

                [limits]
                max-depth = 5
                """, "mylib", "1.2.0"));

        assertThrows(ProjectException.class,
            () -> DescriptorReader.parse("""
                [project]
                name = "mylib"
                version = "1.2.0"

                [repos.corp]
                type = "maven"
                url = "https://nexus.corp.internal/repository/maven/"

                [deps.corp]
                "com.corp:internal" = "2.1.0"
                """, "mylib", "1.2.0"));
    }

    @Test
    void aReleaseNeverRetractsItself() {
        ProjectException ex = assertThrows(ProjectException.class,
            () -> DescriptorReader.parse("""
                [project]
                name = "mylib"
                version = "1.2.0"

                [retract]
                "1.2.0" = "oops"
                """, "mylib", "1.2.0"));
        assertTrue(ex.getMessage().contains("never retracts itself"), "got: " + ex.getMessage());
    }

    @Test
    void descriptorJavaVersionAndRetractKeysMustBeInRange() {
        ProjectException java = assertThrows(ProjectException.class,
            () -> DescriptorReader.parse("""
                [project]
                name = "mylib"
                version = "1.2.0"

                [java]
                version = 0
                """, "mylib", "1.2.0"));
        assertTrue(java.getMessage().contains("between 1 and 100"), java.getMessage());

        ProjectException retract = assertThrows(ProjectException.class,
            () -> DescriptorReader.parse("""
                [project]
                name = "mylib"
                version = "1.2.0"

                [retract]
                "latest" = "not a version"
                """, "mylib", "1.2.0"));
        assertTrue(retract.getMessage().contains("semver"), retract.getMessage());
    }

    @Test
    void unknownSectionsAndBadValuesAreNamed() {
        ProjectException unknown = assertThrows(ProjectException.class,
            () -> DescriptorReader.parse("""
                [project]
                name = "mylib"
                version = "1.2.0"

                [scripts]
                dev = "jeno run"
                """, "mylib", "1.2.0"));
        assertTrue(unknown.getMessage().contains("unknown section [scripts]"),
                "got: " + unknown.getMessage());

        ProjectException type = assertThrows(ProjectException.class,
            () -> DescriptorReader.parse("""
                [project]
                name = "mylib"
                version = 12
                """, "mylib", "1.2.0"));
        assertTrue(type.getMessage().contains("must be a non-blank string"),
                "got: " + type.getMessage());
    }
}
