package com.jujin.jeno.cli;

import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.NativeCoordinate;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockedArtifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * The workspace, seen as a set of replacements: an artifact id listed as a local
 * module resolves to that module's {@code target/classes} instead of the jar in
 * the store.
 *
 * <p>This is the whole of the workspace feature: nothing else in jeno knows that
 * a lock row can come from a directory. {@link ClasspathAssembler} asks here
 * before it asks the store, so build, test, run and classpath all see local
 * code; packaging asks the same question, so a bundle cannot embed the stale jar
 * while a run uses the fresh classes.
 *
 * <p>A local checkout is not silently trusted. The classes directory must exist
 * (otherwise: run jeno build there) and its build stamp must name the version the
 * module's own {@code jeno.toml} declares (otherwise the classes are an older
 * build). A version difference from the lock row is <em>not</em> an error — the
 * workspace exists precisely to try local versions out — so it is a one-line
 * note, printed once per id per run.
 */
final class Substitutions {

    /** One workspace module: where it lives, what it is called, what it claims. */
    record Module(Path dir, String id, String version) {

        Path classes() {
            return dir.resolve("target/classes");
        }
    }

    /**
     * {@code --locked} switches off workspace replacement process-wide for one
     * invocation. It is deliberately a run-level switch: the resolver still
     * sees a workspace for orchestration, but every classpath/packaging and
     * inspection lookup uses only the lock and store.
     */
    private static volatile boolean localOverrides = true;

    private final Path root;
    private final Map<String, Module> byId;
    private final Set<String> noted = new HashSet<>();

    private Substitutions(Path root, Map<String, Module> byId) {
        this.root = root;
        this.byId = byId;
    }

    /** No workspace: every lookup misses and no file is read. */
    static Substitutions none() {
        return new Substitutions(null, Map.of());
    }

    /** Enables/disables local workspace replacement for this process. */
    static void useLocalOverrides(boolean enabled) {
        localOverrides = enabled;
    }

    /** Whether local workspace replacement is enabled in this process. */
    static boolean localOverridesEnabled() {
        return localOverrides;
    }

    /** The workspace the project sits in, or {@link #none()} when there is none. */
    static Substitutions forProject(Path projectDir) {
        if (!localOverrides) {
            return none();
        }
        Scoped scoped = SCOPED.get();
        if (scoped != null) {
            Path dir = projectDir.toAbsolutePath().normalize();
            if (dir.startsWith(scoped.workspace().root())
                    && !Files.isRegularFile(dir.resolve(Workspaces.FILE))
                    && !Files.isRegularFile(dir.resolve(LegacyNames.WORKSPACE))) {
                if (scoped.cached() == null) {
                    scoped.cache(of(scoped.workspace().root(), scoped.workspace().modules()));
                }
                return scoped.cached();
            }
        }
        return Workspaces.read(projectDir)
                .map(workspace -> of(workspace.root(), workspace.modules()))
                .orElseGet(Substitutions::none);
    }

    /** One workspace's substitution table shared by every child of an orchestration. */
    private static final class Scoped {
        private final Workspaces.Workspace workspace;
        private Substitutions cached;

        Scoped(Workspaces.Workspace workspace) {
            this.workspace = workspace;
        }

        Workspaces.Workspace workspace() {
            return workspace;
        }

        Substitutions cached() {
            return cached;
        }

        void cache(Substitutions value) {
            this.cached = value;
        }
    }

    private static final ThreadLocal<Scoped> SCOPED = new ThreadLocal<>();

    /**
     * Runs a workspace orchestration with one lazily built substitution table
     * shared by all module children; without this every module re-reads and
     * re-parses every sibling manifest (O(N^2) on large workspaces).
     */
    static <T> T withWorkspace(Workspaces.Workspace workspace,
                               java.util.function.Supplier<T> body) {
        Scoped previous = SCOPED.get();
        SCOPED.set(new Scoped(workspace));
        try {
            return body.get();
        } finally {
            if (previous == null) {
                SCOPED.remove();
            } else {
                SCOPED.set(previous);
            }
        }
    }

    /** Builds the id table from module directories; two modules may not claim one id. */
    static Substitutions of(Path root, List<Path> modules) {
        Map<String, Module> byId = new LinkedHashMap<>();
        for (Path moduleDir : modules) {
            JenoProject project;
            try {
                project = ProjectReader.parse(
                        Files.readString(moduleDir.resolve("jeno.toml")));
            } catch (IOException | RuntimeException e) {
                throw new LocalException("cannot read " + moduleDir.resolve("jeno.toml")
                        + " — " + e.getMessage());
            }
            String id = NativeCoordinate.of(project);
            Module module = new Module(moduleDir, id, project.version());
            Module previous = byId.putIfAbsent(id, module);
            if (previous != null) {
                throw new LocalException("two workspace modules claim '" + id + "': "
                        + display(root, previous.dir()) + " and " + display(root, moduleDir));
            }
        }
        return new Substitutions(root, Map.copyOf(byId));
    }

