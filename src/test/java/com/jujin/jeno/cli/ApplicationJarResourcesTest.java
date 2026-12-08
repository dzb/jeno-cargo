package com.jujin.jeno.cli;

import com.jujin.jeno.store.ArtifactStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApplicationJarResourcesTest {
    @TempDir Path dir;

    private void resource(Path root, String path, String content) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private JarFile pack(Path classes, List<Path> dependencies) throws Exception {
        Path jar = dir.resolve("app.jar");
        UberJar.write(jar, new UberJar.Input(classes, List.of(), dependencies, List.of()),
                new UberJar.Header("app", "1.2.0", null));
        return new JarFile(jar.toFile());
    }

    @Test void mergesApplicationServiceProvidersWithDependencies() throws Exception {
        Path project = dir.resolve("classes");
        Path dependency = dir.resolve("dependency");
        String service = "META-INF/services/example.Provider";
        resource(project, service, "example.App\n");
        resource(dependency, service, "example.Library\n");
        try (var jar = pack(project, List.of(dependency))) {
            var providers = new String(jar.getInputStream(jar.getJarEntry(service)).readAllBytes(),
                    StandardCharsets.UTF_8).lines().toList();
            assertEquals(List.of("example.App", "example.Library"), providers);
        }
    }

    @Test void mergesTheSameServiceFromProjectAndTwoDependenciesInStableOrder() throws Exception {
        Path project = dir.resolve("classes");
        Path first = dir.resolve("first");
        Path second = dir.resolve("second");
        String service = "META-INF/services/example.Provider";
        resource(project, service, "example.App\n");
        resource(first, service, "example.Library\n");
        resource(second, service, "example.Other\nexample.Library\n");

        try (var jar = pack(project, List.of(first, second))) {
            var providers = new String(jar.getInputStream(jar.getJarEntry(service)).readAllBytes(),
                    StandardCharsets.UTF_8).lines().toList();
            assertEquals(List.of("example.App", "example.Library", "example.Other"), providers);
            assertEquals("app", jar.getManifest().getMainAttributes().getValue("Implementation-Title"));
        }
    }

    @Test void writesDirectoryEntriesForClasspathResourceScanners() throws Exception {
        Path project = dir.resolve("classes");
        resource(project, "db/migration/V1__create_table.sql", "create table t (id int);");

        try (var jar = pack(project, List.of())) {
            assertNotNull(jar.getJarEntry("db/"), "parent directory entry is present");
            assertNotNull(jar.getJarEntry("db/migration/"),
                    "getResources(\"db/migration/\") needs the trailing-slash entry");
            try (var loader = new URLClassLoader(
                    new java.net.URL[]{Path.of(jar.getName()).toUri().toURL()}, null)) {
                assertTrue(loader.getResources("db/migration/").hasMoreElements(),
                        "the class loader can discover the directory entry");
            }
        }
    }

    @Test void generatedManifestDoesNotClashWithProjectResources() throws Exception {
        Path project = dir.resolve("classes");
        resource(project, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n\n");
        try (var jar = pack(project, List.of())) {
            assertEquals("app", jar.getManifest().getMainAttributes().getValue("Implementation-Title"));
        }
    }

    @Test void applicationVersionedResourcesAreActiveWithoutDependencies() throws Exception {
        Path project = dir.resolve("classes");
        resource(project, "version.txt", "base");
        resource(project, "META-INF/versions/17/version.txt", "java17");
        try (var jar = pack(project, List.of());
             var runtime = new JarFile(new File(jar.getName()), true, JarFile.OPEN_READ, Runtime.version())) {
            assertTrue(jar.isMultiRelease());
            var version = runtime.getInputStream(runtime.getJarEntry("version.txt")).readAllBytes();
            assertEquals("java17", new String(version, StandardCharsets.UTF_8));
        }
    }
    @Test void plainPackageUsesTheSameGeneratedManifestRules() throws Exception {
        Path classes = dir.resolve("target/classes");
        resource(classes, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n\n");
        resource(classes, "META-INF/versions/17/version.txt", "java17");
        Files.writeString(dir.resolve("jeno.toml"), """
                [project]
                name = "app"
                version = "1.2.0"
                """);
        Files.writeString(dir.resolve("jeno.lock"), "# generated by Jeno\n");

        assertEquals(0, new PackageCommand(new ArtifactStore(dir.resolve("store")), dir)
                .execute(List.of()));
        try (var jar = new JarFile(dir.resolve("target/dist/app-1.2.0.jar").toFile())) {
            assertTrue(jar.isMultiRelease());
            assertEquals("app", jar.getManifest().getMainAttributes().getValue("Implementation-Title"));
        }
    }

}
