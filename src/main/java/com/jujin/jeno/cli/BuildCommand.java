package com.jujin.jeno.cli;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.resolve.LockFile;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockFileReader;
import com.jujin.jeno.store.LockedArtifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * {@code jeno build}: compiles {@code src/main/java} into {@code target/classes}
 * against the compile classpath — the declared dependencies only (DESIGN.md
 * §4.4's strict visibility: importing anything undeclared is a compile error
 * by construction). The lockfile is the dependency input and is checked
 * against the manifest before use; every jar is verified against its pinned
 * sha256 before a single source file is read.
 */
public final class BuildCommand implements Command {

    private static final String SOURCES = "src/main/java";
    private static final String RESOURCES = "src/main/resources";
    private static final String OUTPUT = "target/classes";

    private final ArtifactStore store;
    private final Path projectDir;

    public BuildCommand(ArtifactStore store, Path projectDir) {
        this.store = store;
        this.projectDir = projectDir;
    }

    @Override
    public String name() {
        return "build";
    }

    @Override
    public String summary() {
        return "compile src/main/java against declared dependencies only";
    }

    @Override
    public Command.Category category() {
        return Command.Category.BUILD;
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public CommandCapabilities capabilities() {
        return CommandCapabilities.builder()
                .json()
                .network(CommandCapabilities.NetworkMode.NEVER)
                .writes(CommandCapabilities.WriteScope.TARGET)
                .workspace(CommandCapabilities.WorkspaceMode.AGGREGATE)
                .build();
    }

    @Override
    public String terminatedOptionMessage(List<String> args, String arg) {
        return "build takes no arguments — got '" + arg + "'";
    }

    @Override
    public int execute(List<String> args) {
        ProjectFiles.rejectLegacy(projectDir);
        boolean json = args.contains("--json");
        List<String> cleaned = args.stream().filter(arg -> !arg.equals("--json")).toList();
        if (json) {
            return JsonWorkspace.run("build", projectDir, cleaned, this::jsonModule);
        }
        return executeHuman(cleaned);
    }

    private JsonWorkspace.ModuleResult jsonModule(Path moduleDir, List<String> args) {
        long started = System.nanoTime();
        JsonCapture.Result captured = JsonCapture.run(() ->
                new BuildCommand(store, moduleDir).executeHuman(args));
        if (captured.exitCode() != 0) {
            return JsonWorkspace.ModuleResult.failed(captured.exitCode(),
                    captured.exitCode() == 2 ? "USAGE" : "BUILD_FAILED", captured.message());
        }
        try {
            JenoProject project = ProjectReader.parse(
                    Files.readString(moduleDir.resolve("jeno.toml")));
            Path classes = moduleDir.resolve(OUTPUT).toAbsolutePath().normalize();
            JsonObject data = JsonUtils.object();
            data.put("classesDir", classes.toString());
            data.put("sourceCount", countFiles(moduleDir.resolve(SOURCES), ".java"));
            long resourceCount = countFiles(moduleDir.resolve(RESOURCES), null);
            for (String sourceDir : project.buildResources().values()) {
                resourceCount += countFiles(resolveResourceSource(moduleDir, sourceDir), null);
            }
            data.put("resourceCount", resourceCount);
            TreeStats classStats = stats(classes);
            data.put("fileCount", classStats.files());
            data.put("bytes", classStats.bytes());
            data.put("durationMs", (System.nanoTime() - started) / 1_000_000L);
            JsonArray artifacts = JsonUtils.array();
            JsonObject artifact = JsonUtils.object();
            artifact.put("kind", "classes");
            artifact.put("path", classes.toString());
            artifact.put("fileCount", classStats.files());
            artifact.put("bytes", classStats.bytes());
            artifacts.add(artifact);
            data.put("artifacts", artifacts);
            data.put("project", com.jujin.jeno.project.NativeCoordinate.of(project) + "@" + project.version());
            return JsonWorkspace.ModuleResult.ok(data);
        } catch (IOException | RuntimeException e) {
            return JsonWorkspace.ModuleResult.failed(1, "RESULT_UNREADABLE",
                    "build finished but its result could not be described: " + e.getMessage());
        }
    }

    private int executeHuman(List<String> args) {
        Integer workspace = WorkspaceRun.orchestrate(projectDir, args, "built", false,
                (dir, rest) -> new BuildCommand(store, dir).execute(rest));
        if (workspace != null) {
            return workspace;
        }
        if (!args.isEmpty()) {
            System.err.println(Ui.errPrefix() + "build takes no arguments — got '" + args.getFirst() + "'");
            return 2;
        }
        if (!Files.exists(projectDir.resolve("jeno.lock"))) {
            System.err.println(Ui.errPrefix() + "no jeno.lock in " + projectDir + " — run jeno lock first");
            return 1;
        }
        if (!Files.exists(projectDir.resolve("jeno.toml"))) {
            System.err.println(Ui.errPrefix() + "no jeno.toml in " + projectDir
                    + " — run jeno init to create one");
            return 1;
        }
        // A build writes target/classes; a test run deletes and refills
        // target/test-classes; a clean removes target/. Serialize them per
        // project so none of them pulls files out from under another.
        return ProjectLock.with(projectDir, this::build);
    }

    /** The locked body of {@link #execute}. */
    private int build() {
        long started = System.nanoTime();
        List<LockedArtifact> locked = readLock();
        JenoProject project = readProject();
        if (!project.processorRequirements().isEmpty() && lockVersion() < 4) {
            System.err.println(Ui.errPrefix() + "jeno.lock predates processor-closure tracking"
                    + " — run jeno lock before build");
            return 1;
        }
        try {
            LockedDeclarations.require(project, locked);
        } catch (LockedDeclarations.StaleException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 1;
        }

        // SPEC §2.1: [java].version means (a) produce bytecode for that major
        // via --release, and (b) require the running JDK to be at least that.
        // Skipping (a) would let jeno compile against a newer API than the
        // declared target while the published descriptor claims the target —
        // a claim the bytes would not honor.
        if (project.javaVersion() != null) {
            int running = Runtime.version().feature();
            if (running < project.javaVersion()) {
                System.err.println(Ui.errPrefix() + "this project targets Java "
                        + project.javaVersion() + " but Jeno runs on Java " + running
                        + " — run jeno on a newer JDK, or lower [java].version");
                return 1;
            }
        }

        Substitutions substitutions;
        try {
            substitutions = Substitutions.forProject(projectDir);
            // a workspace module supplies its own classes; every other row must
            // still be present and intact in the store
            store.verifiedJars(locked,
                    artifact -> substitutions.find(artifact.id()) != null, projectDir);
        } catch (RuntimeException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 1;
        }

        for (Map.Entry<String, String> resource : project.buildResources().entrySet()) {
            Path sourceDir = resolveResourceSource(projectDir, resource.getValue());
            if (!Files.isDirectory(sourceDir)) {
                System.err.println(Ui.errPrefix() + "[build.resources]." + resource.getKey()
                        + " source '" + resource.getValue() + "' is not a directory ("
                        + sourceDir + ")");
                return 1;
            }
        }

        String compileClasspath;
        try {
            compileClasspath = ClasspathAssembler.of(ClasspathAssembler.Mode.COMPILE,
                    projectDir, store, substitutions,
                    ClasspathAssembler.Input.compile(project, locked)).joined();
        } catch (ClasspathAssembler.ClasspathException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 1;
        }
        List<String> sources = sources();
        if (sources.isEmpty() && !hasResources(project)) {
            System.err.println(Ui.errPrefix() + "no sources under " + projectDir.resolve(SOURCES)
                    + " and no resources under " + projectDir.resolve(RESOURCES)
                    + " — nothing to build");
            return 1;
        }

        Path output = projectDir.resolve(OUTPUT);
        Path staging;
        try {
            Files.createDirectories(output.getParent());
            staging = Files.createTempDirectory(output.getParent(), ".classes-");
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot create " + output);
            return 1;
        }

        // A resource-only module is a legal build product: no javac step, but
        // the resources (and the version stamp) still land in target/classes.
        if (sources.isEmpty()) {
            try {
                copyResources(project, staging);
                writeVersionResource(project, staging);
                publishOutput(output, staging);
            } catch (IOException e) {
                System.err.println(Ui.errPrefix() + "cannot write " + output + ": " + e.getMessage());
                return 1;
            } finally {
                clearStaging(staging);
            }
            System.out.println(Ui.ok("copied resources into " + output
                    + " (no Java sources to compile)"));
            return 0;
        }

        // In-process javac: jeno runs on a JDK, so the compiler is always here —
        // no PATH dependency, output straight to the console.
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            System.err.println(Ui.errPrefix() + "no system Java compiler — Jeno needs a JDK, not a JRE");
            return 1;
        }
        List<String> command = new ArrayList<>();
        command.add("-d");
        command.add(staging.toString());
        command.add("-cp");
        command.add(compileClasspath);
        // full debug info: line numbers, source file, and local variable names
        // — what a debugger and a decompiler need to make `jeno source` trees
        // line up with the bytes
        command.add("-g");
        // annotation processors ride on -processorpath: they are build tools,
        // not an API, so they must never appear on the compile classpath
        List<String> processorPath = new ArrayList<>();
        for (LockedArtifact artifact : locked) {
            if (artifact.scope() == com.jujin.jeno.resolve.Scope.PROCESSOR
                    || artifact.processor()) {
                processorPath.add(ClasspathAssembler.artifactPath(
                        artifact, store, substitutions, false, projectDir).toString());
            }
        }
        if (!processorPath.isEmpty()) {
            command.add("-processorpath");
            command.add(ClasspathAssembler.join(processorPath));
        }
        if (project.javaVersion() != null) {
            command.add("--release");
            command.add(String.valueOf(project.javaVersion()));
        }
        command.addAll(project.buildParameters());
        command.addAll(sources);
        try {
            int exit = compiler.run(null, null, null, command.toArray(String[]::new));
            if (exit != 0) {
                return exit;
            }
            SourceResources.copy(projectDir.resolve("src/main/resources"), staging);
            copyBuildResources(project, staging);
            writeVersionResource(project, staging);
            publishOutput(output, staging);
            System.out.println(Ui.ok("compiled " + sources.size()
                    + " source file(s) into " + output) + Ui.duration(started));
            return 0;
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot write " + output + ": " + e.getMessage());
            return 1;
        } finally {
            clearStaging(staging);
        }
    }

