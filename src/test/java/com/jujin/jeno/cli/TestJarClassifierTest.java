package com.jujin.jeno.cli;

import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.Paths;
import com.jujin.jeno.store.StoreDescriptorSource;
import com.jujin.jeno.store.StorePomSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Maven test-jar / classifier dependencies end to end: manifest -> lock -> test classpath. */
class TestJarClassifierTest {

    @TempDir
    Path root;

    @BeforeEach
    void setUp() {
        ProjectLock.useRoot(root.resolve(".locks"));
        Paths.useForTesting(root.resolve("store"), root.resolve("sources"),
                root.resolve(".locks"));
        ArtifactLocations.useProjectRoot(root);
    }

    @AfterEach
    void tearDown() {
        ProjectLock.useUserRoot();
        Paths.resetForTesting();
        ArtifactLocations.useProjectRoot(Path.of("").toAbsolutePath());
    }

    @Test
    void projectConsumesMavenTestJarOnTheTestClasspath(@TempDir Path scratch) throws Exception {
        Path project = Files.createDirectories(root.resolve("app"));
        Path core = Files.createDirectories(
                project.resolve("vendor/com/example/core/1.0.0"));
        Files.writeString(core.resolve("core-1.0.0.pom"), """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.example</groupId>
              <artifactId>core</artifactId>
              <version>1.0.0</version>
            </project>
            """);
        Path helperSource = Files.createDirectories(
                scratch.resolve("helper-src/testkit")).resolve("Helper.java");
        Files.writeString(helperSource, """
            package testkit;

            public final class Helper {
                public static String value() {
                    return "from-test-jar";
                }
            }
            """);
        Path helperClasses = Files.createDirectories(scratch.resolve("helper-classes"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", helperClasses.toString(), helperSource.toString()));
        Path testsJar = core.resolve("core-1.0.0-tests.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(testsJar))) {
            zip.putNextEntry(new ZipEntry("testkit/Helper.class"));
            zip.write(Files.readAllBytes(helperClasses.resolve("testkit/Helper.class")));
            zip.closeEntry();
        }

        Files.writeString(project.resolve("jeno.toml"), """
            [project]
            name = "app"
            version = "0.1.0"

            [repos.vendor]
            type = "maven"
            url = "vendor"

            [deps-dev]
            "com.example:core:tests" = "vendor:1.0.0"
            """);
        ArtifactStore store = new ArtifactStore(Paths.store());
        LockService service = new LockService(store, new StorePomSource(store),
                new StoreDescriptorSource(store));
        service.refresh(project);

        String lock = Files.readString(project.resolve("jeno.lock"));
        assertTrue(lock.contains("id = \"com.example:core:tests\""), lock);
        assertTrue(lock.contains("core-1.0.0-tests.jar"), lock);

        Path testSource = Files.createDirectories(
                project.resolve("src/test/java/app")).resolve("HelperTest.java");
        Files.writeString(testSource, """
            package app;

            import com.jujin.jeno.test.JenoTest;
            import testkit.Helper;

            public class HelperTest {
                @JenoTest
                void helperIsOnTheTestClasspath() {
                    if (!"from-test-jar".equals(Helper.value())) {
                        throw new AssertionError("helper did not run");
                    }
                }
            }
            """);

        try (var central = VendoredToolchain.start()) {
            assertEquals(0, new TestCommand(store, project).execute(List.of()));
        }
    }
}
