package com.jujin.jeno.cli;

import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.resolve.Scope;
import com.jujin.jeno.store.LockedArtifact;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class LockedDeclarationsTest {

    private static LockedArtifact row(String id, String version, String source,
                                      Scope scope, boolean api, boolean processor) {
        return new LockedArtifact(id, version, source,
                "https://repo.example/" + id.replace(':', '/') + "/" + version + ".jar",
                "a".repeat(64), "b".repeat(64), 1, scope, api, processor);
    }

    @Test
    void aHigherLockedVersionInTheSameMajorSatisfiesTheDeclaration() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib" = "1.0.0"
            """);
        LockedArtifact locked = row("com.example:lib", "1.1.0", "central",
                Scope.MAIN, false, false);

        assertTrue(LockedDeclarations.differences(project, List.of(locked)).isEmpty(),
                "same-major MVS selection is a valid lock, not drift");
    }

    @Test
    void aChangedManifestVersionOrMajorIsNamed() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib" = "1.1.0"
            """);
        LockedArtifact lower = row("com.example:lib", "1.0.0", "central",
                Scope.MAIN, false, false);

        List<String> lowerDiff = LockedDeclarations.differences(project, List.of(lower));
        assertTrue(lowerDiff.stream().anyMatch(line -> line.contains("jeno.toml 1.1.0")
                && line.contains("jeno.lock 1.0.0")), lowerDiff.toString());

        JenoProject major = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib" = "1.5.0"
            """);
        LockedArtifact nextMajor = row("com.example:lib", "2.0.0", "central",
                Scope.MAIN, false, false);
        List<String> majorDiff = LockedDeclarations.differences(major, List.of(nextMajor));
        assertTrue(majorDiff.stream().anyMatch(line -> line.contains("jeno.lock 2.0.0")),
                majorDiff.toString());
    }

    @Test
    void sourceScopeApiAndProcessorDriftAreAllReported() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib" = "1.0.0"

            [deps-api]
            "com.example:lib" = "1.0.0"

            [deps-dev]
            "com.example:test-kit" = "1.0.0"

            [build]
            processors = ["com.example:proc:1.0.0"]
            """);
        List<LockedArtifact> locked = List.of(
                row("com.example:lib", "1.0.0", "https://other.example/",
                        Scope.DEV, false, false),
                row("com.example:test-kit", "1.0.0", "central",
                        Scope.PROCESSOR, false, true),
                row("com.example:proc", "1.0.0", "central",
                        Scope.MAIN, false, false));

        String all = String.join("\n", LockedDeclarations.differences(project, locked));

        assertTrue(all.contains("source"), all);
        assertTrue(all.contains("[deps] is MAIN but the lock row is dev"), all);
        assertTrue(all.contains("[deps-api] marker is true"), all);
        assertTrue(all.contains("[deps-dev] expects dev scope"), all);
        assertTrue(all.contains("has no processor closure"), all);
    }

    @Test
    void aNativePrereleaseDoesNotSatisfyItsStableRequirement() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            widget = "gh:acme/widget@v1.2.3"
            """);
        LockedArtifact prerelease = row("widget", "1.2.3-1", "gh:acme/widget",
                Scope.MAIN, false, false);

        List<String> differences = LockedDeclarations.differences(
                project, List.of(prerelease));
        assertTrue(differences.stream().anyMatch(line -> line.contains("jeno.lock 1.2.3-1")),
                "semver prerelease 1.2.3-1 is below stable 1.2.3: " + differences);
    }

    @Test
    void aChangedUrlLeafIsNamedEvenThoughItHasNoVersion() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            vendored = "https://cdn.example.com/vendored-new.jar"
            """);
        LockedArtifact locked = new LockedArtifact("vendored", "url", "url",
                "https://cdn.example.com/vendored-old.jar", "a".repeat(64), null,
                1, Scope.MAIN, false, false);

        List<String> diffs = LockedDeclarations.differences(project, List.of(locked));

        assertTrue(diffs.stream().anyMatch(line -> line.contains("jeno.toml url")
                && line.contains("vendored-old.jar")), diffs.toString());
    }

    @Test
    void aNetworkBaseTrailingSlashIsNotDrift() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.mine]
            url = "http://localhost:1234"

            [deps]
            gadget = "mine:0.9.0"
            """);
        LockedArtifact locked = row("gadget", "0.9.0",
                "jeno:http://localhost:1234/", Scope.MAIN, false, false);

        assertTrue(LockedDeclarations.differences(project, List.of(locked)).isEmpty(),
                "canonical network bases differ only by the trailing slash");
    }
}