    /**
     * Replaces {@code target/classes} only after a successful compile, so a
     * deleted source cannot leave a stale class behind and a failed build
     * keeps the last good output intact.
     */
    private static void publishOutput(Path output, Path staging) throws IOException {
        Path backup = output.resolveSibling("." + output.getFileName() + ".backup");
        DistOutput.clear(backup);
        boolean hadOutput = Files.exists(output);
        if (hadOutput) {
            Files.move(output, backup);
        }
        try {
            Files.move(staging, output);
        } catch (IOException e) {
            if (hadOutput && Files.exists(backup) && !Files.exists(output)) {
                try {
                    Files.move(backup, output);
                } catch (IOException ignored) {
                    // the original move failure is the useful error
                }
            }
            throw e;
        }
        if (hadOutput) {
            try {
                DistOutput.clear(backup);
            } catch (IOException ignored) {
                // The new classes tree is already in place; a stale backup is
                // cleanup noise, not a build failure.
            }
        }
    }

    private static void clearStaging(Path staging) {
        try {
            if (Files.exists(staging)) {
                DistOutput.clear(staging);
            }
        } catch (IOException ignored) {
            // disposable staging tree; the build result is already decided
        }
    }

    /** Copies src/main/resources plus every [build.resources] directory into staging. */
    private void copyResources(JenoProject project, Path staging) {
        SourceResources.copy(projectDir.resolve(RESOURCES), staging);
        copyBuildResources(project, staging);
    }

