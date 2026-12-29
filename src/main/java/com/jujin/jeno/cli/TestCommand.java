package com.jujin.jeno.cli;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.resolve.LockFile;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.LockFileReader;
import com.jujin.jeno.store.LockedArtifact;
import com.jujin.jeno.test.JenoTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * {@code jeno test} — compiles test sources, then forks a separate JVM to
 * execute them. The forked JVM's classpath IS the test classpath: test
 * classes, code under test, closure jars, junit toolchain, and jeno's test API
 * ({@code JenoTestFork}). No jeno process classes leak in — zero classloader
 * identity issues.
 *
 * <p>Two runners in the forked JVM ({@code JenoTestFork}):
 * <ul>
 *   <li>{@code @JenoTest} — built-in, zero-dep</li>
 *   <li>JUnit Jupiter — via the Platform Launcher</li>
 * </ul>
 */
public final class TestCommand implements Command {

    private static final String MAIN_SOURCES = "src/main/java";
    private static final String MAIN_OUTPUT = "target/classes";
    private static final String TEST_SOURCES = "src/test/java";
    private static final String TEST_OUTPUT = "target/test-classes";
    private static final String RESULTS = "target/test-results";

    private static final List<String[]> JUNIT_TOOLCHAIN = List.of(
            new String[]{"org.junit.jupiter", "junit-jupiter-api", "6.1.3"},
            new String[]{"org.junit.jupiter", "junit-jupiter-engine", "6.1.3"},
            new String[]{"org.junit.platform", "junit-platform-launcher", "6.1.3"},
            new String[]{"org.junit.platform", "junit-platform-engine", "6.1.3"},
            new String[]{"org.junit.platform", "junit-platform-commons", "6.1.3"},
            new String[]{"org.opentest4j", "opentest4j", "1.3.0"});

    private final ArtifactStore store;
    private final Path projectDir;
    private final Path runtimeLocationOverride;
    private final List<String> extraJvmArgs;
    private JenoProject cachedProject;
    private boolean projectChecked;
    private String lockText;
    private List<LockedArtifact> cachedLock;
    private Substitutions substitutions;

    public TestCommand(ArtifactStore store, Path projectDir) {
        this(store, projectDir, null, List.of());
    }

    TestCommand(ArtifactStore store, Path projectDir, Path runtimeLocationOverride) {
        this(store, projectDir, runtimeLocationOverride, List.of());
    }

    TestCommand(ArtifactStore store, Path projectDir, Path runtimeLocationOverride,
                List<String> extraJvmArgs) {
        this.store = store;
        this.projectDir = projectDir;
        this.runtimeLocationOverride = runtimeLocationOverride;
        this.extraJvmArgs = extraJvmArgs == null ? List.of() : List.copyOf(extraJvmArgs);
    }

    @Override
    public String name() {
        return "test";
    }

    @Override
    public String summary() {
        return "compile and run src/test/java — @JenoTest and JUnit Jupiter";
    }

    @Override
    public Command.Category category() {
        return Command.Category.BUILD;
    }

    @Override
    public int order() {
        return 20;
    }

    @Override
    public CommandCapabilities capabilities() {
        return CommandCapabilities.builder()
                .json()
                .network(CommandCapabilities.NetworkMode.OPTIONAL)
                .writes(CommandCapabilities.WriteScope.TARGET,
                        CommandCapabilities.WriteScope.CACHE)
                .workspace(CommandCapabilities.WorkspaceMode.AGGREGATE)
                .build();
    }

    @Override
    public String terminatedOptionMessage(List<String> args, String arg) {
        return "test does not take positional arguments — got '" + arg
                + "' (options: --test, --exclude-test, --tag, --exclude-tag, "
                + "--rerun-failing, --json)";
    }

    @Override
    public int execute(List<String> args) {
        ProjectFiles.rejectLegacy(projectDir);
        resetCaches();
        boolean json = args.contains("--json");
        List<String> cleaned = args.stream().filter(arg -> !arg.equals("--json")).toList();
        if (json) {
            return JsonWorkspace.run("test", projectDir, cleaned, this::jsonModule);
        }
        return executeHuman(cleaned, false);
    }

