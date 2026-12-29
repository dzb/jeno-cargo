package com.jujin.jeno.cli;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockFileReader;
import com.jujin.jeno.store.LockedArtifact;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * {@code jeno package} — the packaging verb. Two output formats:
 *
 * <ul>
 *   <li><b>default (dist)</b> — a distribution directory with a launcher,
 *       separate jars, install.sh, and a tar.gz. Readable, inspectable,
 *       updatable jar-by-jar.</li>
 *   <li><b>--uber</b> — a single fat jar with all closure classes merged,
 *       services combined, signatures dropped. One file, easy to share.</li>
 * </ul>
 *
 * <p>Both write to {@code target/dist/} — the one directory that holds
 * deliverables. {@code target/} keeps only disposable build intermediates
 * ({@code classes}, {@code test-classes}), so {@code rm -rf target} stays the
 * safe, familiar gesture. The dist directory additionally produces
 * a tar.gz (the release artifact) and a install.sh (self-installing).
 */
public final class PackageCommand implements Command {

    private static final String CLASSES = "target/classes";



    private final ArtifactStore store;
    private final Path projectDir;

    @Inject
    public PackageCommand(ArtifactStore store, Path projectDir) {
        this.store = store;
        this.projectDir = projectDir;
    }

    @Override
    public String name() {
        return "package";
    }

    @Override
    public String summary() {
        return "build the project jar (--uber merges the closure)";
    }
    @Override
    public String usage() {
        return "[--uber] [--test-jar] [--main <class>]";
    }


    @Override
    public Command.Category category() {
        return Command.Category.BUILD;
    }

    @Override
    public int order() {
        return 40;
    }

    @Override
    public CommandCapabilities capabilities() {
        return CommandCapabilities.builder()
                .json()
                .network(CommandCapabilities.NetworkMode.OPTIONAL)
                .writes(CommandCapabilities.WriteScope.TARGET)
                .workspace(CommandCapabilities.WorkspaceMode.AGGREGATE)
                .build();
    }

    @Override
    public String terminatedOptionMessage(List<String> args, String arg) {
        return "unknown package option '" + arg + "'";
    }

    @Override
    public int execute(List<String> args) {
        ProjectFiles.rejectLegacy(projectDir);
        boolean json = args.contains("--json");
        List<String> cleaned = args.stream().filter(arg -> !arg.equals("--json")).toList();
        if (json) {
            return JsonWorkspace.run("package", projectDir, cleaned, this::jsonModule);
        }
        return executeHuman(cleaned);
    }

    private JsonWorkspace.ModuleResult jsonModule(Path moduleDir, List<String> args) {
        long started = System.nanoTime();
        JsonCapture.Result captured = JsonCapture.run(() ->
                new PackageCommand(store, moduleDir).executeHuman(args));
        if (captured.exitCode() != 0) {
            return JsonWorkspace.ModuleResult.failed(captured.exitCode(),
                    captured.exitCode() == 2 ? "USAGE" : "PACKAGE_FAILED", captured.message());
        }
        try {
            JenoProject project = ProjectReader.parse(
                    Files.readString(moduleDir.resolve("jeno.toml")));
            boolean uber = args.contains("--uber");
            boolean testJar = args.contains("--test-jar");
            String main = requestedMain(args, project);
            String fileName = project.name() + "-" + project.version()
                    + (uber ? "-uber" : "") + ".jar";
            Path jar = moduleDir.resolve("target/dist").resolve(fileName)
                    .toAbsolutePath().normalize();
            if (!Files.isRegularFile(jar)) {
                return JsonWorkspace.ModuleResult.failed(1, "ARTIFACT_MISSING",
                        "package reported success but did not write " + jar);
            }
            JsonObject data = JsonUtils.object();
            data.put("variant", uber ? "uber" : "plain");
            data.put("durationMs", (System.nanoTime() - started) / 1_000_000L);
            JsonArray artifacts = JsonUtils.array();
            JsonObject artifact = JsonUtils.object();
            artifact.put("kind", "jar");
            artifact.put("variant", uber ? "uber" : "plain");
            artifact.put("path", jar.toString());
            artifact.put("sha256", ArtifactStore.sha256(jar));
            artifact.put("bytes", Files.size(jar));
            if (main != null) {
                artifact.put("mainClass", main);
            }
            artifacts.add(artifact);
            if (testJar) {
                Path testsJar = moduleDir.resolve("target/dist")
                        .resolve(project.name() + "-" + project.version() + "-tests.jar")
                        .toAbsolutePath().normalize();
                if (!Files.isRegularFile(testsJar)) {
                    return JsonWorkspace.ModuleResult.failed(1, "ARTIFACT_MISSING",
                            "package reported success but did not write " + testsJar);
                }
                JsonObject tests = JsonUtils.object();
                tests.put("kind", "test-jar");
                tests.put("variant", "tests");
                tests.put("path", testsJar.toString());
                tests.put("sha256", ArtifactStore.sha256(testsJar));
                tests.put("bytes", Files.size(testsJar));
                artifacts.add(tests);
            }
            data.put("artifacts", artifacts);
            data.put("project", com.jujin.jeno.project.NativeCoordinate.of(project) + "@" + project.version());
            return JsonWorkspace.ModuleResult.ok(data);
        } catch (IOException | RuntimeException e) {
            return JsonWorkspace.ModuleResult.failed(1, "RESULT_UNREADABLE",
                    "package finished but its result could not be described: " + e.getMessage());
        }
    }

