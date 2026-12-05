package com.jujin.jeno.cli;

import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.resolve.Scope;
import com.jujin.jeno.store.ArtifactStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java-specific gaps closed in one pass: compile targets, classifiers,
 * annotation processors, test filtering, and multi-release jars. Each test
 * pins the behaviour that used to be wrong or missing.
 */
class JavaFeaturesTest {

    @TempDir
    Path dir;

    @org.junit.jupiter.api.BeforeEach
    void isolateProjectLocks() {
        ProjectLock.useRoot(dir.resolve(".locks"));
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProjectLocks() {
        ProjectLock.useUserRoot();
    }

    // ------------------------------------------------------------------
    // [java].version → javac --release
    // ------------------------------------------------------------------

    @Test
    void javaVersionProducesBytecodeForThatTarget(@TempDir Path storeDir) throws Exception {
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [java]
            version = 17
            """);
        Files.writeString(dir.resolve("src/main/java/demo/App.java"),
                "package demo; public final class App {}");
        Files.writeString(dir.resolve("jeno.lock"), "");

        assertEquals(0, new BuildCommand(new ArtifactStore(storeDir), dir).execute(List.of()));

        // class file major 61 == Java 17
        byte[] bytes = Files.readAllBytes(dir.resolve("target/classes/demo/App.class"));
        int major = ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
        assertEquals(61, major,
                "[java].version must reach javac as --release, producing Java 17 bytecode");
    }

    @Test
    void aTargetNewerThanTheRunningJdkIsRefused(@TempDir Path storeDir) throws Exception {
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [java]
            version = 99
            """);
        Files.writeString(dir.resolve("src/main/java/demo/App.java"),
                "package demo; public final class App {}");
        Files.writeString(dir.resolve("jeno.lock"), "");

        assertEquals(1, new BuildCommand(new ArtifactStore(storeDir), dir).execute(List.of()),
                "a target above the running JDK cannot be honored and must not silently pass");
    }

    // ------------------------------------------------------------------
    // classifiers
    // ------------------------------------------------------------------

    @Test
    void aClassifierIsPartOfTheArtifactUrl() {
        String url = ArtifactLocations.mavenFile(ArtifactLocations.CENTRAL_BASE,
                "io.netty", "netty-transport-native-epoll", "4.1.0", "linux-x86_64", "jar");
        assertTrue(url.endsWith("netty-transport-native-epoll-4.1.0-linux-x86_64.jar"), url);
    }

    // ------------------------------------------------------------------
    // annotation processors
    // ------------------------------------------------------------------

    @Test
    void processorsParseIntoTheirOwnScope() {
        JenoProject project = ProjectReader.parse("""
            [project]
            name = "demo"
            version = "1.0.0"

            [build]
            processors = ["org.mapstruct:mapstruct-processor:1.6.0"]
            """);

        assertEquals(1, project.processorRequirements().size());
        assertEquals("org.mapstruct:mapstruct-processor",
                project.processorRequirements().getFirst().id());
        assertEquals("1.6.0", project.processorRequirements().getFirst().version());
    }

    @Test
    void aProcessorCoordinateWithoutAVersionIsRefused() {
        assertThrows(RuntimeException.class, () -> ProjectReader.parse("""
            [project]
            name = "demo"
            version = "1.0.0"

            [build]
            processors = ["org.mapstruct:mapstruct-processor"]
            """), "a processor is a build tool — its version is mandatory");
    }