    /** Options that narrow one test run; null rerunFailing means "use jeno.toml". */
    record Options(List<String> tests, List<String> excludeTests, List<String> tags,
                   List<String> excludeTags, Integer rerunFailing) {
        static final Options EMPTY = new Options(List.of(), List.of(), List.of(), List.of(), null);

        static Options parse(List<String> args) {
            List<String> tests = new ArrayList<>();
            List<String> excludeTests = new ArrayList<>();
            List<String> tags = new ArrayList<>();
            List<String> excludeTags = new ArrayList<>();
            Integer rerunFailing = null;
            for (int i = 0; i < args.size(); i++) {
                String arg = args.get(i);
                switch (arg) {
                    case "--test", "--exclude-test", "--tag", "--exclude-tag",
                         "--rerun-failing" -> {
                        if (i + 1 >= args.size() || args.get(i + 1).isBlank()) {
                            throw new IllegalArgumentException(arg + " needs a value");
                        }
                        String value = args.get(++i);
                        switch (arg) {
                            case "--test" -> tests.add(value);
                            case "--exclude-test" -> excludeTests.add(value);
                            case "--tag" -> tags.add(value);
                            case "--exclude-tag" -> excludeTags.add(value);
                            default -> {
                                int count;
                                try {
                                    count = Integer.parseInt(value);
                                } catch (NumberFormatException e) {
                                    throw new IllegalArgumentException("--rerun-failing needs an "
                                            + "integer between 0 and 10, got '" + value + "'");
                                }
                                if (count < 0 || count > 10) {
                                    throw new IllegalArgumentException("--rerun-failing must be "
                                            + "between 0 and 10, got " + count);
                                }
                                rerunFailing = count;
                            }
                        }
                    }
                    default -> throw new IllegalArgumentException("unknown test option '" + arg
                            + "' — options: --test <pattern>, --exclude-test <pattern>, "
                            + "--tag <tag>, --exclude-tag <tag>, --rerun-failing <count>, "
                            + "--json");
                }
            }
            return new Options(List.copyOf(tests), List.copyOf(excludeTests),
                    List.copyOf(tags), List.copyOf(excludeTags), rerunFailing);
        }
    }

    /** One invocation parses the manifest and lockfile once, however many phases ask. */
    private void resetCaches() {
        cachedProject = null;
        projectChecked = false;
        lockText = null;
        cachedLock = null;
        substitutions = null;
    }

    private Substitutions substitutions() {
        if (substitutions == null) {
            substitutions = Substitutions.forProject(projectDir);
        }
        return substitutions;
    }

    private JsonWorkspace.ModuleResult jsonModule(Path moduleDir, List<String> args) {
        try {
            Options.parse(args);
        } catch (IllegalArgumentException e) {
            return JsonWorkspace.ModuleResult.failed(2, "USAGE", e.getMessage());
        }
        long started = System.nanoTime();
        JsonCapture.Result captured = JsonCapture.runStdout(() ->
                new TestCommand(store, moduleDir).executeHuman(args, true));
        TestSummary summary = summarize(moduleDir);
        JsonObject data = summary.json(moduleDir, started);
        if (captured.exitCode() == 0) {
            return JsonWorkspace.ModuleResult.ok(data);
        }
        if (summary.tests() > 0 || summary.files().size() > 0) {
            return JsonWorkspace.ModuleResult.completed(captured.exitCode(), data,
                    "TEST_FAILED", summary.failed() + " test(s) failed");
        }
        return JsonWorkspace.ModuleResult.failed(captured.exitCode(),
                captured.exitCode() == 2 ? "USAGE" : "TEST_FAILED",
                "test run failed before producing reports — see stderr");
    }

    private int executeHuman(List<String> args, boolean machineOutput) {
        Integer workspace = WorkspaceRun.orchestrate(projectDir, args, "modules", true,
                (dir, rest) -> new TestCommand(store, dir, null, extraJvmArgs).execute(rest));
        if (workspace != null) {
            return workspace;
        }
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 2;
        }
        if (!Files.exists(projectDir.resolve("jeno.lock"))) {
            System.err.println(Ui.errPrefix() + "no jeno.lock in " + projectDir + " — run jeno lock first");
            return 1;
        }
        JenoProject project = projectOrNull();
        if (project != null) {
            if (!project.processorRequirements().isEmpty() && lockVersion() < 4) {
                System.err.println(Ui.errPrefix()
                        + "jeno.lock predates processor-closure tracking"
                        + " — run jeno lock before test");
                return 1;
            }
            try {
                LockedDeclarations.require(project, lock());
            } catch (LockedDeclarations.StaleException e) {
                System.err.println(Ui.errPrefix() + e.getMessage());
                return 1;
            } catch (RuntimeException e) {
                // the normal read path reports an unreadable lock
            }
        }
        Filter filter = project != null
                ? new Filter(project.testInclude(), project.testExclude())
                : Filter.from(projectDir);
        List<String> testSources = sources(projectDir.resolve(TEST_SOURCES), filter);

