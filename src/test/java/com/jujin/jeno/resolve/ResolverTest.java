package com.jujin.jeno.resolve;

import com.jujin.jeno.pom.PomSource;
import com.jujin.jeno.project.DescriptorSource;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.store.StoreException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for the resolver — the three-piece soul: semantic-aware
 * MVS, the depth budget over the longest path, and strict visibility's
 * declared/closure split. Every fixture is the shape a real Central or
 * jeno-native dependency tree takes.
 */
class ResolverTest {

    private static PomSource pomSource(String... keyAndPom) {
        Map<String, String> poms = new LinkedHashMap<>();
        for (int i = 0; i < keyAndPom.length; i += 2) {
            poms.put(keyAndPom[i], keyAndPom[i + 1]);
        }
        return (groupId, artifactId, version, repositoryBase) ->
                poms.get(groupId + ":" + artifactId + ":" + version);
    }

    /** The descriptor URL the resolver computes for a gh-hosted native release. */
    private static String ghDescriptor(String owner, String repo, String tag, String version) {
        return "https://github.com/" + owner + "/" + repo + "/releases/download/"
                + tag + "/" + repo + "-" + version + ".jeno.toml";
    }

    private static DescriptorSource descriptorSource(String... urlAndText) {
        Map<String, String> descriptors = new LinkedHashMap<>();
        for (int i = 0; i < urlAndText.length; i += 2) {
            descriptors.put(urlAndText[i], urlAndText[i + 1]);
        }
        return url -> descriptors.get(url);
    }

    private static JenoProject project(String toml) {
        return ProjectReader.parse(toml);
    }

    /** A pom whose identity matches the coordinate it is served under. */
    private static String pom(String groupId, String artifactId, String version,
                              String dependencies) {
        return """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>%s</groupId>
              <artifactId>%s</artifactId>
              <version>%s</version>
              %s
            </project>
            """.formatted(groupId, artifactId, version, dependencies);
    }

    // ------------------------------------------------------------------
    // classifiers
    // ------------------------------------------------------------------

