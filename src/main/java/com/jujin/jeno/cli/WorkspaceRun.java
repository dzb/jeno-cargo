package com.jujin.jeno.cli;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Root-directory orchestration for the verbs that make sense across a whole
 * workspace: each module is run in dependency order, under its own header, so
 * the same command in the root means "all of them" and in a module means "just
 * this one".
 *
 * <p>Not a transaction: a module that succeeded keeps its output even if a later
 * one fails. Build-like verbs stop at the first failure (the next module would
 * only build on top of broken ground); test and clean keep going and report who
 * failed, because their results are independent.
 *
 * <p>A module dir is never a workspace root, so instantiating the same command
 * there cannot re-enter orchestration — the child runs the ordinary single-project
 * path.
 */
final class WorkspaceRun {

    /** Runs the verb for one module; returns the exit code the module reported. */
    interface Child {
        int run(Path moduleDir, List<String> args);
    }

    /** The root's workspace, the selected module (null = all), cleaned args and job count. */
    record Run(Workspaces.Workspace workspace, Path module, List<String> args, int jobs) {}

    private WorkspaceRun() {}

    /** The workspace if {@code projectDir} is its root, else null. */
    static Run root(Path projectDir, List<String> args) {
        return root(projectDir, args, false);
    }

    /**
     * @param stopAtFirstPositional for {@code run}: the first argument that is not
     *        a flag is the target, and everything from it on belongs to the
     *        program — a {@code --module} after it must not be consumed here.
     */
    static Run root(Path projectDir, List<String> args, boolean stopAtFirstPositional) {
        var workspace = Workspaces.rootAt(projectDir).orElse(null);
        if (workspace == null) {
            return null;
        }
        String requested = null;
        int jobs = 1;
        List<String> rest = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("--module")) {
                if (i + 1 >= args.size() || args.get(i + 1).isBlank()
                        || args.get(i + 1).startsWith("-")) {
                    throw new Workspaces.UsageException("--module needs a module path");
                }
                if (requested != null) {
                    throw new Workspaces.UsageException("--module may be given only once");
                }
                requested = args.get(++i);
            } else if (arg.startsWith("--module=")) {
                String value = arg.substring("--module=".length());
                if (value.isBlank()) {
                    throw new Workspaces.UsageException("--module needs a module path");
                }
                if (requested != null) {
                    throw new Workspaces.UsageException("--module may be given only once");
                }
                requested = value;
            } else if (arg.equals("--jobs") || arg.equals("-j")) {
                if (i + 1 >= args.size() || args.get(i + 1).isBlank()) {
                    throw new Workspaces.UsageException(arg + " needs a number between 1 and 64");
                }
                jobs = parseJobs(args.get(++i));
            } else if (arg.startsWith("--jobs=")) {
                jobs = parseJobs(arg.substring("--jobs=".length()));
            } else if (arg.startsWith("-j") && arg.length() > 2) {
                jobs = parseJobs(arg.substring(2));
            } else if (stopAtFirstPositional && !arg.startsWith("-")) {
                rest.addAll(args.subList(i, args.size()));
                break;
            } else {
                rest.add(arg);
            }
        }
        return new Run(workspace, requested == null ? null
                : module(workspace, requested), List.copyOf(rest), jobs);
    }

    private static int parseJobs(String value) {
        int jobs;
        try {
            jobs = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new Workspaces.UsageException("--jobs needs a number between 1 and 64, got '"
                    + value + "'");
        }
        if (jobs < 1 || jobs > 64) {
            throw new Workspaces.UsageException("--jobs must be between 1 and 64, got " + jobs);
        }
        return jobs;
    }

    static boolean hasJobsOption(List<String> args) {
        for (String arg : args) {
            if (arg.equals("--jobs") || arg.equals("-j")
                    || arg.startsWith("--jobs=")
                    || (arg.startsWith("-j") && arg.length() > 2)) {
                return true;
            }
        }
        return false;
    }

    /** The module named by {@code --module}, checked against the workspace's list. */
    static Path module(Workspaces.Workspace workspace, String requested) {
        Path candidate = workspace.root().resolve(requested).normalize();
        Path real;
        try {
            real = candidate.toRealPath();
        } catch (java.io.IOException e) {
            throw new Workspaces.UsageException("'" + requested + "' is not a module of this"
                    + " workspace — known: " + known(workspace));
        }
        for (Path module : workspace.modules()) {
            if (module.equals(real)) {
                return module;
            }
        }
        throw new Workspaces.UsageException("'" + requested + "' is not a module of this"
                + " workspace — known: " + known(workspace));
    }

    private static String known(Workspaces.Workspace workspace) {
        List<String> names = new ArrayList<>();
        for (Path module : workspace.modules()) {
            names.add(Workspaces.display(workspace.root(), module));
        }
        return String.join(", ", names);
    }

    /**
     * Runs a build-like verb across the workspace. Returns null when this
     * directory is not a workspace root, so the caller keeps its usual path.
     */
    static Integer orchestrate(Path projectDir, List<String> args, String label,
                               boolean keepGoing, Child child) {
        Run run;
        try {
            run = root(projectDir, args);
        } catch (Workspaces.UsageException e) {
            return usage(e.getMessage());
        } catch (Workspaces.WorkspaceException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 1;
        }
        if (run == null) {
            if (namesModule(args)) {
                System.err.println(Ui.errPrefix() + "--module is only used at a workspace root");
                return 2;
            }
            if (hasJobsOption(args)) {
                System.err.println(Ui.errPrefix() + "--jobs is only used at a workspace root");
                return 2;
            }
            return null;
        }
        List<Path> modules;
        try {
            modules = run.module() != null
                    ? List.of(run.module())
                    : Workspaces.topological(run.workspace());
        } catch (Workspaces.WorkspaceException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 1;
        }
        return Substitutions.withWorkspace(run.workspace(), () -> {
            if (run.jobs() > 1 && run.module() == null && modules.size() > 1) {
                return orchestrateParallel(run.workspace(), modules, run.args(), label,
                        keepGoing, child, run.jobs());
            }
            List<String> failed = new ArrayList<>();
            int passed = 0;
            for (Path module : modules) {
                String name = Workspaces.display(run.workspace().root(), module);
                System.out.println(name);
                int code;
                try {
                    code = withIndentedOutput(() -> inModule(module,
                            () -> child.run(module, run.args())));
                } catch (ShutdownAfterBuildOutput e) {
                    throw e;  // the process is about to exit on purpose
                } catch (RuntimeException e) {
                    System.err.println(Ui.errPrefix() + e.getMessage());
                    code = 1;
                }
                if (code == 0) {
                    passed++;
                    continue;
                }
                failed.add(name);
                if (!keepGoing) {
                    System.out.println(label + ": " + passed + ", failed: " + failed.size());
                    return code;
                }
            }
            System.out.println(label + ": " + passed + ", failed: " + failed.size());
            if (!failed.isEmpty()) {
                System.out.println("failed modules: " + String.join(", ", failed));
                return 1;
            }
            return 0;
        });
    }

    /**
     * Runs independent modules concurrently up to {@code jobs} worker threads,
     * honoring the dependency DAG. Module stdout is captured per worker thread
     * and printed as one header+block when the module finishes.
     */
    private static int orchestrateParallel(Workspaces.Workspace workspace, List<Path> modules,
                                           List<String> args, String label, boolean keepGoing,
                                           Child child, int jobs) {
        Map<Path, Set<Path>> dependencies = Workspaces.dependencies(workspace);
        Map<Path, List<Path>> dependents = new java.util.LinkedHashMap<>();
        for (Path module : modules) {
            dependents.put(module, new ArrayList<>());
        }
        for (Path module : modules) {
            for (Path dependency : dependencies.getOrDefault(module, Set.of())) {
                if (dependents.containsKey(dependency)) {
                    dependents.get(dependency).add(module);
                }
            }
        }
        Map<Path, Integer> remaining = new java.util.LinkedHashMap<>();
        for (Path module : modules) {
            remaining.put(module, dependencies.getOrDefault(module, Set.of()).size());
        }
        PrintStream originalOut = System.out;
        ThreadOutput threadOutput = new ThreadOutput(originalOut);
        PrintStream routed = new PrintStream(threadOutput, true, StandardCharsets.UTF_8);
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(Math.min(jobs, modules.size()));
        java.util.concurrent.CompletionService<Outcome> completion =
                new java.util.concurrent.ExecutorCompletionService<>(pool);
        Map<java.util.concurrent.Future<Outcome>, Path> futureModules =
                new java.util.HashMap<>();
        System.setOut(routed);
        try {
            Set<Path> submitted = new HashSet<>();
            int inFlight = 0;
            int passed = 0;
            List<String> failed = new ArrayList<>();
            int firstFailureCode = 0;
            boolean stopped = false;
            while (true) {
                if (!stopped) {
                    for (Path module : modules) {
                        if (!submitted.contains(module) && remaining.get(module) == 0) {
                            submitted.add(module);
                            inFlight++;
                            var future = completion.submit(() -> runParallelModule(module,
                                    workspace, args, child, threadOutput));
                            futureModules.put(future, module);
                        }
                    }
                }
                if (inFlight == 0) {
                    break;
                }
                java.util.concurrent.Future<Outcome> future;
                try {
                    future = completion.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return 1;
                }
                inFlight--;
                Outcome outcome;
                try {
                    outcome = future.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return 1;
                } catch (java.util.concurrent.ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof ShutdownAfterBuildOutput shutdown) {
                        throw shutdown;
                    }
                    System.err.println(Ui.errPrefix() + (cause == null
                            ? "module failed" : String.valueOf(cause.getMessage())));
                    outcome = new Outcome(futureModules.get(future), 1, "");
                }
                printModuleOutput(originalOut, workspace.root(), outcome.module(), outcome.output());
                if (outcome.code() == 0) {
                    passed++;
                } else {
                    failed.add(Workspaces.display(workspace.root(), outcome.module()));
                    if (firstFailureCode == 0) {
                        firstFailureCode = outcome.code();
                    }
                    if (!keepGoing) {
                        stopped = true;
                    }
                }
                for (Path dependent : dependents.getOrDefault(outcome.module(), List.of())) {
                    remaining.merge(dependent, -1, Integer::sum);
                }
            }
            originalOut.println(label + ": " + passed + ", failed: " + failed.size());
            originalOut.flush();
            if (!failed.isEmpty()) {
                originalOut.println("failed modules: " + String.join(", ", failed));
                originalOut.flush();
                return keepGoing ? 1 : firstFailureCode;
            }
            return 0;
        } finally {
            System.setOut(originalOut);
            pool.shutdownNow();
            routed.close();
        }
    }

    private record Outcome(Path module, int code, String output) {}

    private static Outcome runParallelModule(Path module, Workspaces.Workspace workspace,
                                             List<String> args, Child child,
                                             ThreadOutput threadOutput) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        threadOutput.capture(buffer);
        int code;
        try {
            code = Substitutions.withWorkspace(workspace,
                    () -> inModule(module, () -> child.run(module, args)));
        } catch (ShutdownAfterBuildOutput shutdown) {
            throw shutdown;
        } catch (RuntimeException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            code = 1;
        } finally {
            System.out.flush();
            threadOutput.release();
        }
        return new Outcome(module, code,
                buffer.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
    }

    private static void printModuleOutput(PrintStream out, Path root, Path module, String text) {
        synchronized (out) {
            out.println(Workspaces.display(root, module));
            if (text.endsWith("\n")) {
                text = text.substring(0, text.length() - 1);
            }
            for (String line : text.split("\n", -1)) {
                out.println(line.isEmpty() ? "" : "  " + line);
            }
            out.flush();
        }
    }

    /** Routes writes to a per-thread capture buffer when one is installed. */
    private static final class ThreadOutput extends java.io.OutputStream {
        private final PrintStream original;
        private final ThreadLocal<ByteArrayOutputStream> current = new ThreadLocal<>();

        ThreadOutput(PrintStream original) {
            this.original = original;
        }

        void capture(ByteArrayOutputStream buffer) {
            current.set(buffer);
        }

        void release() {
            current.remove();
        }

        @Override
        public void write(int b) throws java.io.IOException {
            ByteArrayOutputStream buffer = current.get();
            if (buffer != null) {
                buffer.write(b);
            } else {
                original.write(b);
            }
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
            ByteArrayOutputStream buffer = current.get();
            if (buffer != null) {
                buffer.write(bytes, offset, length);
            } else {
                original.write(bytes, offset, length);
            }
        }

        @Override
        public void flush() throws java.io.IOException {
            if (current.get() == null) {
                original.flush();
            }
        }
    }

    /**
     * A verb that needs one module (add/remove/run/info/tree/why/classpath).
     * Returns null when this directory is not a workspace root.
     */
    static Integer requireModule(Path projectDir, List<String> args, Child child) {
        return requireModule(projectDir, args, false, child);
    }

    static Integer requireModule(Path projectDir, List<String> args,
                                 boolean stopAtFirstPositional, Child child) {
        return requireModule(projectDir, args, stopAtFirstPositional, child, null);
    }

    /** JSON-aware variant: selector failures become structured documents, not bare stderr. */
    static Integer requireModuleJson(String command, Path projectDir, List<String> args,
                                     Child child) {
        return requireModule(projectDir, args, false, child, command);
    }

    static Integer requireModuleJson(String command, Path projectDir, List<String> args,
                                     boolean stopAtFirstPositional, Child child) {
        return requireModule(projectDir, args, stopAtFirstPositional, child, command);
    }

    private static Integer requireModule(Path projectDir, List<String> args,
                                         boolean stopAtFirstPositional, Child child,
                                         String jsonCommand) {
        boolean json = jsonCommand != null;
        boolean namesModule = namesModuleInPrefix(args, stopAtFirstPositional);
        if (!namesModule && Workspaces.rootAt(projectDir).isEmpty()) {
            return null;  // ordinary single-project invocation
        }
        if (!namesModule) {
            String message = "this directory is a workspace root — say which module:"
                    + " --module <path>";
            if (json) {
                JsonResult.error(jsonCommand, 2, "MODULE_REQUIRED", message).emit(2);
            } else {
                System.err.println(Ui.errPrefix() + message);
            }
            return 2;
        }
        Run run;
        try {
            run = root(projectDir, args, stopAtFirstPositional);
        } catch (Workspaces.UsageException e) {
            if (json) {
                JsonResult.error(jsonCommand, 2, "USAGE", e.getMessage()).emit(2);
                return 2;
            }
            return usage(e.getMessage());
        } catch (Workspaces.WorkspaceException e) {
            if (json) {
                JsonResult.error(jsonCommand, 1, "WORKSPACE_INVALID", e.getMessage()).emit(1);
                return 1;
            }
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 1;
        }
        if (run == null) {
            String message = "--module is only used at a workspace root";
            if (json) {
                JsonResult.error(jsonCommand, 2, "MODULE_WITHOUT_WORKSPACE", message).emit(2);
            } else {
                System.err.println(Ui.errPrefix() + message);
            }
            return 2;
        }
        return Substitutions.withWorkspace(run.workspace(),
                () -> inModule(run.module(), () -> child.run(run.module(), run.args())));
    }

    /** Whether the argument list names a module at all ({@code --module} / {@code =}). */
    private static boolean namesModule(List<String> args) {
        return args.stream()
                .anyMatch(arg -> arg.equals("--module") || arg.startsWith("--module="));
    }

    /**
     * For {@code run}, only the prefix before the target is jeno's: a
     * {@code --module} after the target belongs to the program.
     */
    private static boolean namesModuleInPrefix(List<String> args, boolean stopAtFirstPositional) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("--module") || arg.startsWith("--module=")) {
                return true;
            }
            if (stopAtFirstPositional && !arg.startsWith("-")) {
                return false;
            }
        }
        return false;
    }

    /**
     * Runs one module with the process pointed at it: a relative {@code local:}
     * repository or a relative {@code file:} lock row means "relative to this
     * module", exactly as it does when the module is the working directory.
     * The previous root is restored even when the command throws.
     */
    static <T> T withProjectRoot(Path module, java.util.function.Supplier<T> body) {
        return com.jujin.jeno.resolve.ArtifactLocations.withProjectRoot(module, body);
    }

    static int inModule(Path module, java.util.function.IntSupplier body) {
        return withProjectRoot(module, body::getAsInt);
    }

    private static int usage(String message) {
        System.err.println(Ui.errPrefix() + message);
        return 2;
    }

    /** Runs the child with its stdout captured, then prints it indented under its header. */
    private static int withIndentedOutput(java.util.function.IntSupplier body) {
        PrintStream original = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        PrintStream capture = new PrintStream(buffer, true, StandardCharsets.UTF_8);
        try {
            System.setOut(capture);
            return body.getAsInt();
        } finally {
            // Flush before restoring/reading: a child that omitted the final
            // newline still has its last characters buffered in PrintStream.
            capture.flush();
            System.setOut(original);
            capture.close();
            // A child module prints through System.out, which uses the platform
            // line separator; normalize CRLF before splitting so Windows does
            // not get a stray carriage return doubled into every indented line.
            String text = buffer.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
            if (text.endsWith("\n")) {
                text = text.substring(0, text.length() - 1);
            }
            for (String line : text.split("\n", -1)) {
                System.out.println(line.isEmpty() ? "" : "  " + line);
            }
        }
    }
}