    boolean isEmpty() {
        return byId.isEmpty();
    }

    /** The local module for this id, or null — no validation, no side effect. */
    Module find(String id) {
        return byId.get(id);
    }

    /** The one visual marker: {@code " (local: <path>)"} for a local id, else empty. */
    String marker(String id) {
        Module module = byId.get(id);
        return module == null ? "" : " (local: " + display(root, module.dir()) + ")";
    }

    /** The module's workspace-relative path when this id is local, else null. */
    String localPath(String id) {
        Module module = byId.get(id);
        return module == null ? null : display(root, module.dir());
    }

    /** The module's classes if this id is local, else null. */
    Path classesOrNull(String id) {
        Module module = byId.get(id);
        return module == null ? null : module.classes();
    }

    /**
     * The classes directory of a local module, after checking that it is usable:
     * it exists, and the build stamp names the version its jeno.toml declares.
     * Also prints the local/locked note the first time this run needs the module.
     */
    Path localClasses(Module module, String lockedVersion) {
        Path classes = module.classes();
        if (!Files.isDirectory(classes)) {
            throw new LocalException(module.id() + ": no classes at " + display(root, module.dir())
                    + " — run jeno build in " + display(root, module.dir()) + " first");
        }
        String stamped = stampedVersion(classes);
        if (stamped == null) {
            throw new LocalException(module.id() + ": " + display(root, module.dir())
                    + " has no build stamp (target/classes/META-INF/jeno/version.properties)"
                    + " — run jeno build in " + display(root, module.dir()));
        }
        if (!stamped.equals(module.version())) {
            throw new LocalException(module.id() + ": " + display(root, module.dir())
                    + " was built as " + stamped + " but jeno.toml says " + module.version()
                    + " — run jeno build in " + display(root, module.dir()));
        }
        if (lockedVersion != null && !lockedVersion.equals(module.version())) {
            noteOnce(module, lockedVersion);
        }
        return classes;
    }

    /**
     * Says that a package/bundle/publish is shipping unpublished classes — a
     * fact the user has to know, since the artifact looks like any other.
     */
    void noteEmbedded(Module module) {
        if (noted.add("embedded:" + module.id())) {
            System.err.println("note: " + display(root, module.dir()) + " (" + module.version()
                    + ") is a local checkout — this artifact contains unpublished classes");
        }
    }

    /** Local first, then the store — the one decision every consumer shares. */
    Path pathOf(LockedArtifact artifact, ArtifactStore store, boolean tolerateMissing) {
        return pathOf(artifact, store, tolerateMissing, ArtifactLocations.projectRoot());
    }

    Path pathOf(LockedArtifact artifact, ArtifactStore store, boolean tolerateMissing,
                Path projectRoot) {
        Module module = byId.get(artifact.id());
        if (module != null) {
            return localClasses(module, artifact.version());
        }
        if (artifact.sha256() == null) {
            if (!artifact.url().startsWith("file:")) {
                throw new LocalException(artifact.id() + "@" + artifact.version()
                        + " has no sha256 in jeno.lock — run jeno lock");
            }
            Path local = ArtifactLocations.localPath(artifact.url(), projectRoot);
            if (!Files.isRegularFile(local)) {
                if (tolerateMissing) {
                    return null;
                }
                throw new LocalException(artifact.id() + "@" + artifact.version()
                        + " local artifact " + local
                        + " is missing — rebuild or republish it");
            }
            return local;
        }
        Path jar = store.findByDigest(artifact.sha256(), ArtifactStore.Kind.JAR);
        if (jar == null && !tolerateMissing) {
            throw new LocalException(artifact.id() + "@" + artifact.version()
                    + " is not in the store — run jeno lock");
        }
        return jar;
    }

    List<Module> modules() {
        return List.copyOf(byId.values());
    }

    private void noteOnce(Module module, String lockedVersion) {
        if (noted.add("version:" + module.id())) {
            System.err.println(Ui.errPrefix() + module.id() + ": local " + module.version()
                    + ", locked " + lockedVersion);
        }
    }

    /** The {@code version=} line jeno's build writes next to the classes. */
    private static String stampedVersion(Path classes) {
        Path stamp = classes.resolve("META-INF/jeno/version.properties");
        if (!Files.isRegularFile(stamp)) {
            return null;
        }
        Properties properties = new Properties();
        try (var in = Files.newInputStream(stamp)) {
            properties.load(in);
        } catch (IOException e) {
            return null;
        }
        String version = properties.getProperty("version");
        return version == null || version.isBlank() ? null : version.trim();
    }

    private static String display(Path root, Path dir) {
        if (root == null) {
            return dir.toString();
        }
        try {
            return root.relativize(dir).toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            return dir.toString();
        }
    }

    /** A local checkout that cannot stand in for the locked jar. */
    static final class LocalException extends RuntimeException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;
        LocalException(String message) {
            super(message);
        }
    }

}