    private void copyBuildResources(JenoProject project, Path staging) {
        for (Map.Entry<String, String> resource : project.buildResources().entrySet()) {
            Path sourceDir = resolveResourceSource(projectDir, resource.getValue());
            SourceResources.copyInto(sourceDir, staging, Path.of(resource.getKey()));
        }
    }

    private static Path resolveResourceSource(Path projectDir, String source) {
        Path path = Path.of(source);
        return path.isAbsolute() ? path.normalize() : projectDir.resolve(path).normalize();
    }

    /** Whether src/main/resources or a configured build resource holds any file. */
    private boolean hasResources(JenoProject project) {
        Path root = projectDir.resolve(RESOURCES);
        if (Files.isDirectory(root)) {
            try (Stream<Path> walk = Files.walk(root)) {
                if (walk.anyMatch(Files::isRegularFile)) {
                    return true;
                }
            } catch (IOException e) {
                return false;
            }
        }
        for (String sourceDir : project.buildResources().values()) {
            Path configured = resolveResourceSource(projectDir, sourceDir);
            if (Files.isDirectory(configured)) {
                try (Stream<Path> walk = Files.walk(configured)) {
                    if (walk.anyMatch(Files::isRegularFile)) {
                        return true;
                    }
                } catch (IOException e) {
                    return false;
                }
            }
        }
        return false;
    }