        // The output tree is rewritten in place (deleted, then compiled into):
        // a second command touching target/ — another test run, a build, a
        // clean — would pull classes out from under the fork, and the lazily
        // loaded javac companions (enum switch maps) die first.
        return ProjectLock.with(projectDir, () -> {
            // Another writer may have changed the lock while this run waited
            // for the project lock; the locked phase must read the fresh file.
            lockText = null;
            cachedLock = null;
            // Last run's XML must not outlive this one: an empty suite or a
            // compile failure below still means "the results on disk are not
            // from this run", so clearing happens before both.
            if (!clearResults()) {
                return 1;
            }
            // Read the lock before the empty-suite fast path: an old-name
            // source must fail through the same migration path as a real run.
            lock();
            if (testSources.isEmpty()) {
                System.out.println(Ui.warn("no tests under "
                        + projectDir.resolve(TEST_SOURCES)));
                return 0;
            }
            // Tests compile against the project's own classes. Without them javac
            // reports a symbol error deep inside a test file, which reads as "your
            // test is wrong" instead of "build first" — the other commands that use
            // target/classes (package/bundle/publish/run) already say the latter.
            // A pure-test project has no main sources and needs no target/classes.
            if (hasMainSources() && !Files.exists(projectDir.resolve(MAIN_OUTPUT))) {
                System.err.println(Ui.errPrefix() + MAIN_OUTPUT + " is missing — run jeno build first");
                return 1;
            }
            return runTests(testSources, machineOutput, options);
        });
    }

    /**
     * Compile test sources into {@code target/test-classes} without running
     * them — the compilation half of {@code jeno test}, used by
     * {@code jeno package --test-jar}. Returns the command exit code.
     */
    public int compileTestClasses() {
        resetCaches();
        if (!Files.exists(projectDir.resolve("jeno.lock"))) {
            System.err.println(Ui.errPrefix() + "no jeno.lock in " + projectDir
                    + " — run jeno lock first");
            return 1;
        }
        JenoProject project = projectOrNull();
        if (project != null) {
            if (!project.processorRequirements().isEmpty() && lockVersion() < 4) {
                System.err.println(Ui.errPrefix()
                        + "jeno.lock predates processor-closure tracking"
                        + " — run jeno lock before compiling tests");
                return 1;
            }
            try {
                lockText = null;
                cachedLock = null;
                LockedDeclarations.require(project, lock());
            } catch (LockedDeclarations.StaleException e) {
                System.err.println(Ui.errPrefix() + e.getMessage());
                return 1;
            } catch (RuntimeException e) {
                // the normal read path reports an unreadable lock
            }
        }
        Filter filter = project != null
                ? new Filter(project.testInclude(), project.testExclude())
                : Filter.from(projectDir);
        List<String> testSources = sources(projectDir.resolve(TEST_SOURCES), filter);
        return ProjectLock.with(projectDir, () -> {
            lockText = null;
            cachedLock = null;
            try {
                lock();
            } catch (RuntimeException e) {
                System.err.println(Ui.errPrefix() + e.getMessage());
                return 1;
            }
            if (testSources.isEmpty()) {
                // Empty test selection must not leave a previous run's classes
                // around for `jeno package --test-jar` to package by mistake.
                try {
                    DistOutput.clear(projectDir.resolve(TEST_OUTPUT));
                } catch (IOException e) {
                    System.err.println(Ui.errPrefix() + "cannot clean " + TEST_OUTPUT
                            + " — " + e.getMessage());
                    return 1;
                }
                System.out.println(Ui.warn("no tests under "
                        + projectDir.resolve(TEST_SOURCES)));
                return 0;
            }
            if (hasMainSources() && !Files.exists(projectDir.resolve(MAIN_OUTPUT))) {
                System.err.println(Ui.errPrefix() + MAIN_OUTPUT
                        + " is missing — run jeno build first");
                return 1;
            }
            List<Path> toolchain = toolchainPaths();
            ClasspathAssembler.Classpath compileClasspath = classpath(toolchain, false);
            return compile(testSources, compileClasspath.joined(), processorPath()) ? 0 : 1;
        });
    }

    /** Empties {@code target/test-results}; false when it cannot be done. */
    private boolean clearResults() {
        try {
            DistOutput.clear(projectDir.resolve(RESULTS));
            return true;
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot clear " + RESULTS + " — " + e.getMessage());
            return false;
        }
    }

    /** Whether {@code src/main/java} actually holds Java sources to compile. */
    private boolean hasMainSources() {
        Path root = projectDir.resolve(MAIN_SOURCES);
        if (!Files.isDirectory(root)) {
            return false;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.anyMatch(path -> Files.isRegularFile(path)
                    && path.toString().endsWith(".java"));
        } catch (IOException e) {
            return false;  // unreadable tree: let the compile fail with its own message
        }
    }

    /** Compile and fork; the caller holds the project's lock. */
    private int runTests(List<String> testSources, boolean machineOutput, Options options) {
        long started = System.nanoTime();
        List<Path> toolchain = toolchainPaths();
        ClasspathAssembler.Classpath compileClasspath = classpath(toolchain, false);
        if (!compile(testSources, compileClasspath.joined(), processorPath())) {
            return 1;
        }

        // fork a separate JVM — complete classloader isolation from the jeno process
        String runClasspath = classpath(toolchain, true).joined();
        Path testOutput = projectDir.resolve(TEST_OUTPUT);

        Path results = projectDir.resolve(RESULTS);
        JenoProject project = projectOrNull();
        List<String> jvmArgs = mergedJvmArgs(
                project == null ? List.of() : project.testJvmArgs());
        Map<String, String> env = project == null ? Map.of() : project.testEnv();
        List<String> includeTags = options.tags().isEmpty()
                ? (project == null ? List.of() : project.testIncludeTags())
                : options.tags();
        java.util.Set<String> excludeTagsSet = new java.util.LinkedHashSet<>(
                project == null ? List.of() : project.testExcludeTags());
        excludeTagsSet.addAll(options.excludeTags());
        List<String> excludeTags = List.copyOf(excludeTagsSet);
        int rerunFailing = options.rerunFailing() != null
                ? options.rerunFailing()
                : (project == null ? 0 : project.testRerunFailing());
        List<String> command = new ArrayList<>();
        command.add("java");
        // [test].jvmArgs are JVM flags (agents, -D, memory), never program
        // arguments: they must land before -cp, exactly where `java` expects.
        command.addAll(jvmArgs);
        command.add("-cp");
        command.add(runClasspath);
        command.add("com.jujin.jeno.test.JenoTestFork");
        command.add(testOutput.toString());
        command.add(results.toAbsolutePath().toString());
        for (String tag : includeTags) {
            command.add("--include-tag");
            command.add(tag);
        }
        for (String tag : excludeTags) {
            command.add("--exclude-tag");
            command.add(tag);
        }
        for (String pattern : options.tests()) {
            command.add("--test");
            command.add(pattern);
        }
        for (String pattern : options.excludeTests()) {
            command.add("--exclude-test");
            command.add(pattern);
        }
        if (rerunFailing > 0) {
            command.add("--rerun-failing");
            command.add(String.valueOf(rerunFailing));
        }

        int exit;
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.environment().putAll(env);
            // A forked test JVM sees stdout as a pipe; force deterministic output
            // even if the outer invocation used JENO_COLOR=always.
            builder.environment().put("JENO_COLOR", "never");
            process = machineOutput
                    ? builder.redirectErrorStream(true).start()
                    : builder.inheritIO().start();
            if (machineOutput) {
                try {
                    process.getOutputStream().close();
                } catch (IOException ignored) {
                    // stdin is already closed/unused for the test fork
                }
                try (var childOutput = process.getInputStream()) {
                    childOutput.transferTo(System.err);
                }
            }
            exit = process.waitFor();
        } catch (IOException e) {
            if (process != null) {
                process.destroyForcibly();
            }
            System.err.println(Ui.errPrefix() + "cannot fork test JVM: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            if (process != null) {
                process.destroyForcibly();
            }
            Thread.currentThread().interrupt();
            return 1;
        }
        if (Files.isDirectory(results)) {
            long files;
            try (Stream<Path> entries = Files.list(results)) {
                files = entries.filter(path -> path.toString().endsWith(".xml")).count();
            } catch (IOException e) {
                files = 0;
            }
            System.out.println(Ui.dim("results: " + RESULTS + " (" + files + " files)")
                    + Ui.duration(started));
        }
        return exit;
    }

    /**
     * Extra JVM args (e.g. the coverage agent) are appended to the project's
     * [test].jvmArgs; when both load the same -javaagent jar, the extra one
     * replaces the configured argument instead of loading the agent twice.
     */
    private List<String> mergedJvmArgs(List<String> configured) {
        List<String> merged = new ArrayList<>(configured);
        for (String extra : extraJvmArgs) {
            if (extra.startsWith("-javaagent:")) {
                String jar = agentJar(extra);
                boolean replaced = false;
                for (int i = 0; i < merged.size(); i++) {
                    if (merged.get(i).startsWith("-javaagent:")
                            && agentJar(merged.get(i)).equals(jar)) {
                        merged.set(i, extra);
                        replaced = true;
                        break;
                    }
                }
                if (replaced) {
                    continue;
                }
            }
            merged.add(extra);
        }
        return merged;
    }

    private String agentJar(String argument) {
        String spec = argument.substring("-javaagent:".length());
        int equals = spec.indexOf('=');
        if (equals >= 0) {
            spec = spec.substring(0, equals);
        }
        Path path = Path.of(spec);
        return (path.isAbsolute() ? path : projectDir.resolve(path)).normalize().toString();
    }

    // ------------------------------------------------------------------
    // JSON test summary
    // ------------------------------------------------------------------

    private record TestSummary(int tests, int failed, int skipped, List<Path> files) {
        JsonObject json(Path moduleDir, long started) {
            JsonObject data = JsonUtils.object();
            data.put("reportsDir", moduleDir.resolve(RESULTS)
                    .toAbsolutePath().normalize().toString());
            data.put("reportFormat", "junit-xml");
            data.put("tests", tests);
            data.put("passed", tests - failed - skipped);
            data.put("failed", failed);
            data.put("skipped", skipped);
            data.put("noTests", tests == 0);
            data.put("durationMs", (System.nanoTime() - started) / 1_000_000L);
            JsonArray reports = JsonUtils.array();
            files.forEach(path -> reports.add(path.toAbsolutePath().normalize().toString()));
            data.put("reportFiles", reports);
            return data;
        }
    }

    private static TestSummary summarize(Path moduleDir) {
        Path reportsDir = moduleDir.resolve(RESULTS);
        if (!Files.isDirectory(reportsDir)) {
            return new TestSummary(0, 0, 0, List.of());
        }
        int tests = 0;
        int failed = 0;
        int skipped = 0;
        List<Path> files = new ArrayList<>();
        try (Stream<Path> entries = Files.list(reportsDir)) {
            for (Path file : entries.filter(path -> path.toString().endsWith(".xml"))
                    .sorted().toList()) {
                files.add(file);
                String text = Files.readString(file);
                tests += attribute(text, XML_TESTS);
                failed += attribute(text, XML_FAILURES) + attribute(text, XML_ERRORS);
                skipped += attribute(text, XML_SKIPPED);
            }
        } catch (IOException e) {
            return new TestSummary(0, 0, 0, List.of());
        }
        return new TestSummary(tests, failed, skipped, List.copyOf(files));
    }

    private static int attribute(String xml, String name) {
        return attribute(xml, xmlAttribute(name));
    }

    private static java.util.regex.Pattern xmlAttribute(String name) {
        return java.util.regex.Pattern.compile(
                "\\b" + java.util.regex.Pattern.quote(name) + "=\"(\\d+)\"");
    }

    private static final java.util.regex.Pattern XML_TESTS = xmlAttribute("tests");
    private static final java.util.regex.Pattern XML_FAILURES = xmlAttribute("failures");
    private static final java.util.regex.Pattern XML_ERRORS = xmlAttribute("errors");
    private static final java.util.regex.Pattern XML_SKIPPED = xmlAttribute("skipped");

    private static int attribute(String xml, java.util.regex.Pattern pattern) {
        java.util.regex.Matcher matcher = pattern.matcher(xml);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    // ------------------------------------------------------------------
    // classpath assembly
    // ------------------------------------------------------------------

    /** Processor-scope artifacts, resolved exactly as the compile classpath is. */
    private List<String> processorPath() {
        Substitutions local = substitutions();
        List<String> paths = new ArrayList<>();
        for (LockedArtifact artifact : lock()) {
            if (artifact.scope() == com.jujin.jeno.resolve.Scope.PROCESSOR
                    || artifact.processor()) {
                paths.add(ClasspathAssembler.artifactPath(
                        artifact, store, local, false, projectDir).toString());
            }
        }
        return paths;
    }

    private ClasspathAssembler.Classpath classpath(List<Path> toolchain,
                                                  boolean includeTestOutput) {
        return ClasspathAssembler.of(ClasspathAssembler.Mode.TEST, projectDir, store,
                substitutions(),
                ClasspathAssembler.Input.test(lock(), toolchain, runtimeLocation(),
                        includeTestOutput));
    }

    /**
     * The JUnit toolchain: shipped jars (lib/toolchain/) when running from a
     * distribution; store-downloaded jars in the exploded development layout.
     * Injected only when the closure does not already declare
     * junit-jupiter-api — one id, one version (SPEC.md §4.2).
     */
    public List<Path> toolchainPaths() {
        lockText = null;
        cachedLock = null;
        List<LockedArtifact> locked = lock();
        for (LockedArtifact artifact : locked) {
            if (artifact.id().equals("org.junit.jupiter:junit-jupiter-api")) {
                return List.of();
            }
        }
        Path shipped = shippedToolchain();
        if (shipped != null) {
            List<Path> jars = new ArrayList<>();
            try (Stream<Path> stream = Files.walk(shipped)) {
                stream.filter(Files::isRegularFile)
                        .filter(path -> path.toString().endsWith(".jar"))
                        .sorted()
                        .forEach(jars::add);
            } catch (IOException e) {
                throw new IllegalStateException("cannot read " + shipped, e);
            }
            return List.copyOf(jars);
        }
        List<Path> paths = new ArrayList<>();
        for (String[] coordinate : JUNIT_TOOLCHAIN) {
            String url = ArtifactLocations.mavenFile(ArtifactLocations.centralBase(),
                    coordinate[0], coordinate[1], coordinate[2], "jar");
            paths.add(store.ensure(url, ArtifactStore.Kind.JAR));
        }
        return paths;
    }

    private Path shippedToolchain() {
        Path runtime = runtimeLocation();
        if (!runtime.toString().endsWith(".jar")) {
            return null;
        }
        Path toolchain = runtime.getParent().resolve("toolchain");
        return Files.isDirectory(toolchain) ? toolchain : null;
    }

    /**
     * {@code [test].include} / {@code [test].exclude} patterns from jeno.toml.
     * Maven's surefire has the same pair; without them a project cannot skip
     * integration-style tests that need a running service.
     */
    static final class Filter {
        final List<String> include;
        final List<String> exclude;
        private final List<java.util.regex.Pattern> includePatterns;
        private final List<java.util.regex.Pattern> excludePatterns;

        Filter(List<String> include, List<String> exclude) {
            this.include = List.copyOf(include);
            this.exclude = List.copyOf(exclude);
            this.includePatterns = compileAll(this.include);
            this.excludePatterns = compileAll(this.exclude);
        }

        private static List<java.util.regex.Pattern> compileAll(List<String> patterns) {
            List<java.util.regex.Pattern> compiled = new ArrayList<>(patterns.size());
            for (String pattern : patterns) {
                StringBuilder regex = new StringBuilder();
                for (char c : pattern.toCharArray()) {
                    regex.append(c == '*' ? ".*"
                            : java.util.regex.Pattern.quote(String.valueOf(c)));
                }
                compiled.add(java.util.regex.Pattern.compile(regex.toString()));
            }
            return List.copyOf(compiled);
        }

        static Filter from(Path projectDir) {
            // ProjectReader owns [test]: patterns arrive typed and closed, so an
            // error in jeno.toml surfaces here instead of silently meaning "run all".
            JenoProject project;
            try {
                project = ProjectReader.parse(Files.readString(projectDir.resolve("jeno.toml")));
            } catch (java.nio.file.NoSuchFileException e) {
                // no manifest at all: build/lock already report that; test unfiltered
                return new Filter(List.of(), List.of());
            } catch (IOException e) {
                // the file is there but cannot be read — silence would run every
                // test and hide why the filters did not apply
                throw new IllegalStateException("cannot read "
                        + projectDir.resolve("jeno.toml") + " — " + e.getMessage(), e);
            }
            return new Filter(project.testInclude(), project.testExclude());
        }

        /** A source path is kept when it matches no exclude and, if includes exist, one include. */
        boolean keeps(String path) {
            String normalized = path.replace('\\', '/');
            String name = Path.of(path).getFileName().toString();
            for (java.util.regex.Pattern pattern : excludePatterns) {
                if (matches(pattern, name) || matches(pattern, normalized)) {
                    return false;
                }
            }
            if (includePatterns.isEmpty()) {
                return true;
            }
            for (java.util.regex.Pattern pattern : includePatterns) {
                if (matches(pattern, name) || matches(pattern, normalized)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean matches(java.util.regex.Pattern pattern, String candidate) {
            return pattern.matcher(candidate).matches();
        }
    }

    /** {@code [java].version} from jeno.toml, or null — the test compile target. */
    private Integer projectJavaVersion() {
        JenoProject project = projectOrNull();
        return project == null ? null : project.javaVersion();
    }

    private JenoProject projectOrNull() {
        if (!projectChecked) {
            projectChecked = true;
            try {
                cachedProject = ProjectReader.parse(
                        Files.readString(projectDir.resolve("jeno.toml")));
            } catch (IOException | RuntimeException e) {
                cachedProject = null;
            }
        }
        return cachedProject;
    }

    private String lockText() throws IOException {
        if (lockText == null) {
            lockText = Files.readString(projectDir.resolve("jeno.lock"));
        }
        return lockText;
    }

    private int lockVersion() {
        try {
            return LockFileReader.version(lockText());
        } catch (IOException e) {
            return LockFile.VERSION;
        }
    }

    private List<LockedArtifact> lock() {
        if (cachedLock == null) {
            try {
                cachedLock = LockFileReader.read(lockText());
            } catch (IOException e) {
                throw new IllegalStateException("cannot read jeno.lock", e);
            }
        }
        return cachedLock;
    }

    private Path runtimeLocation() {
        if (runtimeLocationOverride != null) {
            return runtimeLocationOverride;
        }
        try {
            return Path.of(JenoTest.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI());
        } catch (Exception e) {
            return Path.of("");
        }
    }

    private boolean compile(List<String> sources, String classpath,
                            List<String> processorPath) {
        Path output = projectDir.resolve(TEST_OUTPUT);
        // a stale test-classes tree makes deleted tests run forever: the fork
        // scans whatever is on disk, so `NoClassDefFoundError` from a removed
        // class lingers until someone deletes target/ by hand
        try {
            DistOutput.clear(output);
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot clean " + output + ": " + e.getMessage());
            return false;
        }
        try {
            Files.createDirectories(output);
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot create " + output);
            return false;
        }
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        List<String> command = new ArrayList<>();
        command.add("-d");
        command.add(output.toString());
        command.add("-cp");
        command.add(classpath);
        // annotation processors ride on -processorpath, never the classpath:
        // they are build tools, not something the tests run against
        if (!processorPath.isEmpty()) {
            command.add("-processorpath");
            command.add(ClasspathAssembler.join(processorPath));
        }
        // test code compiles for the same target as the code under test
        Integer javaVersion = projectJavaVersion();
        if (javaVersion != null) {
            command.add("--release");
            command.add(String.valueOf(javaVersion));
        }
        command.addAll(sources);
        int exit = compiler.run(null, null, null, command.toArray(String[]::new));
        if (exit != 0) {
            System.err.println(Ui.errPrefix() + "test compilation failed");
            return false;
        }
        SourceResources.copy(projectDir.resolve("src/test/resources"), output);
        return true;
    }

    private List<String> sources(Path root, Filter filter) {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.walk(root)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".java"))
                    .map(Path::toString)
                    .filter(filter::keeps)
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("cannot walk " + root, e);
        }
    }
}