    private static String requestedMain(List<String> args, JenoProject project) {
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i).equals("--main") && i + 1 < args.size()) {
                return args.get(i + 1);
            }
        }
        return project.main();
    }

    private int executeHuman(List<String> args) {
        Integer workspace = WorkspaceRun.orchestrate(projectDir, args, "packaged", false,
                (dir, rest) -> new PackageCommand(store, dir).execute(rest));
        if (workspace != null) {
            return workspace;
        }
        boolean uber = false;
        boolean testJar = false;
        String mainClass = null;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("--uber")) {
                uber = true;
            } else if (arg.equals("--test-jar")) {
                testJar = true;
            } else if (arg.equals("--main")) {
                if (mainClass != null) {
                    System.err.println(Ui.errPrefix() + "--main may be given only once");
                    return 2;
                }
                if (i + 1 >= args.size() || args.get(i + 1).isBlank()
                        || args.get(i + 1).startsWith("-")) {
                    System.err.println(Ui.errPrefix() + "--main needs the main class name");
                    return 2;
                }
                mainClass = args.get(++i);
                if (!mainClass.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) {
                    System.err.println(Ui.errPrefix() + "--main '" + mainClass
                            + "' must be a Java class name (for example com.example.Main)");
                    return 2;
                }
            } else {
                System.err.println(Ui.errPrefix() + "unknown package option '" + arg + "'");
                return 2;
            }
        }

        // package writes target/dist/; clean --dist and the other writers take the
        // same project lock, so a deliverable is never deleted mid-write
        boolean uberJar = uber;
        boolean includeTestJar = testJar;
        String requestedMain = mainClass;
        return ProjectLock.with(projectDir, () -> write(requestedMain, uberJar, includeTestJar));
    }

    private int write(String mainClass, boolean uber, boolean testJar) {
        DistOutput.warnLegacy(projectDir);
        JenoProject project;
        List<LockedArtifact> locked;
        Map<String, Path> jars;
        Substitutions substitutions;
        try {
            var mjToml = projectDir.resolve("jeno.toml");
            var mjLock = projectDir.resolve("jeno.lock");
            if (!Files.exists(mjToml)) {
                System.err.println(Ui.errPrefix() + "no jeno.toml in " + projectDir
                    + " — run jeno init to create one");
                return 1;
            }
            project = ProjectReader.parse(Files.readString(mjToml));
            if (!com.jujin.jeno.resolve.Versions.isNativeSemver(project.version())) {
                System.err.println(Ui.errPrefix() + "project version '" + project.version()
                        + "' is not jeno-native semver (X.Y.Z with an optional -prerelease)"
                        + " — package requires semver");
                return 1;
            }
            if (!Files.exists(mjLock)) {
                System.err.println(Ui.errPrefix() + "no jeno.lock — run jeno lock first");
                return 1;
            }
            locked = LockFileReader.read(Files.readString(mjLock));
            LockedDeclarations.require(project, locked);
            substitutions = Substitutions.forProject(projectDir);
            jars = store.verifiedJars(locked,
                    artifact -> substitutions.find(artifact.id()) != null, projectDir);
        } catch (IOException | RuntimeException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 1;
        }

        if (mainClass == null) {
            mainClass = project.main();
        }

        if (testJar) {
            int compiled = new TestCommand(store, projectDir).compileTestClasses();
            if (compiled != 0) {
                return compiled;
            }
        }
        int mainExit = uber ? uberJar(project, locked, jars, substitutions, mainClass)
                            : plainJar(project, mainClass);
        if (mainExit != 0 || !testJar) {
            return mainExit;
        }
        return testJar(project);
    }

    // ------------------------------------------------------------------
    // dist mode (default)
    // ------------------------------------------------------------------


    // ------------------------------------------------------------------
    // uber mode
    // ------------------------------------------------------------------

    /** Default: the project's own classes, no dependency merging. */
    private int plainJar(JenoProject project, String mainClass) {
        String name = project.name();
        String version = project.version();
        Path output;
        try {
            output = DistOutput.dist(projectDir).resolve(name + "-" + version + ".jar");
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot prepare target/dist/ — " + e.getMessage());
            return 1;
        }
        Path classes = projectDir.resolve(CLASSES);
        if (!Files.isDirectory(classes)) {
            System.err.println(Ui.errPrefix() + CLASSES + " is missing — run jeno build first");
            return 1;
        }
        if (writeClassesJar(classes, output, name, version, mainClass) != 0) {
            return 1;
        }
        System.out.println(Ui.ok("packaged " + output
                + " — plain jar (project classes only, use --uber to merge dependencies)"));
        return 0;
    }

    /**
     * {@code --test-jar}: the compiled test classes and test resources, under
     * the Maven test-jar naming convention {@code name-version-tests.jar}. The
     * consumer side already reads {@code group:artifact:tests}; this is the
     * producer half of the same fact.
     */
    private int testJar(JenoProject project) {
        String name = project.name();
        String version = project.version();
        Path output;
        try {
            output = DistOutput.dist(projectDir).resolve(name + "-" + version + "-tests.jar");
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot prepare target/dist/ — " + e.getMessage());
            return 1;
        }
        Path classes = projectDir.resolve("target/test-classes");
        if (!Files.isDirectory(classes)) {
            System.err.println(Ui.errPrefix() + "target/test-classes is missing — test compilation failed");
            return 1;
        }
        if (writeClassesJar(classes, output, name, version, null) != 0) {
            return 1;
        }
        System.out.println(Ui.ok("packaged " + output
                + " — test-jar (test classes and resources only)"));
        return 0;
    }

    /** Writes one directory's classes into a fresh jar atomically, leaving no partial output. */
    private int writeClassesJar(Path classes, Path output, String name, String version,
                                String mainClass) {
        Path temp = null;
        try {
            // Keep an existing regular jar until the replacement is complete:
            // a failed packaging run must not destroy the last good artifact.
            // Symlinks and non-file entries are removed themselves first, never
            // written through.
            if (Files.isSymbolicLink(output)
                    || (Files.exists(output) && !Files.isRegularFile(output))) {
                DistOutput.clear(output);
            }
            Files.createDirectories(output.getParent());
            temp = Files.createTempFile(output.getParent(), ".plain-", ".tmp");
            com.jujin.jeno.store.PosixPermissions.trySet(temp,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            try (var out = new java.util.zip.ZipOutputStream(
                    Files.newOutputStream(temp))) {
                var manifest = new java.util.jar.Manifest();
                var attrs = manifest.getMainAttributes();
                attrs.put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
                if (mainClass != null) {
                    attrs.put(java.util.jar.Attributes.Name.MAIN_CLASS, mainClass);
                }
                attrs.put(new java.util.jar.Attributes.Name("Built-By"), "Jeno");
                attrs.put(new java.util.jar.Attributes.Name("Implementation-Title"), name);
                attrs.put(new java.util.jar.Attributes.Name("Implementation-Version"),
                        version);
                if (Files.isDirectory(classes.resolve("META-INF/versions"))) {
                    attrs.put(java.util.jar.Attributes.Name.MULTI_RELEASE, "true");
                }
                Set<String> directories = new LinkedHashSet<>();
                ZipEntries.ensureParentDirectories(out, directories, "META-INF/MANIFEST.MF");
                out.putNextEntry(ZipEntries.entry("META-INF/MANIFEST.MF"));
                manifest.write(out);
                out.closeEntry();

                try (Stream<Path> stream = Files.walk(classes)) {
                    List<Path> files = stream.filter(Files::isRegularFile)
                            .sorted(java.util.Comparator.comparing(
                                    file -> classes.relativize(file).toString()))
                            .toList();
                    for (Path file : files) {
                        String entry = classes.relativize(file).toString().replace('\\', '/');
                        if (!entry.equals("META-INF/MANIFEST.MF")) {
                            ZipEntries.ensureParentDirectories(out, directories, entry);
                            out.putNextEntry(ZipEntries.entry(entry));
                            Files.copy(file, out);
                            out.closeEntry();
                        }
                    }
                }
            }
            try {
                Files.move(temp, output, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
            return 0;
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "packaging failed: " + e.getMessage());
            return 1;
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // best-effort cleanup of the failed staging jar
                }
            }
        }
    }

    /** --uber: project classes + all closure jars merged into one. */
    private int uberJar(JenoProject project, List<LockedArtifact> locked,
                        Map<String, Path> jars, Substitutions substitutions,
                        String mainClass) {
        String name = project.name();
        String version = project.version();
        // distinct from the plain jar: the two carry different bytes, and one
        // silently overwriting the other means a release ships whichever ran
        // last. The classifier convention is Maven's (-uber), not a new one.
        Path output;
        try {
            output = DistOutput.dist(projectDir).resolve(name + "-" + version + "-uber.jar");
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot prepare target/dist/ — " + e.getMessage());
            return 1;
        }
        Path classes = projectDir.resolve(CLASSES);

        if (!Files.isDirectory(classes)) {
            System.err.println(Ui.errPrefix() + CLASSES + " is missing — run jeno build first");
            return 1;
        }
        // the closure in lock order: a workspace module contributes its classes,
        // everything else its verified jar — never a stale copy of the former
        List<Path> mergeJars = new ArrayList<>();
        List<Path> mergeDirs = new ArrayList<>();
        for (LockedArtifact artifact : locked) {
            if (!artifact.isMain()) {
                continue;
            }
            Substitutions.Module local = substitutions.find(artifact.id());
            if (local != null) {
                mergeDirs.add(substitutions.localClasses(local, artifact.version()));
                substitutions.noteEmbedded(local);
            } else {
                Path jar = jars.get(artifact.id());
                if (jar != null) {
                    mergeJars.add(jar);
                }
            }
        }
        try {
            if (Files.isSymbolicLink(output)
                    || (Files.exists(output) && !Files.isRegularFile(output))) {
                DistOutput.clear(output);
            }
            UberJar.write(output,
                    new UberJar.Input(classes, mergeJars, mergeDirs, UberJar.labels(locked)),
                    new UberJar.Header(name, version, mainClass));
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "packaging failed: " + e.getMessage());
            return 1;
        }

        System.out.println(Ui.ok("packaged " + output + " — uber-jar ("
                + locked.stream().filter(LockedArtifact::isMain).count() + " dependencies merged, "
                + locked.stream().filter(a -> !a.isMain()).count() + " dev excluded)"
                + (mainClass != null ? " — java -jar " + output : "")));
        return 0;
    }

    // ------------------------------------------------------------------
    // shared helpers
    // ------------------------------------------------------------------

}