    private static long countFiles(Path root, String suffix) {
        if (!Files.isDirectory(root)) {
            return 0;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(path -> suffix == null || path.toString().endsWith(suffix))
                    .count();
        } catch (IOException e) {
            return 0;
        }
    }

    private record TreeStats(long files, long bytes) {}

    private static TreeStats stats(Path root) {
        if (!Files.isDirectory(root)) {
            return new TreeStats(0, 0);
        }
        try (Stream<Path> walk = Files.walk(root)) {
            long[] totals = new long[2];
            walk.filter(Files::isRegularFile).forEach(path -> {
                totals[0]++;
                try {
                    totals[1] += Files.size(path);
                } catch (IOException ignored) {
                    // a disappearing file contributes its count but no bytes
                }
            });
            return new TreeStats(totals[0], totals[1]);
        } catch (IOException e) {
            return new TreeStats(0, 0);
        }
    }

    /**
     * Writes {@code META-INF/jeno/version.properties} from jeno.toml — the one
     * declaration becomes a resource the running binary can read from a
     * classes directory, a jar, or an installed dist alike. This is why jeno's
     * version is not a source constant: a resource survives every layout,
     * while {@code Package.getImplementationVersion()} is null off a jar.
     */
    private void writeVersionResource(JenoProject project, Path output) {
        Path target = output.resolve("META-INF/jeno/version.properties");
        try {
            Files.createDirectories(target.getParent());
            Files.writeString(target, Version.propertiesText(project.version()));
        } catch (IOException e) {
            throw new IllegalStateException("cannot write " + target, e);
        }
    }

    private int lockVersion() {
        try {
            return LockFileReader.version(Files.readString(projectDir.resolve("jeno.lock")));
        } catch (IOException e) {
            return LockFile.VERSION;
        }
    }

    private List<LockedArtifact> readLock() {
        try {
            return LockFileReader.read(Files.readString(projectDir.resolve("jeno.lock")));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read jeno.lock", e);
        }
    }

    private JenoProject readProject() {
        try {
            return ProjectReader.parse(Files.readString(projectDir.resolve("jeno.toml")));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read jeno.toml in " + projectDir, e);
        }
    }

    private List<String> sources() {
        Path root = projectDir.resolve(SOURCES);
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.walk(root)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".java"))
                    .map(Path::toString)
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("cannot walk " + root, e);
        }
    }
}