    @Test
    void aClassifiedDependencyKeepsItsClassifierInTheJarUrl() {
        // the declaring pom asks for the native sibling, not the base jar
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:app" = "1.0.0"
            """), pomSource(
                "com.example:app:1.0.0", pom("com.example", "app", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>io.netty</groupId>
                        <artifactId>netty-transport-native-epoll</artifactId>
                        <version>4.1.0</version>
                        <classifier>linux-x86_64</classifier>
                      </dependency>
                    </dependencies>
                    """),
                "io.netty:netty-transport-native-epoll:4.1.0",
                pom("io.netty", "netty-transport-native-epoll", "4.1.0", "")),
            descriptorSource());

        ResolvedGraph.ResolvedArtifact nativeDep = graph.artifacts().stream()
                .filter(a -> a.id().startsWith("io.netty:netty-transport-native-epoll"))
                .findFirst().orElseThrow();
        assertTrue(nativeDep.id().endsWith(":linux-x86_64"),
                "the classifier is part of the identity: " + nativeDep.id());
        assertTrue(nativeDep.jarUrl().endsWith(
                        "netty-transport-native-epoll-4.1.0-linux-x86_64.jar"),
                "the download URL names the classified artifact: " + nativeDep.jarUrl());
    }

    @Test
    void baseAndClassifiedArtifactsAreDistinctNodes() {
        // one pom asks for both the base jar and its -sources sibling; they
        // must not collapse into one node, or the closure picks one at random
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:app" = "1.0.0"
            """), pomSource(
                "com.example:app:1.0.0", pom("com.example", "app", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib</artifactId>
                        <version>2.0.0</version>
                      </dependency>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib</artifactId>
                        <version>2.0.0</version>
                        <classifier>sources</classifier>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib:2.0.0", pom("com.example", "lib", "2.0.0", "")),
            descriptorSource());

        assertEquals(2, graph.artifacts().stream()
                        .filter(a -> a.id().startsWith("com.example:lib")).count(),
                "base and classified are two nodes: " + graph.artifacts().stream()
                        .map(ResolvedGraph.ResolvedArtifact::id).toList());
    }

    @Test
    void manifestClassifierDependencyResolvesTestsJarAndBasePom() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps-dev]
            "com.example:core:tests" = "2.0.0"
            """), pomSource(
                "com.example:core:2.0.0", pom("com.example", "core", "2.0.0", "")),
            descriptorSource());

        ResolvedGraph.ResolvedArtifact tests = artifact(graph, "com.example:core:tests");
        assertEquals(Scope.DEV, tests.scope());
        assertTrue(tests.jarUrl().endsWith("/core/2.0.0/core-2.0.0-tests.jar"),
                tests.jarUrl());
        assertTrue(tests.metadataUrl().endsWith("/core/2.0.0/core-2.0.0.pom"),
                "test-jar metadata is the producer's main POM: " + tests.metadataUrl());
        assertTrue(graph.compileArtifacts().isEmpty(),
                "a [deps-dev] classifier dependency stays off the compile classpath");
    }

    @Test
    void pomTestJarDependencyResolvesTestsJar() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:app" = "1.0.0"
            """), pomSource(
                "com.example:app:1.0.0", pom("com.example", "app", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>core</artifactId>
                        <version>2.0.0</version>
                        <type>test-jar</type>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:core:2.0.0", pom("com.example", "core", "2.0.0", "")),
            descriptorSource());

        ResolvedGraph.ResolvedArtifact tests = artifact(graph, "com.example:core:tests");
        assertTrue(tests.jarUrl().endsWith("/core/2.0.0/core-2.0.0-tests.jar"),
                tests.jarUrl());
        assertTrue(graph.artifacts().stream()
                        .noneMatch(a -> a.id().equals("com.example:core")),
                "the test-jar dependency is the tests classifier, not the base jar");
    }
    // ------------------------------------------------------------------
    // [deps-dev] — scope semantics
    // ------------------------------------------------------------------

    @Test
    void aDevOnlyArtifactIsMarkedDevAndNeverCompiled() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps-dev]
            "com.example:test-kit" = "1.0.0"
            """), pomSource(
                "com.example:test-kit:1.0.0", pom("com.example", "test-kit", "1.0.0", "")),
            descriptorSource());

        assertEquals(1, graph.artifacts().size());
        assertEquals(Scope.DEV, graph.artifacts().getFirst().scope());
        assertTrue(graph.compileArtifacts().isEmpty(),
                "a dev-only artifact is not on the compile classpath");
        assertTrue(graph.mainArtifacts().isEmpty(),
                "a dev-only artifact is not in the runtime closure");
    }

    @Test
    void aSharedArtifactIsMainBecauseProductionReachWins() {
        // lib-a is both a main dependency and (via test-kit) a dev one —
        // production use wins, so it stays MAIN and its subtree stays MAIN.
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"

            [deps-dev]
            "com.example:test-kit" = "1.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", ""),
                "com.example:test-kit:1.0.0", pom("com.example", "test-kit", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib-a</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """)),
            descriptorSource());

        assertEquals(Scope.MAIN,
                byId(graph.artifacts(), "com.example:lib-a").scope(),
                "a main root keeps its artifact MAIN even when a dev root also reaches it");
        assertEquals(Scope.DEV,
                byId(graph.artifacts(), "com.example:test-kit").scope());
        assertEquals(1, graph.mainArtifacts().size());
    }

    @Test
    void aDevSubtreeIsDevAllTheWayDown() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 3

            [deps-dev]
            "com.example:test-kit" = "1.0.0"
            """), pomSource(
                "com.example:test-kit:1.0.0", pom("com.example", "test-kit", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>assert-lib</artifactId>
                        <version>2.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:assert-lib:2.0.0", pom("com.example", "assert-lib", "2.0.0", "")),
            descriptorSource());

        assertEquals(Scope.DEV,
                byId(graph.artifacts(), "com.example:assert-lib").scope(),
                "the dev root's transitives are dev too");
        assertTrue(graph.compileArtifacts().isEmpty());
        assertTrue(graph.mainArtifacts().isEmpty());
    }

    @Test
    void aDevAndProcessorSharedArtifactStaysDevWithTheProcessorFlag() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps-dev]
            "com.example:shared" = "1.0.0"

            [build]
            processors = ["com.example:proc:1.0.0"]
            """), pomSource(
                "com.example:shared:1.0.0", pom("com.example", "shared", "1.0.0", ""),
                "com.example:proc:1.0.0", pom("com.example", "proc", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>shared</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """)),
            descriptorSource());

        ResolvedGraph.ResolvedArtifact shared =
                byId(graph.artifacts(), "com.example:shared");
        assertEquals(Scope.DEV, shared.scope(),
                "dev+processor reach is DEV, not PROCESSOR");
        assertTrue(shared.processor(), "the independent processor fact stays true");
        assertTrue(graph.mainArtifacts().isEmpty());
    }

    @Test
    void aMainDevAndProcessorSharedArtifactStaysMain() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:shared" = "1.0.0"

            [deps-dev]
            "com.example:test-kit" = "1.0.0"

            [build]
            processors = ["com.example:proc:1.0.0"]
            """), pomSource(
                "com.example:shared:1.0.0", pom("com.example", "shared", "1.0.0", ""),
                "com.example:test-kit:1.0.0", pom("com.example", "test-kit", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>shared</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:proc:1.0.0", pom("com.example", "proc", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>shared</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """)),
            descriptorSource());

        ResolvedGraph.ResolvedArtifact shared =
                byId(graph.artifacts(), "com.example:shared");
        assertEquals(Scope.MAIN, shared.scope(), "MAIN wins over DEV and PROCESSOR");
        assertTrue(shared.processor());
    }

    @Test
    void aDevOnlyArtifactIsNotMarkedAsAProcessor() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps-dev]
            "com.example:test-kit" = "1.0.0"
            """), pomSource(
                "com.example:test-kit:1.0.0", pom("com.example", "test-kit", "1.0.0", "")),
            descriptorSource());

        ResolvedGraph.ResolvedArtifact kit =
                byId(graph.artifacts(), "com.example:test-kit");
        assertEquals(Scope.DEV, kit.scope());
        assertFalse(kit.processor(), "dev reach does not imply processor reach");
    }

    @Test
    void devArtifactsCountAgainstTheDepthBudgetWithTheirFullPath() {
        // SPEC.md §2.1: the budget treats [deps] and [deps-dev] alike — the
        // "test-scope" SPEC §2.3 excludes is a pom <scope>, dropped at decode.
        ResolveException error = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [limits]
                    max-depth = 1

                    [deps-dev]
                    "com.example:test-kit" = "1.0.0"
                    """), pomSource(
                    "com.example:test-kit:1.0.0", pom("com.example", "test-kit", "1.0.0", """
                        <dependencies>
                          <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>assert-lib</artifactId>
                            <version>2.0.0</version>
                          </dependency>
                        </dependencies>
                        """),
                    "com.example:assert-lib:2.0.0", pom("com.example", "assert-lib", "2.0.0", """
                        <dependencies>
                          <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>deep-lib</artifactId>
                            <version>3.0.0</version>
                          </dependency>
                        </dependencies>
                        """),
                    "com.example:deep-lib:3.0.0", pom("com.example", "deep-lib", "3.0.0", "")),
                descriptorSource()));

        assertTrue(error.getMessage().contains("depth 3 (budget is 1)"),
                "the dev chain is measured like any other, got: " + error.getMessage());
        assertTrue(error.getMessage().contains(
                        "com.example:test-kit@1.0.0 -> com.example:assert-lib@2.0.0 -> "
                                + "com.example:deep-lib@3.0.0"),
                "the full introduction path is named, got: " + error.getMessage());
        assertTrue(error.getMessage().contains("max-depth"), "the exits are named");
    }

    @Test
    void aMainChainOverBudgetFailsWithItsFullPathAndExits() {
        ResolveException error = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [limits]
                    max-depth = 1

                    [deps]
                    "com.example:lib-a" = "1.0.0"
                    """), pomSource(
                    "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                        <dependencies>
                          <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>lib-b</artifactId>
                            <version>1.1.0</version>
                          </dependency>
                        </dependencies>
                        """),
                    "com.example:lib-b:1.1.0", pom("com.example", "lib-b", "1.1.0", "")),
                descriptorSource()));

        assertTrue(error.getMessage().contains("depth 2 (budget is 1)"),
                "got: " + error.getMessage());
        assertTrue(error.getMessage().contains(
                        "com.example:lib-a@1.0.0 -> com.example:lib-b@1.1.0"),
                "got: " + error.getMessage());
        assertTrue(error.getMessage().contains("max-depth"), "the exits are named");
    }

    @Test
    void anArtifactReachedFromMainIsMainEvenWhenADevRootReachesItToo() {
        // lib-a ([deps]) and lib-d ([deps-dev]) both reach common at depth 2;
        // main reachability decides the scope.
        PomSource poms = pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>common</artifactId>
                        <version>2.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-d:1.0.0", pom("com.example", "lib-d", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>common</artifactId>
                        <version>2.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:common:2.0.0", pom("com.example", "common", "2.0.0", ""));

        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"

            [deps-dev]
            "com.example:lib-d" = "1.0.0"
            """), poms, descriptorSource());

        assertEquals(Scope.MAIN, byId(graph.artifacts(), "com.example:common").scope(),
                "a main root reaches it, so it is main");

        // the same artifact is also reached from [deps-dev]; main reachability
        // decides the scope, and with it the budget: budget 1 must reject depth 2
        ResolveException overBudget = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [limits]
                    max-depth = 1

                    [deps]
                    "com.example:lib-a" = "1.0.0"

                    [deps-dev]
                    "com.example:lib-d" = "1.0.0"
                    """), poms, descriptorSource()));

        assertTrue(overBudget.getMessage().contains("depth 2 (budget is 1)"),
                "charged like a main dependency, got: " + overBudget.getMessage());
        assertTrue(overBudget.getMessage().contains("com.example:lib-a@1.0.0 -> "),
                "the main path is the one named, got: " + overBudget.getMessage());
    }

    private static ResolvedGraph.ResolvedArtifact byId(
            List<ResolvedGraph.ResolvedArtifact> artifacts, String id) {
        return artifacts.stream().filter(a -> a.id().equals(id)).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------
    // the closure and its shape
    // ------------------------------------------------------------------

    @Test
    void aDirectDependencySitsAtDepthOneWithCentralLayoutUrls() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", "")),
            descriptorSource());

        assertEquals(1, graph.artifacts().size());
        ResolvedGraph.ResolvedArtifact libA = graph.artifacts().getFirst();
        assertEquals("com.example:lib-a", libA.id());
        assertEquals("1.0.0", libA.version());
        assertEquals("central", libA.source());
        assertEquals("https://repo.maven.apache.org/maven2/com/example/lib-a/1.0.0/lib-a-1.0.0.jar",
                libA.jarUrl(), "the Maven repository layout");
        assertEquals("https://repo.maven.apache.org/maven2/com/example/lib-a/1.0.0/lib-a-1.0.0.pom",
                libA.metadataUrl());
        assertEquals(1, libA.depth());
        assertTrue(libA.declared());
        assertEquals(graph.artifacts(), graph.direct(), "one artifact: declared is the closure");
    }

    @Test
    void transitiveClosureBuildsAndCountsDepth() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 5

            [deps]
            "com.example:lib-a" = "1.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib-b</artifactId>
                        <version>1.1.0</version>
                        <scope>runtime</scope>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-b:1.1.0", pom("com.example", "lib-b", "1.1.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib-c</artifactId>
                        <version>2.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-c:2.0.0", pom("com.example", "lib-c", "2.0.0", "")),
            descriptorSource());

        assertEquals(3, graph.artifacts().size(), "runtime scope propagates transitively");
        assertEquals(1, graph.direct().size(), "only lib-a is declared");
        assertEquals(2, artifact(graph, "com.example:lib-b").depth());
        assertEquals(3, artifact(graph, "com.example:lib-c").depth());
    }

    // ------------------------------------------------------------------
    // semantic-aware MVS
    // ------------------------------------------------------------------

    @Test
    void sameMajorTakesTheMax() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            "com.example:lib-d" = "1.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>lib-x</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-d:1.0.0", pom("com.example", "lib-d", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>lib-x</artifactId>
                        <version>1.2.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:lib-x:1.0.0", pom("org.example", "lib-x", "1.0.0", ""),
                "org.example:lib-x:1.2.0", pom("org.example", "lib-x", "1.2.0", "")),
            descriptorSource());

        assertEquals("1.2.0", artifact(graph, "org.example:lib-x").version(),
                "same major: the maximum wins");
    }

    @Test
    void crossMajorDemandIsAHardConflictWithBothPaths() {
        ResolveException ex = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [deps]
                    "com.example:lib-a" = "1.0.0"
                    "com.example:lib-d" = "1.0.0"
                    """), pomSource(
                    "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                        <dependencies>
                          <dependency>
                            <groupId>org.example</groupId>
                            <artifactId>lib-x</artifactId>
                            <version>1.0.0</version>
                          </dependency>
                        </dependencies>
                        """),
                    "com.example:lib-d:1.0.0", pom("com.example", "lib-d", "1.0.0", """
                        <dependencies>
                          <dependency>
                            <groupId>org.example</groupId>
                            <artifactId>lib-x</artifactId>
                            <version>2.0.0</version>
                          </dependency>
                        </dependencies>
                        """),
                    "org.example:lib-x:1.0.0", pom("org.example", "lib-x", "1.0.0", ""),
                    "org.example:lib-x:2.0.0", pom("org.example", "lib-x", "2.0.0", "")),
                descriptorSource()));

        assertTrue(ex.getMessage().contains("across majors [1, 2]"), "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("lib-x@1.0.0"), "the conflict names both sides");
        assertTrue(ex.getMessage().contains("lib-x@2.0.0"), "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("[overrides]"), "the exit is named");
    }

    @Test
    void nonSemverCentralVersionsFallBackToMaxWins() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            "com.example:lib-d" = "1.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.joda</groupId>
                        <artifactId>joda-thing</artifactId>
                        <version>2023.01</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-d:1.0.0", pom("com.example", "lib-d", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.joda</groupId>
                        <artifactId>joda-thing</artifactId>
                        <version>2023.02</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.joda:joda-thing:2023.01", pom("org.joda", "joda-thing", "2023.01", ""),
                "org.joda:joda-thing:2023.02", pom("org.joda", "joda-thing", "2023.02", "")),
            descriptorSource());

        assertEquals("2023.02", artifact(graph, "org.joda:joda-thing").version(),
                "no extractable major: plain max-wins");
    }

    @Test
    void anOverridePinsTheVersionEvenAgainstTransitives() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            "com.example:lib-d" = "1.0.0"

            [overrides]
            "org.example:lib-x" = "1.5.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>lib-x</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-d:1.0.0", pom("com.example", "lib-d", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>lib-x</artifactId>
                        <version>2.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:lib-x:1.0.0", pom("org.example", "lib-x", "1.0.0", ""),
                "org.example:lib-x:1.5.0", pom("org.example", "lib-x", "1.5.0", ""),
                "org.example:lib-x:2.0.0", pom("org.example", "lib-x", "2.0.0", "")),
            descriptorSource());

        assertEquals("1.5.0", artifact(graph, "org.example:lib-x").version(),
                "the override wins over every constraint");
    }

    @Test
    void anOverrideExpandsThePinnedVersionsOwnDependencyClosure() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 4

            [deps]
            "com.example:lib-a" = "1.0.0"

            [overrides]
            "org.example:lib-x" = "1.5.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>lib-x</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:lib-x:1.0.0", pom("org.example", "lib-x", "1.0.0", ""),
                "org.example:lib-x:1.5.0", pom("org.example", "lib-x", "1.5.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>lib-y</artifactId>
                        <version>2.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:lib-y:2.0.0", pom("org.example", "lib-y", "2.0.0", "")),
            descriptorSource());

        assertEquals("1.5.0", artifact(graph, "org.example:lib-x").version());
        assertEquals("2.0.0", artifact(graph, "org.example:lib-y").version(),
                "the dependencies of the forced version are in the closed graph");
        assertTrue(graph.edges().get("org.example:lib-x").contains("org.example:lib-y"));
    }

    @Test
    void aBareUrlLeafResolvesWithoutAVersion() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            vendored = "https://cdn.example.com/vendored-1.0.jar"
            """), pomSource(), descriptorSource());

        ResolvedGraph.ResolvedArtifact leaf = artifact(graph, "vendored");
        assertEquals(com.jujin.jeno.project.Species.URL, leaf.species());
        assertEquals("url", leaf.version(), "a URL leaf has no version concept");
        assertEquals("url", leaf.source());
        assertEquals("https://cdn.example.com/vendored-1.0.jar", leaf.jarUrl());
        assertEquals(null, leaf.metadataUrl());
    }

    @Test
    void anOverrideMayPinADeclaredDependencyAtItsOwnVersion() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            "com.example:lib-d" = "1.0.0"
            "org.example:lib-x" = "2.0.0"

            [overrides]
            "org.example:lib-x" = "2.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>lib-x</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-d:1.0.0", pom("com.example", "lib-d", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>lib-x</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:lib-x:1.0.0", pom("org.example", "lib-x", "1.0.0", ""),
                "org.example:lib-x:2.0.0", pom("org.example", "lib-x", "2.0.0", "")),
            descriptorSource());

        assertEquals("2.0.0", artifact(graph, "org.example:lib-x").version(),
                "the override unifies every transitive path on the declared version");
    }

    @Test
    void anOverrideMustAgreeWithTheDeclaredVersion() {
        ResolveException ex = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [deps]
                    "com.example:lib-a" = "2.0.0"

                    [overrides]
                    "com.example:lib-a" = "1.0.0"
                    """), pomSource(), descriptorSource()));
        assertTrue(ex.getMessage().contains("declared at 2.0.0"), "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("pinned at 1.0.0"), "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("make them the same"), "got: " + ex.getMessage());
    }

    @Test
    void anOverrideMustMatchTheDeclaredVersionByteForByte() {
        ResolveException ex = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [deps]
                    "com.example:lib-a" = "1.0"

                    [overrides]
                    "com.example:lib-a" = "1.0.0"
                    """), pomSource(), descriptorSource()));
        assertTrue(ex.getMessage().contains("declared at 1.0"), "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("pinned at 1.0.0"), "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("identical version string"),
                "got: " + ex.getMessage());
    }

    @Test
    void aDevOverrideMustAgreeWithTheDeclaredVersion() {
        ResolveException ex = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [deps-dev]
                    "com.example:lib-a" = "2.0.0"

                    [overrides]
                    "com.example:lib-a" = "1.0.0"
                    """), pomSource(), descriptorSource()));
        assertTrue(ex.getMessage().contains("[deps-dev]"), "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("make them the same"), "got: " + ex.getMessage());
    }

    @Test
    void aNoConflictOverrideAtTheSameVersionStillWorks() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"

            [overrides]
            "com.example:lib-a" = "1.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", "")),
            descriptorSource());
        assertEquals("1.0.0", artifact(graph, "com.example:lib-a").version());
    }

    // ------------------------------------------------------------------
    // the depth budget and cycles
    // ------------------------------------------------------------------

    @Test
    void theBudgetMeasuresTheLongestPath() {
        // lib-c is reachable only through lib-b — depth 3 against a budget of 2.
        ResolveException ex = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [limits]
                    max-depth = 2

                    [deps]
                    "com.example:lib-a" = "1.0.0"
                    """), pomSource(
                    "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                        <dependencies>
                          <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>lib-b</artifactId>
                            <version>1.1.0</version>
                          </dependency>
                        </dependencies>
                        """),
                    "com.example:lib-b:1.1.0", pom("com.example", "lib-b", "1.1.0", """
                        <dependencies>
                          <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>lib-c</artifactId>
                            <version>2.0.0</version>
                          </dependency>
                        </dependencies>
                        """),
                    "com.example:lib-c:2.0.0", pom("com.example", "lib-c", "2.0.0", "")),
                descriptorSource()));

        assertTrue(ex.getMessage().contains("depth 3 (budget is 2)"), "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains(
                        "com.example:lib-a@1.0.0 -> com.example:lib-b@1.1.0 -> com.example:lib-c@2.0.0"),
                "the full introduction path is named, got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("max-depth"), "the exits are named");
    }

    @Test
    void aCycleIsAnErrorNotALoop() {
        ResolveException ex = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [deps]
                    "com.example:lib-a" = "1.0.0"
                    """), pomSource(
                    "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                        <dependencies>
                          <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>lib-b</artifactId>
                            <version>1.1.0</version>
                          </dependency>
                        </dependencies>
                        """),
                    "com.example:lib-b:1.1.0", pom("com.example", "lib-b", "1.1.0", """
                        <dependencies>
                          <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>lib-a</artifactId>
                            <version>1.0.0</version>
                          </dependency>
                        </dependencies>
                        """)),
                descriptorSource()));
        assertTrue(ex.getMessage().contains("circular dependency"), "got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("lib-a@"), "the cycle names its members");
    }

    // ------------------------------------------------------------------
    // exclusions, per path
    // ------------------------------------------------------------------

    @Test
    void anExclusionRemovesTheSubtreeOnItsPath() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib-b</artifactId>
                        <version>1.1.0</version>
                        <exclusions>
                          <exclusion>
                            <groupId>org.example</groupId>
                            <artifactId>heavy</artifactId>
                          </exclusion>
                        </exclusions>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-b:1.1.0", pom("com.example", "lib-b", "1.1.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>heavy</artifactId>
                        <version>9.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:heavy:9.0.0", pom("org.example", "heavy", "9.0.0", "")),
            descriptorSource());

        assertEquals(2, graph.artifacts().size(),
                "heavy is excluded on the only path that reaches it");
    }

    @Test
    void anExclusionIsPerPathSoAnotherRouteStillBringsTheLibrary() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            "com.example:lib-d" = "1.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib-b</artifactId>
                        <version>1.1.0</version>
                        <exclusions>
                          <exclusion>
                            <groupId>org.example</groupId>
                            <artifactId>heavy</artifactId>
                          </exclusion>
                        </exclusions>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-b:1.1.0", pom("com.example", "lib-b", "1.1.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>heavy</artifactId>
                        <version>9.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-d:1.0.0", pom("com.example", "lib-d", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>heavy</artifactId>
                        <version>9.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:heavy:9.0.0", pom("org.example", "heavy", "9.0.0", "")),
            descriptorSource());

        assertEquals("9.0.0", artifact(graph, "org.example:heavy").version(),
                "excluded via lib-a, present via lib-d — per-path exclusions");
    }

    // ------------------------------------------------------------------
    // jeno-native species
    // ------------------------------------------------------------------

    @Test
    void aNativeDependencyExpandsReleaseUrlsAndWalksItsDescriptor() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            mylib = "gh:acme/mylib@v1.2.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", "")),
            descriptorSource(
                "https://github.com/acme/mylib/releases/download/v1.2.0/mylib-1.2.0.jeno.toml", """
                [project]
                name = "mylib"
                version = "1.2.0"

                [deps]
                "com.example:lib-a" = "1.0.0"
                """));

        ResolvedGraph.ResolvedArtifact mylib = artifact(graph, "mylib");
        assertEquals("gh:acme/mylib", mylib.source());
        assertEquals("https://github.com/acme/mylib/releases/download/v1.2.0/mylib-1.2.0.jar",
                mylib.jarUrl(), "the GitHub release layout, tag as declared");
        assertEquals("https://github.com/acme/mylib/releases/download/v1.2.0/mylib-1.2.0.jeno.toml",
                mylib.metadataUrl(), "the descriptor travels next to the jar");
        assertEquals(1, mylib.depth());

        ResolvedGraph.ResolvedArtifact libA = artifact(graph, "com.example:lib-a");
        assertEquals("central", libA.source());
        assertEquals(2, libA.depth(), "the descriptor's dependencies are transitive");
    }

    @Test
    void aRetractedTransitiveCandidateDropsOutOfMvs() {
        // lib-x@1.0.0 needs mylib@1.0.0; lib-y@1.0.0 needs mylib@1.1.0; the
        // 1.1.0 descriptor retracts 1.0.0 — so 1.0.0 cannot be selected.
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            lib-x = "gh:acme/lib-x@v1.0.0"
            lib-y = "gh:acme/lib-y@v1.0.0"
            """), pomSource(), descriptorSource(
                "https://github.com/acme/lib-x/releases/download/v1.0.0/lib-x-1.0.0.jeno.toml", """
                [project]
                name = "lib-x"
                version = "1.0.0"

                [deps]
                mylib = "gh:acme/mylib@v1.0.0"
                """,
                "https://github.com/acme/lib-y/releases/download/v1.0.0/lib-y-1.0.0.jeno.toml", """
                [project]
                name = "lib-y"
                version = "1.0.0"

                [deps]
                mylib = "gh:acme/mylib@v1.1.0"
                """,
                "https://github.com/acme/mylib/releases/download/v1.0.0/mylib-1.0.0.jeno.toml", """
                [project]
                name = "mylib"
                version = "1.0.0"
                """,
                "https://github.com/acme/mylib/releases/download/v1.1.0/mylib-1.1.0.jeno.toml", """
                [project]
                name = "mylib"
                version = "1.1.0"

                [retract]
                "1.0.0" = "the 1.0.0 serializer corrupts data"
                """));

        assertEquals("1.1.0", artifact(graph, "mylib").version(),
                "the retracted candidate is out; the surviving maximum wins");
        assertEquals("https://github.com/acme/mylib/releases/download/v1.1.0/mylib-1.1.0.jar",
                artifact(graph, "mylib").jarUrl(),
                "the selected release version uses its own tag, not the first path's tag");
        assertEquals("https://github.com/acme/mylib/releases/download/v1.1.0/mylib-1.1.0.jeno.toml",
                artifact(graph, "mylib").metadataUrl(),
                "and so does its descriptor URL");
    }

    @Test
    void anOverridePinnedAtARetractedVersionIsAllowedWithAWarning() {
        java.io.PrintStream originalErr = System.err;
        java.io.ByteArrayOutputStream errors = new java.io.ByteArrayOutputStream();
        ResolvedGraph graph;
        try {
            System.setErr(new java.io.PrintStream(errors, true,
                    java.nio.charset.StandardCharsets.UTF_8));
            graph = Resolver.resolve(project("""
                [project]
                name = "demo"
                version = "0.1.0"

                [deps]
                lib-x = "gh:acme/lib-x@v1.0.0"
                lib-y = "gh:acme/lib-y@v1.0.0"

                [overrides]
                mylib = "1.0.0"
                """), pomSource(), descriptorSource(
                    "https://github.com/acme/lib-x/releases/download/v1.0.0/lib-x-1.0.0.jeno.toml", """
                    [project]
                    name = "lib-x"
                    version = "1.0.0"

                    [deps]
                    mylib = "gh:acme/mylib@v1.0.0"
                    """,
                    "https://github.com/acme/lib-y/releases/download/v1.0.0/lib-y-1.0.0.jeno.toml", """
                    [project]
                    name = "lib-y"
                    version = "1.0.0"

                    [deps]
                    mylib = "gh:acme/mylib@v1.1.0"
                    """,
                    "https://github.com/acme/mylib/releases/download/v1.0.0/mylib-1.0.0.jeno.toml", """
                    [project]
                    name = "mylib"
                    version = "1.0.0"
                    """,
                    "https://github.com/acme/mylib/releases/download/v1.1.0/mylib-1.1.0.jeno.toml", """
                    [project]
                    name = "mylib"
                    version = "1.1.0"

                    [retract]
                    "1.0.0" = "corrupts data"
                    """));
        } finally {
            System.setErr(originalErr);
        }

        assertEquals("1.0.0", artifact(graph, "mylib").version(),
                "an explicit override beats author retraction");
        String warning = errors.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(warning.contains("retracted") && warning.contains("corrupts data"),
                "the retraction is still reported: " + warning);
    }

    // ------------------------------------------------------------------
    // strict visibility
    // ------------------------------------------------------------------

    @Test
    void aProcessorDeclarationContradictingItsOverrideIsRejected() {
        ResolveException error = assertThrows(ResolveException.class, () ->
                Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [build]
                    processors = ["com.example:proc:1.0.0"]

                    [overrides]
                    "com.example:proc" = "1.0.1"
                    """), pomSource(), descriptorSource()));

        assertTrue(error.getMessage().contains("[build].processors"),
                error.getMessage());
        assertTrue(error.getMessage().contains("pinned at 1.0.1"), error.getMessage());
    }

    @Test
    void apiEdgesAddOneExplicitlyExportedLayerToCompileVisibility() {
        String apiDescriptor = """
            [project]
            name = "widget"
            version = "1.0.0"

            [deps]
            "com.example:lib-b" = "1.0.0"

            [deps-api]
            "com.example:lib-b" = "1.0.0"
            """;
        ResolvedGraph exported = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            widget = "gh:acme/widget@v1.0.0"

            [deps-api]
            widget = "gh:acme/widget@v1.0.0"
            """), pomSource(
                "com.example:lib-b:1.0.0", pom("com.example", "lib-b", "1.0.0", "")),
            descriptorSource(ghDescriptor("acme", "widget", "v1.0.0", "1.0.0"),
                    apiDescriptor));

        assertEquals(java.util.Set.of("widget", "com.example:lib-b"),
                exported.compileArtifacts().stream()
                        .map(ResolvedGraph.ResolvedArtifact::id)
                        .collect(java.util.stream.Collectors.toSet()));
        assertTrue(artifact(exported, "com.example:lib-b").api(),
                "the child is marked exported API");
        assertTrue(artifact(exported, "widget").api(),
                "a direct dependency marked in [deps-api] carries the API flag");
        assertTrue(exported.apiEdges().get("widget").contains("com.example:lib-b"),
                "the descriptor's explicit API edge is preserved for tree/why");

        String implementationDescriptor = apiDescriptor.replace("""
            [deps-api]
            "com.example:lib-b" = "1.0.0"
            """, "");
        ResolvedGraph hidden = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            widget = "gh:acme/widget@v1.0.0"
            """), pomSource(
                "com.example:lib-b:1.0.0", pom("com.example", "lib-b", "1.0.0", "")),
            descriptorSource(ghDescriptor("acme", "widget", "v1.0.0", "1.0.0"),
                    implementationDescriptor));

        assertEquals(java.util.List.of("widget"), hidden.compileArtifacts().stream()
                        .map(ResolvedGraph.ResolvedArtifact::id).toList(),
                "ordinary transitive implementation deps stay off the compile classpath");
        assertFalse(artifact(hidden, "com.example:lib-b").api());
    }

    @Test
    void anAbsoluteNativeSourceAndItsSiblingClosureResolveWithoutARepoAlias() {
        String base = "jeno:https://dzb.github.io/freeway/";
        String db = "https://dzb.github.io/freeway/freeway-db/2.0.2/"
                + "freeway-db-2.0.2.jeno.toml";
        String commons = "https://dzb.github.io/freeway/freeway-commons/2.0.2/"
                + "freeway-commons-2.0.2.jeno.toml";
        DescriptorSource descriptors = url -> {
            if (url.equals(db)) {
                return """
                    [project]
                    name = "freeway-db"
                    version = "2.0.2"

                    [deps]
                    "freeway-commons" = "2.0.2"
                    """;
            }
            if (url.equals(commons)) {
                return """
                    [project]
                    name = "freeway-commons"
                    version = "2.0.2"
                    """;
            }
            throw new IllegalStateException("unexpected descriptor " + url);
        };

        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "freeway-db" = "https://dzb.github.io/freeway/@2.0.2"
            """), pomSource(), descriptors);

        assertEquals(base, artifact(graph, "freeway-db").source());
        assertEquals(base, artifact(graph, "freeway-commons").source(),
                "the bare sibling inherits the absolute source's actual repository base");
        assertEquals(java.util.Set.of("freeway-db", "freeway-commons"),
                graph.artifacts().stream()
                        .map(ResolvedGraph.ResolvedArtifact::id)
                        .collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void groupedNativeSourcesUseGroupPathsAndSiblingNamespace() {
        String base = "jeno:https://repo.example/";
        String db = "https://repo.example/jujin8/freeway-db/2.0.2/"
                + "freeway-db-2.0.2.jeno.toml";
        String commons = "https://repo.example/jujin8/freeway-commons/2.0.2/"
                + "freeway-commons-2.0.2.jeno.toml";
        DescriptorSource descriptors = url -> {
            if (url.equals(db)) {
                return """
                    [project]
                    name = "freeway-db"
                    group = "jujin8"
                    version = "2.0.2"

                    [deps]
                    "freeway-commons" = "2.0.2"
                    """;
            }
            if (url.equals(commons)) {
                return """
                    [project]
                    name = "freeway-commons"
                    group = "jujin8"
                    version = "2.0.2"
                    """;
            }
            throw new IllegalStateException("unexpected descriptor " + url);
        };

        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "jujin8/freeway-db" = "https://repo.example/@2.0.2"
            """), pomSource(), descriptors);

        assertEquals(base, artifact(graph, "jujin8/freeway-db").source());
        assertEquals(base, artifact(graph, "jujin8/freeway-commons").source());
        assertTrue(artifact(graph, "jujin8/freeway-db").jarUrl()
                .contains("/jujin8/freeway-db/2.0.2/freeway-db-2.0.2.jar"));
        assertEquals(java.util.Set.of("jujin8/freeway-db", "jujin8/freeway-commons"),
                graph.artifacts().stream()
                        .map(ResolvedGraph.ResolvedArtifact::id)
                        .collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void aGroupedGithubReleaseKeepsItsNativeCoordinate() {
        String descriptorUrl = "https://github.com/acme/widget/releases/download/v1.0.0/"
                + "widget-1.0.0.jeno.toml";
        DescriptorSource descriptors = url -> {
            if (url.equals(descriptorUrl)) {
                return """
                    [project]
                    name = "widget"
                    group = "jujin8"
                    version = "1.0.0"
                    """;
            }
            throw new IllegalStateException("unexpected descriptor " + url);
        };

        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "jujin8/widget" = "gh:acme/widget@v1.0.0"
            """), pomSource(), descriptors);

        assertEquals("jujin8/widget", graph.artifacts().getFirst().id());
        assertEquals("gh:acme/widget",
                artifact(graph, "jujin8/widget").source());
    }

    @Test
    void absoluteMavenSourcesResolveAndPropagateTheirRepositoryBase() {
        java.util.concurrent.atomic.AtomicReference<String> seen = new java.util.concurrent.atomic.AtomicReference<>();
        PomSource poms = (group, artifact, version, repositoryBase) -> {
            seen.set(repositoryBase);
            if (group.equals("com.example") && artifact.equals("child")
                    && version.equals("1.0.0")) {
                return pom("com.example", "child", "1.0.0", "");
            }
            if (!group.equals("com.example") || !artifact.equals("private-lib")
                    || !version.equals("1.2.3")) {
                return null;
            }
            return pom("com.example", "private-lib", "1.2.3", """
                <dependencies>
                  <dependency>
                    <groupId>com.example</groupId>
                    <artifactId>child</artifactId>
                    <version>1.0.0</version>
                  </dependency>
                </dependencies>
                """);
        };
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:private-lib" = "maven:https://nexus.example/repo/@1.2.3"
            """), poms, url -> null);

        assertEquals("https://nexus.example/repo/", seen.get());
        var lib = artifact(graph, "com.example:private-lib");
        assertEquals("maven:https://nexus.example/repo/", lib.source());
        assertTrue(lib.jarUrl().startsWith(
                "https://nexus.example/repo/com/example/private-lib/1.2.3/"));
    }

    @Test
    void aDescriptorFetchFailureKeepsItsHttpStatus() {
        ResolveException error = assertThrows(ResolveException.class,
                () -> Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [repos.private]
                    type = "jeno"
                    url = "https://private.example/"

                    [deps]
                    widget = "private:1.0.0"
                    """), pomSource(), url -> {
                        throw new StoreException("https://private.example/widget/1.0.0/"
                                + "widget-1.0.0.jeno.toml answered 401", 401);
                    }));

        assertTrue(error.getMessage().contains("401"), error.getMessage());
        assertFalse(error.getMessage().contains("mjm-era"), error.getMessage());
        assertFalse(error.getMessage().contains("no descriptor at"), error.getMessage());
    }

    @Test
    void oneSourceCannotAppearUnderTwoIds() {
        ResolveException error = assertThrows(ResolveException.class,
                () -> Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [deps]
                    one = "gh:acme/widget@v1.0.0"
                    two = "gh:acme/widget@v1.0.0"
                    """), pomSource(), descriptorSource()));

        assertTrue(error.getMessage().contains("one source, one id"), error.getMessage());
    }

    @Test
    void twoAliasesOfTheSameMavenRepositoryShareOneIdentity() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [repos.a]
            type = "maven"
            url = "https://nexus.example/repository/"

            [repos.b]
            type = "maven"
            url = "https://NEXUS.example/repository"

            [deps]
            "com.example:a" = "a:1.0.0"
            "com.example:b" = "b:1.0.0"
            """), pomSource(
                "com.example:a:1.0.0", pom("com.example", "a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>shared</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:b:1.0.0", pom("com.example", "b", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>shared</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:shared:1.0.0", pom("com.example", "shared", "1.0.0", "")),
                descriptorSource());

        assertEquals("1.0.0", artifact(graph, "com.example:shared").version());
    }

    @Test
    void oneIdCannotComeFromTwoRepositories() {
        ResolveException error = assertThrows(ResolveException.class,
                () -> Resolver.resolve(project("""
                    [project]
                    name = "demo"
                    version = "0.1.0"

                    [repos.a]
                    type = "maven"
                    url = "https://a.example/"
                    [repos.b]
                    type = "maven"
                    url = "https://b.example/"

                    [deps]
                    "com.example:a" = "a:1.0.0"
                    "com.example:b" = "b:1.0.0"
                    """), pomSource(
                        "com.example:a:1.0.0", pom("com.example", "a", "1.0.0", """
                            <dependencies>
                              <dependency>
                                <groupId>com.example</groupId>
                                <artifactId>shared</artifactId>
                                <version>1.0.0</version>
                              </dependency>
                            </dependencies>
                            """),
                        "com.example:b:1.0.0", pom("com.example", "b", "1.0.0", """
                            <dependencies>
                              <dependency>
                                <groupId>com.example</groupId>
                                <artifactId>shared</artifactId>
                                <version>1.0.0</version>
                              </dependency>
                            </dependencies>
                            """)), descriptorSource()));

        assertTrue(error.getMessage().contains("one id, one source"), error.getMessage());
    }

    @Test
    void directAndClosureSplitCompileFromRuntime() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:lib-a" = "1.0.0"
            "com.example:lib-d" = "1.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib-b</artifactId>
                        <version>1.1.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-b:1.1.0", pom("com.example", "lib-b", "1.1.0", ""),
                "com.example:lib-d:1.0.0", pom("com.example", "lib-d", "1.0.0", "")),
            descriptorSource());

        assertEquals(3, graph.artifacts().size(), "the closure feeds the runtime classpath");
        assertEquals(2, graph.direct().size(), "the declared pair feeds the compile classpath");
        assertTrue(graph.direct().stream().allMatch(ResolvedGraph.ResolvedArtifact::declared));
    }

    // ------------------------------------------------------------------
    // declaration-level exclusions and replacements
    // ------------------------------------------------------------------

    @Test
    void declaredExclusionsRemoveASubtreeAndHonorWildcards() {
        String toml = """
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 5

            [deps]
            "com.example:lib-a" = "1.0.0"

            [exclusions]
            "com.example:lib-a" = ["org.example:*"]
            """;
        PomSource poms = pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib-b</artifactId>
                        <version>1.1.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-b:1.1.0", pom("com.example", "lib-b", "1.1.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>heavy</artifactId>
                        <version>9.0.0</version>
                      </dependency>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>other</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:heavy:9.0.0", pom("org.example", "heavy", "9.0.0", ""),
                "org.example:other:1.0.0", pom("org.example", "other", "1.0.0", ""));

        ResolvedGraph graph = Resolver.resolve(project(toml), poms, descriptorSource());

        assertEquals(2, graph.artifacts().size(),
                "the whole org.example group is excluded from lib-a's subtree: "
                        + graph.artifacts());
        assertEquals(List.of("com.example:lib-b"),
                graph.edges().get("com.example:lib-a"));
    }

    @Test
    void declaredExclusionsArePerPath() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 5

            [deps]
            "com.example:lib-a" = "1.0.0"
            "com.example:lib-d" = "1.0.0"

            [exclusions]
            "com.example:lib-a" = ["org.example:heavy"]
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>lib-b</artifactId>
                        <version>1.1.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-b:1.1.0", pom("com.example", "lib-b", "1.1.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>heavy</artifactId>
                        <version>9.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:lib-d:1.0.0", pom("com.example", "lib-d", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>heavy</artifactId>
                        <version>9.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:heavy:9.0.0", pom("org.example", "heavy", "9.0.0", "")),
            descriptorSource());

        assertEquals("9.0.0", artifact(graph, "org.example:heavy").version(),
                "lib-d still brings heavy — exclusions apply only to lib-a's path");
        assertFalse(graph.edges().get("com.example:lib-b").contains("org.example:heavy"));
    }

    @Test
    void aReplacementSwapsTheCoordinateAndExpandsItsOwnClosure() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 5

            [deps]
            "com.alipay.sdk:alipay-sdk-java" = "4.40.1067.ALL"

            [replacements]
            "dom4j:dom4j" = "org.dom4j:dom4j:2.2.0"
            """), pomSource(
                "com.alipay.sdk:alipay-sdk-java:4.40.1067.ALL",
                pom("com.alipay.sdk", "alipay-sdk-java", "4.40.1067.ALL", """
                    <dependencies>
                      <dependency>
                        <groupId>dom4j</groupId>
                        <artifactId>dom4j</artifactId>
                        <version>1.6.1</version>
                      </dependency>
                    </dependencies>
                    """),
                "dom4j:dom4j:1.6.1", pom("dom4j", "dom4j", "1.6.1", """
                    <dependencies>
                      <dependency>
                        <groupId>org.example</groupId>
                        <artifactId>stax</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "org.example:stax:1.0.0", pom("org.example", "stax", "1.0.0", ""),
                "org.dom4j:dom4j:2.2.0", pom("org.dom4j", "dom4j", "2.2.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>support</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:support:1.0.0", pom("com.example", "support", "1.0.0", "")),
            descriptorSource());

        List<String> ids = graph.artifacts().stream()
                .map(ResolvedGraph.ResolvedArtifact::id)
                .toList();
        assertFalse(ids.contains("dom4j:dom4j"), "the old coordinate never enters: " + ids);
        assertFalse(ids.contains("org.example:stax"),
                "the old coordinate's subtree is not walked: " + ids);
        var replacement = artifact(graph, "org.dom4j:dom4j");
        assertEquals("2.2.0", replacement.version());
        assertEquals(2, replacement.depth(), "the replacement keeps the replaced edge's position");
        assertEquals(3, artifact(graph, "com.example:support").depth(),
                "the new coordinate's own dependencies are expanded");
        assertEquals(List.of("org.dom4j:dom4j"),
                graph.edges().get("com.alipay.sdk:alipay-sdk-java"));
        assertEquals(Map.of("org.dom4j:dom4j", java.util.Set.of("dom4j:dom4j")),
                graph.replacedFrom());
    }

    @Test
    void aReplacementOfADirectDependencyStaysDeclaredAndCompiles() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [deps]
            "com.example:old" = "1.0.0"

            [replacements]
            "com.example:old" = "com.example:new:2.0.0"
            """), pomSource(
                "com.example:old:1.0.0", pom("com.example", "old", "1.0.0", ""),
                "com.example:new:2.0.0", pom("com.example", "new", "2.0.0", "")),
            descriptorSource());

        assertEquals(1, graph.artifacts().size());
        var replacement = artifact(graph, "com.example:new");
        assertEquals("2.0.0", replacement.version());
        assertEquals(1, replacement.depth());
        assertTrue(replacement.declared(), "a replaced direct dependency is still direct");
        assertEquals(List.of("com.example:new"),
                graph.compileArtifacts().stream()
                        .map(ResolvedGraph.ResolvedArtifact::id)
                        .toList());
    }

    @Test
    void aReplacementPinsItsTargetVersionAgainstOtherPaths() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 5

            [deps]
            "com.example:lib-a" = "1.0.0"

            [replacements]
            "com.example:old" = "com.example:new:2.0.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>old</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>new</artifactId>
                        <version>2.5.0</version>
                      </dependency>
                    </dependencies>
                    """),
                "com.example:old:1.0.0", pom("com.example", "old", "1.0.0", ""),
                "com.example:new:2.0.0", pom("com.example", "new", "2.0.0", ""),
                "com.example:new:2.5.0", pom("com.example", "new", "2.5.0", "")),
            descriptorSource());

        assertEquals("2.0.0", artifact(graph, "com.example:new").version(),
                "the replacement's version is a pin, not just another MVS candidate");
    }

    @Test
    void exclusionsApplyToTheReplacedCoordinate() {
        ResolvedGraph graph = Resolver.resolve(project("""
            [project]
            name = "demo"
            version = "0.1.0"

            [limits]
            max-depth = 5

            [deps]
            "com.example:lib-a" = "1.0.0"

            [exclusions]
            "com.example:lib-a" = ["org.dom4j:dom4j"]

            [replacements]
            "dom4j:dom4j" = "org.dom4j:dom4j:2.2.0"
            """), pomSource(
                "com.example:lib-a:1.0.0", pom("com.example", "lib-a", "1.0.0", """
                    <dependencies>
                      <dependency>
                        <groupId>dom4j</groupId>
                        <artifactId>dom4j</artifactId>
                        <version>1.6.1</version>
                      </dependency>
                    </dependencies>
                    """),
                "dom4j:dom4j:1.6.1", pom("dom4j", "dom4j", "1.6.1", ""),
                "org.dom4j:dom4j:2.2.0", pom("org.dom4j", "dom4j", "2.2.0", "")),
            descriptorSource());

        assertEquals(1, graph.artifacts().size(),
                "the exclusion names the replacement coordinate, so it removes the edge");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static ResolvedGraph.ResolvedArtifact artifact(ResolvedGraph graph, String id) {
        return graph.artifacts().stream()
                .filter(artifact -> artifact.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no artifact '" + id + "' in "
                        + graph.artifacts()));
    }
}
