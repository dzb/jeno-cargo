package com.jujin.jeno.project;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for jeno.toml's closed schema (SPEC.md §2): every accepted
 * shape parses into typed requirements, and every rejected shape fails with
 * the rule named.
 */
class ProjectReaderTest {

    @Test
    void parsesEverySectionWithDefaults() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [java]
            version = 21

            [deps]
            "com.example:lib-a" = "1.0.0"

            [scripts]
            dev = "jeno run app.Main"
            """);

        assertEquals("demo", project.name());
        assertEquals("0.1.0", project.version());
        assertEquals(21, project.javaVersion());
        assertEquals(2, project.maxDepth(), "the depth budget defaults to 2");
        assertEquals(1, project.requirements().size());
        assertEquals("dev", project.scripts().keySet().iterator().next());
        assertEquals(Map.of(), project.overrides());
    }

    @Test
    void depsApiMarksExistingDeclarationsWithoutDuplicatingThem() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            "com.example:lib-b" = "2.0.0"

            [deps-api]
            "com.example:lib-a" = "1.0.0"
            """);

        assertEquals(java.util.Set.of("com.example:lib-a"), project.apiRequirements());
        assertEquals(2, project.requirements().size(),
                "[deps-api] marks a declaration; it does not create a second graph node");
    }

    @Test
    void depsApiRequiresDepsFirstAndAnExactExistingMarker() {
        ProjectException order = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps-api]
                "com.example:lib-a" = "1.0.0"

                [deps]
                "com.example:lib-a" = "1.0.0"
                """));
        assertTrue(order.getMessage().contains("[deps] must be declared before [deps-api]"),
                order.getMessage());

        ProjectException missing = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "com.example:lib-a" = "1.0.0"

                [deps-api]
                "com.example:lib-b" = "2.0.0"
                """));
        assertTrue(missing.getMessage().contains("must first be declared in [deps]"),
                missing.getMessage());

        ProjectException mismatch = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "com.example:lib-a" = "1.0.0"

                [deps-api]
                "com.example:lib-a" = "1.1.0"
                """));
        assertTrue(mismatch.getMessage().contains("must repeat the [deps] declaration exactly"),
                mismatch.getMessage());
    }

    @Test
    void theOldDevDepsHeaderGetsAnActionableRenameError() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [dev-deps]
                "com.example:test-kit" = "1.0.0"
                """));

        assertTrue(error.getMessage().contains("[dev-deps] was renamed to [deps-dev]"),
                error.getMessage());
        assertTrue(error.getMessage().contains("jeno.toml:5:1"),
                "the old header's position is reported: " + error.getMessage());
    }

    @Test
    void rejectsUnknownSectionsAndNonTables() {
        ProjectException unknown = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [dep]
                "com.example:lib-a" = "1.0.0"
                """));
        assertTrue(unknown.getMessage().contains("unknown section [dep]"),
                "a misspelled section must be named, got: " + unknown.getMessage());
        assertTrue(unknown.getMessage().contains("jeno.toml:5:1"),
                "the section's line and column are named, got: " + unknown.getMessage());

        ProjectException notATable = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                project = "demo"
                """));
        assertTrue(notATable.getMessage().contains("must be a table"),
                "got: " + notATable.getMessage());
    }

    @Test
    void anUnknownKeyFailsWithItsLineColumnAndTheNearestKey() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"
                mian = "com.example.Main"
                """));

        assertTrue(error.getMessage().contains("jeno.toml:4:1"),
                "the key's line and column are named, got: " + error.getMessage());
        assertTrue(error.getMessage().contains("[project].mian is not a key"),
                "the key and its section are named, got: " + error.getMessage());
        assertTrue(error.getMessage().contains("did you mean 'main'?"),
                "a typo gets the key it meant, got: " + error.getMessage());
        assertTrue(error.getMessage().contains("allowed: "),
                "and the keys that are legal there, got: " + error.getMessage());
    }

    @Test
    void aCentralVersionMustBeConcreteWithoutWhitespace() {
        ProjectException whitespace = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "com.example:lib" = "1.0 beta"
                """));
        assertTrue(whitespace.getMessage().contains("must not contain whitespace"),
                whitespace.getMessage());

        ProjectException keyControl = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "bad\\nkey" = "https://cdn.example.com/a.jar"
                """));
        assertTrue(keyControl.getMessage().contains("whitespace/control"),
                keyControl.getMessage());

        ProjectException range = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "com.example:lib" = "[1.0,2.0)"
                """));
        assertTrue(range.getMessage().contains("version ranges are not supported"),
                range.getMessage());
    }

    @Test
    void aMainClassMustBeAJavaClassNameNotScriptText() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"
                main = "demo.Main; rm -rf /"
                """));
        assertTrue(error.getMessage().contains("Java class name"), error.getMessage());
    }

    @Test
    void aBareJarUrlCannotEmbedCredentials() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "vendored" = "https://user:secret@cdn.example.com/lib-1.0.jar"
                """));
        assertTrue(error.getMessage().contains("credentials"), error.getMessage());
    }

    @Test
    void overridesRejectPathSeparatorsAndControlCharacters() {
        ProjectException slash = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [overrides]
                "com.example:lib" = "../1.0.0"
                """));
        assertTrue(slash.getMessage().contains("path separators"), slash.getMessage());

        ProjectException control = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [overrides]
                "com.example:lib" = "1.0.0\\u0001"
                """));
        assertTrue(control.getMessage().contains("control characters"), control.getMessage());
    }

    @Test
    void pathTraversalInCoordinatesVersionsAndProjectVersionIsRejected() {
        ProjectException coordinate = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "com.example:../../escape" = "1.0.0"
                """));
        assertTrue(coordinate.getMessage().contains("group:artifact"), coordinate.getMessage());

        ProjectException depVersion = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "com.example:lib" = "1.0/../../escape"
                """));
        assertTrue(depVersion.getMessage().contains("path separators"),
                depVersion.getMessage());

        ProjectException projectVersion = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "../escape"
                """));
        assertTrue(projectVersion.getMessage().contains("path separators"),
                projectVersion.getMessage());
    }

    @Test
    void anAbsoluteNativeSourceIsSelfContainedAndUsesNoAlias() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "freeway-commons" = "https://dzb.github.io/freeway/@2.0.2"
            "freeway-db" = "http://192.168.1.39:8080/repo/@2.0.2-rc1"
            """);

        Requirement commons = project.requirements().get(0);
        assertEquals(Species.NAMED, commons.species());
        assertNull(commons.repository(), "an absolute source has no consumer-local alias");
        assertEquals("jeno:https://dzb.github.io/freeway/", commons.repositoryUrl());
        assertEquals("2.0.2", commons.version());

        Requirement db = project.requirements().get(1);
        assertEquals("jeno:http://192.168.1.39:8080/repo/", db.repositoryUrl());
        assertEquals("2.0.2-rc1", db.version());
    }

    @Test
    void aRepositoryNamedMavenStillAcceptsANormalNamedValue() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.maven]
            type = "maven"
            url = "https://nexus.example/repository/"

            [deps]
            "com.example:lib" = "maven:1.0.0"
            """);

        var requirement = project.requirements().getFirst();
        assertEquals(Species.CENTRAL, requirement.species());
        assertEquals("maven", requirement.repository());
        assertNull(requirement.repositoryUrl());
    }

    @Test
    void anAbsoluteMavenSourceCarriesTheRepositoryAsAFact() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:private-lib" = "maven:https://nexus.example/repo/@1.2.3"
            """);

        var requirement = project.requirements().getFirst();
        assertEquals(Species.CENTRAL, requirement.species());
        assertEquals("com.example", requirement.group());
        assertEquals("private-lib", requirement.artifactId());
        assertEquals("1.2.3", requirement.version());
        assertNull(requirement.repository());
        assertEquals("maven:https://nexus.example/repo/", requirement.repositoryUrl());
    }

    @Test
    void groupedNativeDependencyUsesGroupNamespace() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.v]
            type = "jeno"
            url = "https://repo.example/"

            [deps]
            "jujin8/freeway-commons" = "v:2.0.2"
            """);

        Requirement requirement = project.requirements().getFirst();
        assertEquals(Species.NAMED, requirement.species());
        assertEquals("jujin8/freeway-commons", requirement.id());
        assertEquals("v", requirement.repository());
        assertEquals("2.0.2", requirement.version());
    }

    @Test
    void absoluteNativeSourceErrorsNameTheBadPart() {
        ProjectException version = assertThrows(ProjectException.class,
                () -> ProjectReader.parse("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [deps]
                    "freeway-commons" = "https://dzb.github.io/freeway/@latest"
                    """));
        assertTrue(version.getMessage().contains("version must be semver"),
                version.getMessage());

        ProjectException publicHttp = assertThrows(ProjectException.class,
                () -> ProjectReader.parse("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [deps]
                    "freeway-commons" = "http://8.8.8.8/freeway/@1.0.0"
                    """));
        assertTrue(publicHttp.getMessage().contains("private-network")
                        || publicHttp.getMessage().contains("private network"),
                publicHttp.getMessage());
    }

    @Test
    void aValueCanNameItsRepository() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.corp]
            type = "maven"
            url = "https://nexus.corp.internal/repository/maven/"

            [deps]
            "com.corp:lib" = "corp:2.1.0"
            "com.example:plain" = "1.2.3"
            """);

        Requirement named = project.requirements().get(0);
        assertEquals(Species.CENTRAL, named.species());
        assertEquals("corp", named.repository());
        assertEquals("2.1.0", named.version());
        assertEquals("com.corp:lib", named.id());

        assertEquals(null, project.requirements().get(1).repository(),
                "a bare version is still Central");
    }

    @Test
    void theSpeciesPrefixesAreReservedRepositoryNames() {
        ProjectException gh = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [repos.gh]
                type = "maven"
                url = "https://mirror.example.com/gh/"

                [deps]
                "com.example:lib" = "1.0.0"
                """));
        assertTrue(gh.getMessage().contains("[repos.gh] is reserved for the gh: prefix"),
                gh.getMessage());
        assertTrue(gh.getMessage().contains("jeno.toml:5:1"),
                "the position is named like every other schema error: " + gh.getMessage());

    }

    @Test
    void giteeIsStillReservedSoItsPrefixKeepsItsMigrationError() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [repos.gitee]
                type = "maven"
                url = "https://mirror.example.com/gitee/"
                """));
        assertTrue(error.getMessage().contains("[repos.gitee] is reserved"),
                error.getMessage());
    }

    @Test
    void theRemovedGiteeSpeciesExplainsItsTwoReplacements() {
        ProjectException gitee = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                other = "gitee:acme/other@1.2.3-rc1"
                """));

        String message = gitee.getMessage();
        assertTrue(message.contains("gitee: species was removed"), message);
        assertTrue(message.contains("releases/download"), "names the release jar URL: " + message);
        assertTrue(message.contains("[repos]"), "and the published-host route: " + message);
    }

    @Test
    void aDeclaredRepositoryWinsOnlyWhenNoSpeciesPrefixMatches() {
        // corp: has no species meaning, so the declared repository is what it is
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.corp]
            type = "maven"
            url = "https://nexus.corp.internal/repository/maven/"

            [deps]
            "com.corp:lib" = "corp:2.0.0"
            "mylib" = "gh:acme/mylib@v1.0.0"
            """);

        assertEquals("corp", project.requirements().get(0).repository());
        assertEquals(Species.GH, project.requirements().get(1).species(),
                "a gh: value stays the gh: species even with a corp repo declared");
    }

    @Test
    void aJenoRepositoryHoldsNativeReleasesByName() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.mine]
            url = "https://repo.example/"

            [deps]
            "widget" = "mine:1.2.3"
            "gadget" = "mine:0.9.0"
            """);

        Requirement widget = project.requirements().get(0);
        assertEquals(Species.NAMED, widget.species());
        assertEquals("mine", widget.repository());
        assertEquals("1.2.3", widget.version());
        assertEquals("widget", widget.id());

        Requirement gadget = project.requirements().get(1);
        assertEquals(Species.NAMED, gadget.species());
        assertEquals("gadget", gadget.id(), "the value form is addressed by name too");
    }

    @Test
    void aJenoRepositoryDependencyCannotUseMavenGroupSyntax() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [repos.mine]
                url = "https://repo.example/"

                [deps]
                "com.corp:lib" = "mine:1.0.0"
                """));
        assertTrue(error.getMessage().contains("group/name"), error.getMessage());
    }

    @Test
    void aJenoRepositoryIsEitherNetworkOrLocal() {
        // A local directory with no type is the default jeno layout.
        JenoProject local = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.mine]
            url = "/tmp/repo"
            """);
        assertEquals(Repository.Layout.JENO, local.repos().get("mine").layout());
        assertEquals(Repository.Transport.LOCAL, local.repos().get("mine").transport());

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.mine]
            url = "http://repo.example/"
            """, "private network");
    }

    @Test
    void aValueNamingAnUndeclaredRepositoryIsAnErrorListingTheDeclaredOnes() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [repos.corp]
                type = "maven"
                url = "https://nexus.corp.internal/repository/maven/"

                [deps]
                "com.other:lib" = "other:1.0.0"
                """));

        assertTrue(error.getMessage().contains("'other'"), error.getMessage());
        assertTrue(error.getMessage().contains("declared: corp"),
                "the message lists what is declared: " + error.getMessage());
    }

    @Test
    void repositoryGroupTablesAreRemoved() {
        ProjectException error = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [repos.corp]
                type = "maven"
                url = "https://nexus.corp.internal/repository/maven/"

                [deps.corp]
                "com.corp:lib" = "2.1.0"
                """));

        assertTrue(error.getMessage().contains(
                        "repository-group dependency tables were removed"),
                error.getMessage());
        assertTrue(error.getMessage().contains("repo:version"), error.getMessage());
    }

    @Test
    void quotedKeysAndSectionsStillCarryTheirPosition() {
        // both are legal TOML; the scanner must not read the '=' or ']' inside
        // the quotes as the separator and lose the coordinates
        ProjectException quotedKey = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"
                "mi=an" = 1
                """));
        assertTrue(quotedKey.getMessage().contains("jeno.toml:4:1"),
                "got: " + quotedKey.getMessage());
        assertTrue(quotedKey.getMessage().contains("[project].mi=an is not a key"),
                "the key is reported as it was written, got: " + quotedKey.getMessage());

        ProjectException quotedSection = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                ["dep"]
                "com.example:lib-a" = "1.0.0"
                """));
        assertTrue(quotedSection.getMessage().contains("jeno.toml:5:1"),
                "got: " + quotedSection.getMessage());
        assertTrue(quotedSection.getMessage().contains("unknown section [dep]"),
                "got: " + quotedSection.getMessage());
    }

    @Test
    void metadataHomepagesAndIdentityFactsAreValidated() {
        ProjectException homepage = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"
                homepage = "https://user:secret@example.com/demo"
                """));
        assertTrue(homepage.getMessage().contains("https URL"), homepage.getMessage());

        ProjectException bare = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"
                homepage = "https://"
                """));
        assertTrue(bare.getMessage().contains("https URL"), bare.getMessage());

        ProjectException control = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"
                summary = "bad\\u0001text"
                """));
        assertTrue(control.getMessage().contains("control characters"),
                control.getMessage());

        ProjectException script = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [scripts]
                "bad\\u0001name" = "echo hi"
                """));
        assertTrue(script.getMessage().contains("control characters"), script.getMessage());
    }

    @Test
    void everyDocumentedKeyIsAccepted() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            group = "com.example"
            version = "0.1.0"
            main = "com.example.Main"
            summary = "a demo"
            homepage = "https://example.com/demo"
            license = "Apache-2.0"

            [java]
            version = 21

            [limits]
            max-depth = 3

            [build]
            parameters = ["-parameters"]
            processors = ["com.example:proc:1.0.0"]

            [test]
            include = ["*Test"]
            exclude = ["*Slow*"]
            jvmArgs = ["-Xmx512m", "-Ddemo.flag=1"]
            includeTags = ["unit"]
            excludeTags = ["network"]

            [test.env]
            JJ_HOME = "target/test-home"

            [toolchain]
            jars = ["com.example:test-kit"]
            """);

        assertEquals("com.example.Main", project.main());
        assertEquals("https://example.com/demo", project.homepage());
        assertEquals(3, project.maxDepth());
        assertEquals(List.of("-parameters"), project.buildParameters());
        assertEquals(1, project.processorRequirements().size(),
                "the processor coordinate resolves as its own closure");
        assertEquals(List.of("*Test"), project.testInclude());
        assertEquals(List.of("*Slow*"), project.testExclude());
        assertEquals(List.of("-Xmx512m", "-Ddemo.flag=1"), project.testJvmArgs());
        assertEquals(Map.of("JJ_HOME", "target/test-home"), project.testEnv());
        assertEquals(List.of("unit"), project.testIncludeTags());
        assertEquals(List.of("network"), project.testExcludeTags());
        assertEquals(List.of("com.example:test-kit"), project.toolchain());
    }

    @Test
    void theTestSectionIsTypedAndClosed() {
        ProjectException wrongType = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [test]
                include = "x"
                """));
        assertTrue(wrongType.getMessage().contains("jeno.toml:6:1"),
                "the wrong-typed key names its line and column, got: "
                        + wrongType.getMessage());
        assertTrue(wrongType.getMessage().contains("[test].include must be a string array"),
                "got: " + wrongType.getMessage());

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            bogus = 1
            """, "[test].bogus is not a key");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            jvmArgs = "-Xmx512m"
            """, "[test].jvmArgs must be a string array");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            env = ["A=1"]
            """, "[test].env must be a table");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [test.env]
            COUNT = 1
            """, "[test].env.COUNT must be a string");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            includeTags = [""]
            """, "[test].includeTags entries must be non-blank strings");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 2
            bogus = 1
            """, "[limits].bogus is not a key");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [java]
            version = 21
            bogus = 1
            """, "[java].bogus is not a key");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [build]
            parameters = ["-parameters"]
            bogus = 1
            """, "[build].bogus is not a key");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [toolchain]
            bogus = 1
            """, "[toolchain].bogus is not a key");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [toolchain]
            jars = ["com.example:test-kit", "com.example:test-kit"]
            """, "[toolchain].jars lists 'com.example:test-kit' twice");
    }

    @Test
    void anEmptySectionFallsBackToItsDefault() {
        // SPEC.md §2.1: max-depth defaults to 2 and [java].version is optional —
        // an emptied section must not force a value.
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]

            [java]
            """);

        assertEquals(2, project.maxDepth(), "an empty [limits] means the default budget");
        assertNull(project.javaVersion(), "an empty [java] means no target");
    }

    @Test
    void classifiesValueShapesIntoSpecies() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.corp]
            type = "maven"
            url = "https://nexus.corp.internal/repository/maven/"

            [deps]
            "com.example:lib-a" = "1.0.0"
            mylib = "gh:acme/mylib@v1.2.0"
            other = "gh:acme/other@1.2.3-rc1"
            vendored = "https://cdn.example.com/vendored-0.9.jar"
            "com.corp:internal" = "corp:2.1.0"
            """);

        assertEquals(5, project.requirements().size());
        Requirement central = project.requirements().get(0);
        assertEquals(Species.CENTRAL, central.species());
        assertEquals("com.example", central.group());
        assertEquals("lib-a", central.artifactId());
        assertEquals("1.0.0", central.version());

        Requirement gh = project.requirements().get(1);
        assertEquals(Species.GH, gh.species());
        assertEquals("acme", gh.owner());
        assertEquals("mylib", gh.repo());
        assertEquals("v1.2.0", gh.tag());
        assertEquals("1.2.0", gh.version(), "the version drops the tag's v");

        Requirement ghPrerelease = project.requirements().get(2);
        assertEquals(Species.GH, ghPrerelease.species());
        assertEquals("1.2.3-rc1", ghPrerelease.version(), "a prerelease tag keeps its suffix");

        Requirement url = project.requirements().get(3);
        assertEquals(Species.URL, url.species());

        Requirement corp = project.requirements().stream()
                .filter(r -> r.repository() != null)
                .findFirst()
                .orElseThrow();
        assertEquals("corp", corp.repository(), "the value carries its repository");
        assertEquals("2.1.0", corp.version());
    }

    @Test
    void rejectsCentralVersionShapes() {
        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "[1.0,2.0)"
            """, "version ranges are not supported");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0-SNAPSHOT"
            """, "snapshot versions are not supported");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "${jackson.version}"
            """, "versions are literal");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = 1
            """, "must be a quoted string");
    }

    @Test
    void aCentralDependencyKeyMustBeGroupArtifact() {
        ProjectException ex = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "just-a-name" = "1.0.0"
                """));
        assertTrue(ex.getMessage().contains("group:artifact"), "got: " + ex.getMessage());
    }

    @Test
    void classifierKeysCarryClassifierIntoCentralAndRepositoryRequirements() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.corp]
            type = "maven"
            url = "https://nexus.example/repository/"

            [deps]
            "com.example:lib:tests" = "1.2.3"
            "com.corp:kit:linux-x86_64" = "corp:2.0.0"
            "com.example:abs:tests" = "maven:https://nexus.example/repo/@3.0.0"

            [deps-dev]
            "com.example:test-tools:tests" = "4.0.0"
            """);

        Requirement central = project.requirements().get(0);
        assertEquals("com.example:lib:tests", central.id());
        assertEquals("com.example", central.group());
        assertEquals("lib", central.artifactId());
        assertEquals("tests", central.classifier());
        assertEquals("1.2.3", central.version());

        Requirement repository = project.requirements().get(1);
        assertEquals("com.corp:kit:linux-x86_64", repository.id());
        assertEquals("corp", repository.repository());
        assertEquals("linux-x86_64", repository.classifier());

        Requirement absolute = project.requirements().get(2);
        assertEquals("com.example:abs:tests", absolute.id());
        assertEquals("tests", absolute.classifier());
        assertEquals("maven:https://nexus.example/repo/", absolute.repositoryUrl());

        Requirement dev = project.devRequirements().getFirst();
        assertEquals("com.example:test-tools:tests", dev.id());
        assertEquals("tests", dev.classifier());
    }

    @Test
    void malformedClassifierKeysAreRejected() {
        for (String key : List.of("com.example:lib:", "com.example:lib:tests:extra",
                "com.example:lib:tests/x", "com.example:")) {
            ProjectException error = assertThrows(ProjectException.class,
                    () -> ProjectReader.parse("""
                        [project]
                        name = "demo"
                        version = "0.1.0"

                        [deps]
                        "%s" = "1.0.0"
                        """.formatted(key)), key);
            assertTrue(error.getMessage().contains("group:artifact"),
                    key + " -> " + error.getMessage());
        }
    }

    @Test
    void rejectsMalformedNativeShorthands() {
        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            mylib = "gh:acme/mylib@latest"
            """, "optional v plus semver");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            mylib = "gh:acme/mylib"
            """, "must be in the form");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            vendored = "https://cdn.example.com/vendored-0.9.tgz"
            """, "must end in .jar");
    }

    @Test
    void aValueNamingAnUndeclaredRepositoryIsStillAnError() {
        ProjectException ex = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                "com.corp:internal" = "corp:2.1.0"
                """));
        assertTrue(ex.getMessage().contains("not declared in [repos]"), "got: " + ex.getMessage());
    }

    @Test
    void overridesRejectUrlDependenciesAndNonStrings() {
        ProjectException url = assertThrows(ProjectException.class,
            () -> ProjectReader.parse("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                vendored = "https://cdn.example.com/vendored-0.9.jar"

                [overrides]
                vendored = "1.0.0"
                """));
        assertTrue(url.getMessage().contains("no version to override"), "got: " + url.getMessage());
    }

    @Test
    void overridesMustBeConcreteLiteralVersions() {
        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [overrides]
            "com.example:lib" = "[1.0,2.0)"
            """, "version ranges are not supported");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [overrides]
            "com.example:lib" = "${lib.version}"
            """, "versions are literal");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [overrides]
            "com.example:lib" = "1.0.0-SNAPSHOT"
            """, "snapshot versions are not supported");
    }

    @Test
    void processorCoordinatesMustHaveExactlyThreeSegments() {
        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [build]
            processors = ["com.example:proc:1.0.0:extra"]
            """, "must be group:artifact:version");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [build]
            processors = ["com.example:proc:"]
            """, "must be group:artifact:version");
    }

    @Test
    void theDepthBudgetIsBoundedOneTo255() {
        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 0
            """, "between 1 and 255");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 256
            """, "between 1 and 255");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = "two"
            """, "must be an integer");
    }

    @Test
    void projectNameFollowsTheArtifactRules() {
        assertRejects("""
            [project]
            name = "Demo"
            version = "0.1.0"
            """, "must match [a-z][a-z0-9-]*");

        assertRejects("""
            [project]
            version = "0.1.0"
            """, "[project].name must be a non-blank string");
    }

    @Test
    void exclusionsAndReplacementsAreParsedAndFlattened() {
        var project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.corp]
            type = "maven"
            url = "https://nexus.example/"

            [deps]
            "com.alipay.sdk:alipay-sdk-java" = "4.40.1067.ALL"

            [exclusions]
            "com.alipay.sdk:alipay-sdk-java" = ["dom4j:dom4j", "org.bouncycastle:bcprov-jdk15on"]

            [replacements]
            "dom4j:dom4j" = "org.dom4j:dom4j:2.2.0"
            "org.bouncycastle:bcprov-jdk15on" = "corp:org.bouncycastle:bcprov-jdk18on:1.87"
            "chain:one" = "chain:two:1.0.0"
            "chain:two" = "chain:three:2.0.0"
            """);

        var exclusions = project.exclusionsFor("com.alipay.sdk:alipay-sdk-java");
        assertEquals(2, exclusions.size());
        assertEquals("dom4j:dom4j", exclusions.get(0).key());
        assertTrue(exclusions.get(0).matches("dom4j", "dom4j"));
        assertFalse(exclusions.get(0).matches("dom4j", "other"));
        assertTrue(exclusions.get(1).matches("org.bouncycastle", "bcprov-jdk15on"));
        assertTrue(new DependencyExclusion("*", "heavy").matches("any.group", "heavy"));
        assertFalse(new DependencyExclusion("*", "heavy").matches("any.group", "other"));
        assertTrue(new DependencyExclusion("org.example", "*").matches("org.example", "anything"));

        var central = project.replacementFor("dom4j:dom4j");
        assertEquals("org.dom4j:dom4j", central.id());
        assertEquals("2.2.0", central.version());
        assertEquals(null, central.repository(), "no prefix means Central");

        var named = project.replacementFor("org.bouncycastle:bcprov-jdk15on");
        assertEquals("org.bouncycastle:bcprov-jdk18on", named.id());
        assertEquals("1.87", named.version());
        assertEquals("corp", named.repository());

        var chain = project.replacementFor("chain:one");
        assertEquals("chain:three", chain.id(),
                "a chain is flattened to its final coordinate");
        assertEquals("2.0.0", chain.version());
        assertEquals("chain:three", project.replacementFor("chain:two").id());
    }

    @Test
    void exclusionsMustNameADeclaredDependencyAndValidPatterns() {
        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib" = "1.0.0"

            [exclusions]
            "com.example:ghost" = ["org.example:heavy"]
            """, "must name a dependency declared");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib" = "1.0.0"

            [exclusions]
            "com.example:lib" = ["org.example:heavy:extra"]
            """, "must be group:artifact");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib" = "1.0.0"

            [exclusions]
            "com.example:lib" = "org.example:heavy"
            """, "must be a string array");
    }

    @Test
    void replacementsValidateTheirTargetsAndAgreements() {
        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [replacements]
            "dom4j:dom4j" = "org.dom4j:dom4j"
            """, "must be group:artifact:version");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [replacements]
            "dom4j:dom4j" = "dom4j:dom4j:2.2.0"
            """, "use [overrides]");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [replacements]
            "a:a" = "b:b:1.0.0"
            "b:b" = "a:a:2.0.0"
            """, "cycle");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:old" = "1.0.0"

            [overrides]
            "com.example:old" = "1.0.0"

            [replacements]
            "com.example:old" = "com.example:new:2.0.0"
            """, "pin the replacement coordinate instead");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [replacements]
            "com.example:old" = "com.example:new:2.0.0"

            [overrides]
            "com.example:new" = "1.0.0"
            """, "make them the same");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:new" = "1.0.0"

            [replacements]
            "com.example:old" = "com.example:new:2.0.0"
            """, "make them the same");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.vendor]
            type = "jeno"
            url = "../vendor"

            [replacements]
            "com.example:old" = "vendor:com.example:new:2.0.0"
            """, "must use type = \"maven\"");
    }

    @Test
    void rerunFailingDefaultsToZeroAndIsBounded() {
        var defaults = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"
            """);
        assertEquals(0, defaults.testRerunFailing());

        var configured = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            rerunFailing = 2
            """);
        assertEquals(2, configured.testRerunFailing());

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            rerunFailing = 11
            """, "between 0 and 10");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            rerunFailing = -1
            """, "between 0 and 10");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [test]
            rerunFailing = "two"
            """, "must be an integer");
    }

    @Test
    void buildResourcesAreParsedAndValidated() {
        var project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [build.resources]
            frontend = "frontend/dist"
            "static/admin" = "admin/dist"
            """);
        assertEquals(java.util.List.of("frontend", "static/admin"),
                java.util.List.copyOf(project.buildResources().keySet()),
                "declaration order is preserved");
        assertEquals("frontend/dist", project.buildResources().get("frontend"));

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [build.resources]
            "../escape" = "dist"
            """, "must be a relative path");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [build.resources]
            frontend = ""
            """, "must be a non-blank source directory");

        assertRejects("""
            [project]
            name = "demo"
            version = "0.1.0"

            [build]
            resources = "frontend"
            """, "[build.resources] must be a table");
    }

    private static void assertRejects(String toml, String expectedMessagePart) {
        ProjectException ex = assertThrows(ProjectException.class, () -> ProjectReader.parse(toml));
        assertTrue(ex.getMessage().contains(expectedMessagePart),
                "expected '" + expectedMessagePart + "', got: " + ex.getMessage());
    }
}