    @Test
    void aSharedProcessorDependencyReachesTheProcessorPath() throws Exception {
        Path work = Files.createDirectories(dir.resolve("processor-work"));
        Path sharedClasses = Files.createDirectories(work.resolve("shared-classes"));
        Path sharedSource = work.resolve("shared/shared/Helper.java");
        Files.createDirectories(sharedSource.getParent());
        Files.writeString(sharedSource, """
            package shared;
            public final class Helper { public static String value() { return "shared"; } }
            """);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", sharedClasses.toString(), sharedSource.toString()));
        Path sharedJar = jarWith(work.resolve("shared.jar"), sharedClasses, java.util.Map.of());
        Path processorClasses = Files.createDirectories(work.resolve("processor-classes"));
        Path processorSource = work.resolve("processor/p/Marker.java");
        Files.createDirectories(processorSource.getParent());
        Files.writeString(processorSource, """
            package p;
            import java.io.Writer;
            import java.util.Set;
            import javax.annotation.processing.AbstractProcessor;
            import javax.annotation.processing.RoundEnvironment;
            import javax.lang.model.SourceVersion;
            import javax.lang.model.element.TypeElement;
            import javax.tools.StandardLocation;

            public final class Marker extends AbstractProcessor {
                public Set<String> getSupportedAnnotationTypes() { return Set.of("*"); }
                public SourceVersion getSupportedSourceVersion() {
                    return SourceVersion.latestSupported();
                }
                public boolean process(Set<? extends TypeElement> annotations,
                                       RoundEnvironment round) {
                    if (round.processingOver()) return false;
                    try (Writer out = processingEnv.getFiler()
                            .createResource(StandardLocation.CLASS_OUTPUT, "", "marker.txt")
                            .openWriter()) {
                        out.write("processor-ran:" + shared.Helper.value());
                    } catch (java.io.IOException e) {
                        throw new RuntimeException(e);
                    }
                    return false;
                }
            }
            """);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-cp", sharedClasses.toString(), "-d", processorClasses.toString(),
                processorSource.toString()));
        Path processorJar = jarWith(work.resolve("processor.jar"), processorClasses,
                java.util.Map.of("META-INF/services/javax.annotation.processing.Processor",
                        "p.Marker\n"));

        Path storeDir = Files.createDirectories(dir.resolve("store"));
        String sharedSha = ArtifactStore.sha256(sharedJar);
        String processorSha = ArtifactStore.sha256(processorJar);
        Files.copy(sharedJar, storeDir.resolve(sharedSha + ".jar"));
        Files.copy(processorJar, storeDir.resolve(processorSha + ".jar"));
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.writeString(dir.resolve("src/main/java/demo/App.java"),
                "package demo; public final class App {}");
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [build]
            processors = ["com.example:processor:1.0.0"]

            [deps-dev]
            "com.example:shared" = "1.0.0"
            """);
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 4
            [[artifacts]]
            id = "com.example:shared"
            version = "1.0.0"
            source = "central"
            url = "https://example.invalid/shared-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            scope = "dev"
            processor = true

            [[artifacts]]
            id = "com.example:processor"
            version = "1.0.0"
            source = "central"
            url = "https://example.invalid/processor-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            scope = "processor"
            processor = true
            """.formatted(sharedSha, processorSha));

        assertEquals(0, new BuildCommand(new ArtifactStore(storeDir), dir).execute(List.of()));
        assertEquals("processor-ran:shared",
                Files.readString(dir.resolve("target/classes/marker.txt")));
        var rows = com.jujin.jeno.store.LockFileReader.read(
                Files.readString(dir.resolve("jeno.lock")));
        var shared = rows.stream().filter(row -> row.id().equals("com.example:shared"))
                .findFirst().orElseThrow();
        assertEquals(com.jujin.jeno.resolve.Scope.DEV, shared.scope());
        assertTrue(shared.processor(), "a dev+processor shared artifact keeps both facts");

        var out = new java.io.ByteArrayOutputStream();
        var original = System.out;
        try {
            System.setOut(new java.io.PrintStream(out, true,
                    java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(0, new ClasspathCommand(new ArtifactStore(storeDir), dir)
                    .execute(List.of("--test")));
        } finally {
            System.setOut(original);
        }
        assertTrue(out.toString(java.nio.charset.StandardCharsets.UTF_8)
                        .contains(storeDir.resolve(sharedSha + ".jar").toString()),
                "classpath --test keeps the dev+processor artifact");
    }

    private static Path jarWith(Path jar, Path classes, java.util.Map<String, String> extras)
            throws Exception {
        try (var out = new ZipOutputStream(Files.newOutputStream(jar));
             var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new ZipEntry(classes.relativize(file).toString()
                        .replace('\\', '/')));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
            for (var entry : extras.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return jar;
    }

    @Test
    void aProvidedAnnotationStaysOnTheCompileClasspath(@TempDir Path storeDir)
            throws Exception {
        Path work = Files.createDirectories(dir.resolve("annotation-work"));
        Path annotationClasses = Files.createDirectories(work.resolve("annotation-classes"));
        Path annotationSource = work.resolve("annotation/demo/Marker.java");
        Files.createDirectories(annotationSource.getParent());
        Files.writeString(annotationSource, """
            package demo;
            public @interface Marker {}
            """);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", annotationClasses.toString(), annotationSource.toString()));
        Path annotationJar = jarWith(work.resolve("annotations.jar"), annotationClasses,
                java.util.Map.of());

        Path processorClasses = Files.createDirectories(work.resolve("noop-classes"));
        Path processorSource = work.resolve("noop/p/Noop.java");
        Files.createDirectories(processorSource.getParent());
        Files.writeString(processorSource, """
            package p;
            import java.util.Set;
            import javax.annotation.processing.AbstractProcessor;
            import javax.annotation.processing.RoundEnvironment;
            import javax.lang.model.SourceVersion;
            import javax.lang.model.element.TypeElement;

            public final class Noop extends AbstractProcessor {
                public Set<String> getSupportedAnnotationTypes() { return Set.of("*"); }
                public SourceVersion getSupportedSourceVersion() {
                    return SourceVersion.latestSupported();
                }
                public boolean process(Set<? extends TypeElement> annotations,
                                       RoundEnvironment round) { return false; }
            }
            """);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", processorClasses.toString(), processorSource.toString()));
        Path processorJar = jarWith(work.resolve("noop.jar"), processorClasses,
                java.util.Map.of("META-INF/services/javax.annotation.processing.Processor",
                        "p.Noop\n"));

        String annotationSha = ArtifactStore.sha256(annotationJar);
        String processorSha = ArtifactStore.sha256(processorJar);
        Files.copy(annotationJar, storeDir.resolve(annotationSha + ".jar"));
        Files.copy(processorJar, storeDir.resolve(processorSha + ".jar"));
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.writeString(dir.resolve("src/main/java/demo/App.java"), """
            package demo;
            @Marker
            public final class App {}
            """);
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [deps]
            "com.example:annotations" = "1.0.0"

            [build]
            processors = ["com.example:noop:1.0.0"]
            """);
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 4
            [[artifacts]]
            id = "com.example:annotations"
            version = "1.0.0"
            source = "central"
            url = "https://example.invalid/annotations-1.0.0.jar"
            sha256 = "%s"
            depth = 1

            [[artifacts]]
            id = "com.example:noop"
            version = "1.0.0"
            source = "central"
            url = "https://example.invalid/noop-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            scope = "processor"
            processor = true
            """.formatted(annotationSha, processorSha));

        assertEquals(0, new BuildCommand(new ArtifactStore(storeDir), dir).execute(List.of()),
                "a provided annotation kept in [deps] must be visible to javac");
        assertTrue(Files.exists(dir.resolve("target/classes/demo/App.class")));
    }

    @Test
    void aV4LockWithoutTheProcessorRootAsksForRelock() throws Exception {
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [build]
            processors = ["org.mapstruct:mapstruct-processor:1.6.0"]
            """);
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 4
            """);
        ArtifactStore store = new ArtifactStore(dir.resolve("store"));

        assertEquals(1, new BuildCommand(store, dir).execute(List.of()));
        assertEquals(1, new TestCommand(store, dir).execute(List.of()));
    }

    @Test
    void aV3LockWithProcessorsAsksForALockRefresh() throws Exception {
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [build]
            processors = ["org.mapstruct:mapstruct-processor:1.6.0"]
            """);
        Files.writeString(dir.resolve("jeno.lock"), """
            # jeno-lockfile-version: 3
            """);
        ArtifactStore store = new ArtifactStore(dir.resolve("store"));

        assertEquals(1, new BuildCommand(store, dir).execute(List.of()));
        assertEquals(1, new TestCommand(store, dir).execute(List.of()));
    }

    @Test
    void processorAndDevAreDifferentScopes() {
        assertFalse(Scope.PROCESSOR == Scope.DEV);
        assertFalse(Scope.PROCESSOR == Scope.MAIN,
                "a processor is never on the compile classpath or the runtime closure");
    }

    // ------------------------------------------------------------------
    // [test] include / exclude
    // ------------------------------------------------------------------

    @Test
    void testExcludesSkipMatchingSources(@TempDir Path storeDir) throws Exception {
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [test]
            exclude = ["*Slow*"]
            """);
        Files.writeString(dir.resolve("src/main/java/demo/App.java"),
                "package demo; public final class App {}");
        Files.writeString(dir.resolve("src/test/java/demo/FastTest.java"), """
            package demo;

            import com.jujin.jeno.test.JenoTest;
            import com.jujin.jeno.test.JenoAssert;

            public class FastTest {
                @JenoTest
                void ok() { JenoAssert.true_(true); }
            }
            """);
        Files.writeString(dir.resolve("src/test/java/demo/SlowTest.java"), """
            package demo;

            import com.jujin.jeno.test.JenoTest;
            import com.jujin.jeno.test.JenoAssert;

            public class SlowTest {
                @JenoTest
                void fails() { JenoAssert.equals(1, 2); }
            }
            """);
        Files.writeString(dir.resolve("jeno.lock"), "");

        ArtifactStore store = new ArtifactStore(storeDir);
        assertEquals(0, new BuildCommand(store, dir).execute(List.of()));

        int exit;
        try (var central = VendoredToolchain.start()) {
            exit = new TestCommand(store, dir).execute(List.of());
        }
        assertEquals(0, exit, "the excluded failing test never ran");
        assertFalse(Files.exists(dir.resolve("target/test-classes/demo/SlowTest.class")),
                "the excluded source was not even compiled");
    }

    // ------------------------------------------------------------------
    // multi-release jars
    // ------------------------------------------------------------------

    @Test
    void aMergedVersionedJarGetsTheMultiReleaseFlag(@TempDir Path storeDir) throws Exception {
        Files.createDirectories(dir.resolve("src/main/java/demo"));
        Files.writeString(dir.resolve("jeno.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"
            """);
        Files.writeString(dir.resolve("src/main/java/demo/App.java"),
                "package demo; public final class App {}");

        // a dependency carrying META-INF/versions/17/ classes
        Path dep = dir.resolve("jars/mr-1.0.0.jar");
        Files.createDirectories(dep.getParent());
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(dep))) {
            out.putNextEntry(new ZipEntry("com/acme/Deep.class"));
            out.write("base".getBytes());
            out.closeEntry();
            out.putNextEntry(new ZipEntry("META-INF/versions/17/com/acme/Deep.class"));
            out.write("v17".getBytes());
            out.closeEntry();
        }
        Path placed = storeDir.resolve(ArtifactStore.sha256(dep) + ".jar");
        Files.createDirectories(storeDir);
        Files.copy(dep, placed);
        Files.writeString(dir.resolve("jeno.lock"), """
            [[artifacts]]
            id = "com.acme:mr"
            version = "1.0.0"
            source = "local"
            url = "%s"
            sha256 = "%s"
            depth = 1
            """.formatted(placed.toUri(), ArtifactStore.sha256(dep)));

        ArtifactStore store = new ArtifactStore(storeDir);
        assertEquals(0, new BuildCommand(store, dir).execute(List.of()));
        assertEquals(0, new PackageCommand(store, dir).execute(List.of("--uber")));

        Path jar = dir.resolve("target/dist/demo-1.0.0-uber.jar");
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            var manifest = new java.util.jar.Manifest(
                    zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF")));
            assertEquals("true", manifest.getMainAttributes().getValue("Multi-Release"),
                    "versioned classes are only honored with this flag");
            assertTrue(zip.getEntry("META-INF/versions/17/com/acme/Deep.class") != null,
                    "the versioned classes survive the merge");
        }
    }
}
