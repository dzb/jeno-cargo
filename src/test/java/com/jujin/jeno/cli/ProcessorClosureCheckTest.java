package com.jujin.jeno.cli;

import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.resolve.Scope;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockedArtifact;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProcessorClosureCheckTest {

    @TempDir
    Path dir;

    private static final String APP_POM = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.example</groupId>
          <artifactId>app</artifactId>
          <version>1.0.0</version>
          <dependencies>
            <dependency>
              <groupId>com.example</groupId>
              <artifactId>shared</artifactId>
              <version>1.0.0</version>
            </dependency>
          </dependencies>
        </project>
        """;

    private static final String SHARED_POM = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.example</groupId>
          <artifactId>shared</artifactId>
          <version>1.0.0</version>
        </project>
        """;

    @Test
    void aSharedProcessorRowWithoutTheFlagIsStale() throws Exception {
        ArtifactStore store = storeWith("app", APP_POM, "shared", SHARED_POM);
        List<LockedArtifact> locked = List.of(
                row("com.example:app", store, APP_POM, Scope.PROCESSOR, true),
                row("com.example:shared", store, SHARED_POM, Scope.MAIN, false));

        String problem = ProcessorClosureCheck.problem(project(), locked, store);

        assertNotNull(problem);
        org.junit.jupiter.api.Assertions.assertTrue(problem.contains("shared"), problem);
        org.junit.jupiter.api.Assertions.assertTrue(problem.contains("processor = true"), problem);
    }

    @Test
    void aRowWithoutMetadataIsSkippedNotTreatedAsStale() throws Exception {
        ArtifactStore store = storeWith("app", APP_POM, "shared", SHARED_POM);
        LockedArtifact app = row("com.example:app", store, APP_POM, Scope.PROCESSOR, true);
        LockedArtifact shared = new LockedArtifact("com.example:shared", "1.0.0",
                "central", "https://example.invalid/shared-1.0.0.jar", "bb",
                null, 1, Scope.MAIN, false, false);

        String problem = ProcessorClosureCheck.problem(project(), List.of(app, shared), store);

        assertNull(problem, "an uncached row is left unverified, not reported as a POM failure");
    }

    private JenoProject project() {
        return ProjectReader.parse("""
            [project]
            name = "demo"
            version = "1.0.0"

            [build]
            processors = ["com.example:app:1.0.0"]
            """);
    }

    private ArtifactStore storeWith(String... namesAndPoms) throws Exception {
        Path root = Files.createDirectories(dir.resolve("store"));
        for (int i = 0; i < namesAndPoms.length; i += 2) {
            byte[] bytes = namesAndPoms[i + 1].getBytes(StandardCharsets.UTF_8);
            Files.write(root.resolve(ArtifactStore.sha256(bytes) + ".pom"), bytes);
        }
        return new ArtifactStore(root);
    }

    private static LockedArtifact row(String id, ArtifactStore store, String pom,
                                      Scope scope, boolean processor) {
        byte[] bytes = pom.getBytes(StandardCharsets.UTF_8);
        return new LockedArtifact(id, "1.0.0", "central",
                "https://example.invalid/" + id.substring(id.indexOf(':') + 1) + "-1.0.0.jar",
                "aa", ArtifactStore.sha256(bytes), id.equals("com.example:app") ? 0 : 1,
                scope, false, processor);
    }
}
