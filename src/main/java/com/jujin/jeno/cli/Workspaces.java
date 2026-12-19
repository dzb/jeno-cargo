package com.jujin.jeno.cli;

import com.jujin.freeway.commons.toml.TomlUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.NativeCoordinate;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.project.Requirement;
import com.jujin.jeno.project.SchemaSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * {@code jeno.ws.toml} — the workspace file, read from the nearest directory at
 * or above the project, or from an explicit file named by
 * {@code JENO_WS_FILE} / {@code -Djeno.ws.file}.
 *
 * <pre>
 * [ws]
 * modules = ["libs/core", "apps/web"]
 *
 * [ws.tasks]
 * verify = "jeno test && jeno package"
 * </pre>
 *
 * <p>Paths are relative to the file's directory and are not a topological
 * order — the resolver, not the file, decides who depends on whom. A workspace
 * root is not itself a module: one directory cannot be both.
 *
 * <p>Reading walks up from the project and takes the <em>nearest</em> file, so a
 * nested workspace shadows an outer one. No file means no workspace. The file
 * can be committed and used by CI directly, or generated there with
 * {@code jeno init --ws}.
 */
public final class Workspaces {

    /** The file name every workspace is defined by. */
    public static final String FILE = "jeno.ws.toml";

    /** Environment variable naming an explicit workspace file (CI / custom location). */
    public static final String FILE_ENV = "JENO_WS_FILE";

    /** JVM property equivalent of {@link #FILE_ENV}. */
    public static final String FILE_PROPERTY = "jeno.ws.file";

    /**
     * A parsed workspace: where its file lives, the modules it lists and its
     * optional {@code [ws.tasks]} shell tasks.
     */
    public record Workspace(Path root, Path file, List<Path> modules,
                            Map<String, String> tasks) {
        public Workspace(Path root, Path file, List<Path> modules) {
            this(root, file, modules, Map.of());
        }

        public Workspace {
            modules = List.copyOf(modules);
            tasks = tasks == null ? Map.of()
                    : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(tasks));
        }
    }

    private Workspaces() {}

    /**
     * An explicit workspace file from {@code -Djeno.ws.file} or
     * {@code JENO_WS_FILE}, or null when unset. Relative paths resolve against
     * the current working directory; the workspace root is the file's parent.
     */
    static Path configuredFile() {
        String value = System.getProperty(FILE_PROPERTY);
        if (value == null || value.isBlank()) {
            value = System.getenv(FILE_ENV);
        }
        if (value == null || value.isBlank()) {
            return null;
        }
        return Path.of(value).toAbsolutePath().normalize();
    }

    private static Workspace configuredWorkspace(Path configured) {
        if (!Files.isRegularFile(configured)) {
            throw new WorkspaceException("workspace file " + configured + " (from "
                    + FILE_ENV + "/" + FILE_PROPERTY + ") does not exist");
        }
        Path root = configured.getParent();
        Path realRoot;
        try {
            realRoot = root.toRealPath();
        } catch (IOException e) {
            throw new WorkspaceException("workspace root " + root + " is not a directory");
        }
        return parse(realRoot, configured);
    }

    /**
     * The nearest workspace at or above {@code start}, or empty when there is none.
     *
     * <p>A workspace only owns a project it actually lists. A nested checkout
     * (for example a git worktree created under the outer repository) has its
     * own {@code jeno.toml} and must not inherit the outer workspace's module
     * substitutions just because the outer {@code jeno.ws.toml} is an ancestor.
     * An ancestor workspace that does not list the enclosing project is skipped.
     */
    public static Optional<Workspace> read(Path start) {
        Path dir = start.toAbsolutePath().normalize();
        Path realStart = realPath(dir);
        Path configured = configuredFile();
        if (configured != null) {
            Workspace workspace = configuredWorkspace(configured);
            return belongsTo(workspace, realStart) ? Optional.of(workspace) : Optional.empty();
        }
        while (dir != null) {
            Path file = dir.resolve(FILE);
            if (Files.isRegularFile(file)) {
                Workspace workspace = parse(dir, file);
                if (belongsTo(workspace, realStart)) {
                    return Optional.of(workspace);
                }
            } else {
                Path legacy = dir.resolve(LegacyNames.WORKSPACE);
                if (Files.isRegularFile(legacy)) {
                    throw new LegacyNames.LegacyException(LegacyNames.workspace(dir));
                }
            }
            dir = dir.getParent();
        }
        return Optional.empty();
    }

    /**
     * Whether {@code start} is part of this workspace: the workspace root
     * itself, a directory under one of its listed modules, or a bare directory
     * under the workspace with no nested project of its own. A nested project
     * that the workspace does not list (a worktree checkout, a sample project)
     * is not owned by it.
     */
    private static boolean belongsTo(Workspace workspace, Path start) {
        if (start.equals(workspace.root())) {
            return true;
        }
        if (!start.startsWith(workspace.root())) {
            return false;
        }
        Path project = enclosingProject(start, workspace.root());
        return project == null || workspace.modules().contains(project);
    }

    /** The nearest directory at or below {@code stopAt} that holds a jeno.toml. */
    private static Path enclosingProject(Path start, Path stopAt) {
        Path dir = Files.isDirectory(start) ? start : start.getParent();
        while (dir != null && dir.startsWith(stopAt)) {
            if (Files.isRegularFile(dir.resolve("jeno.toml"))) {
                return realPath(dir);
            }
            if (dir.equals(stopAt)) {
                break;
            }
            dir = dir.getParent();
        }
        return null;
    }

    private static Path realPath(Path dir) {
        try {
            return dir.toRealPath();
        } catch (IOException e) {
            return dir;
        }
    }

    /** The id a module is addressed by, the same convention native artifacts use. */
    public static String moduleId(JenoProject project) {
        return NativeCoordinate.of(project);
    }

    /** The workspace whose root is exactly {@code projectDir}, or empty. */
    public static Optional<Workspace> rootAt(Path projectDir) {
        Path dir = projectDir.toAbsolutePath().normalize();
        Path configured = configuredFile();
        if (configured != null) {
            Workspace workspace = configuredWorkspace(configured);
            if (realPath(dir).equals(workspace.root())) {
                return Optional.of(workspace);
            }
            return Optional.empty();
        }
        Path file = dir.resolve(FILE);
        if (Files.isRegularFile(file)) {
            try {
                Path real = dir.toRealPath();
                return Optional.of(parse(real, file));
            } catch (IOException e) {
                return Optional.empty();
            }
        }
        Path legacy = dir.resolve(LegacyNames.WORKSPACE);
        if (Files.isRegularFile(legacy)) {
            throw new LegacyNames.LegacyException(LegacyNames.workspace(dir));
        }
        // A module directory is not a root: do not walk up and parse the whole
        // enclosing workspace just to discover the root is elsewhere.
        return Optional.empty();
    }

    /**
     * The modules in dependency order: a module that another one declares comes
     * first. Ties are broken by path so the order is stable, not derived from
     * file order — the workspace file deliberately carries no order at all.
     */
    public static List<Path> topological(Workspace workspace) {
        Map<Path, JenoProject> projects = new HashMap<>();
        Map<Path, Set<Path>> edges = new TreeMap<>();
        Map<Path, Integer> indegree = new HashMap<>();
        Map<String, Path> idToModule = new HashMap<>();
        for (Path module : workspace.modules()) {
            JenoProject project = readProject(module, workspace);
            projects.put(module, project);
            edges.put(module, new LinkedHashSet<>());
            indegree.put(module, 0);
            idToModule.put(moduleId(project), module);
        }
        for (Path module : workspace.modules()) {
            for (String id : declaredIds(projects.get(module))) {
                Path dependency = idToModule.get(id);
                if (dependency != null && !dependency.equals(module)
                        && edges.get(dependency).add(module)) {
                    indegree.merge(module, 1, Integer::sum);  // dependency before dependent
                }
            }
        }

        // Kahn's algorithm by dependency layers; within each layer paths stay
        // sorted so the order is stable. O(V+E), not a repeated full scan per
        // module (a 200-module workspace used to be quartic here).
        TreeMap<Path, Boolean> layer = new TreeMap<>();
        for (Map.Entry<Path, Integer> entry : indegree.entrySet()) {
            if (entry.getValue() == 0) {
                layer.put(entry.getKey(), Boolean.TRUE);
            }
        }
        List<Path> ordered = new ArrayList<>(edges.size());
        while (!layer.isEmpty()) {
            List<Path> ready = new ArrayList<>(layer.keySet());
            layer.clear();
            ordered.addAll(ready);
            for (Path module : ready) {
                for (Path dependent : edges.get(module)) {
                    int remaining = indegree.merge(dependent, -1, Integer::sum);
                    if (remaining == 0) {
                        layer.put(dependent, Boolean.TRUE);
                    }
                }
            }
        }
        if (ordered.size() != edges.size()) {
            throw new WorkspaceException("workspace modules form a dependency cycle: "
                    + cycle(edges, new LinkedHashSet<>(ordered), workspace));
        }
        return List.copyOf(ordered);
    }

    /** One cycle, as {@code a -> b -> a}, for the error message. */
    private static String cycle(Map<Path, Set<Path>> edges, Set<Path> placed,
                                Workspace workspace) {
        for (Path start : edges.keySet()) {
            if (placed.contains(start)) {
                continue;
            }
            List<Path> found = new ArrayList<>();
            java.util.Deque<Path> stack = new java.util.ArrayDeque<>();
            if (walkCycle(start, edges, placed, stack, found)) {
                List<String> shown = new ArrayList<>();
                for (Path module : found) {
                    shown.add(display(workspace.root(), module));
                }
                return String.join(" -> ", shown);
            }
        }
        return "(unresolved)";
    }

    private static boolean walkCycle(Path node, Map<Path, Set<Path>> edges, Set<Path> placed,
                                     java.util.Deque<Path> stack, List<Path> found) {
        if (stack.contains(node)) {
            List<Path> slice = new ArrayList<>(stack);
            found.addAll(slice.subList(slice.indexOf(node), slice.size()));
            found.add(node);
            return true;
        }
        stack.addLast(node);
        for (Path next : edges.getOrDefault(node, Set.of())) {
            if (placed.contains(next)) {
                continue;
            }
            if (walkCycle(next, edges, placed, stack, found)) {
                return true;
            }
        }
        stack.removeLast();
        return false;
    }

    /**
     * Module → the modules it directly depends on, derived from declared
     * dependency ids (effective after [replacements]). Used by parallel
     * workspace orchestration to know when a module is ready.
     */
    static Map<Path, Set<Path>> dependencies(Workspace workspace) {
        Map<Path, JenoProject> projects = new HashMap<>();
        Map<String, Path> idToModule = new HashMap<>();
        for (Path module : workspace.modules()) {
            JenoProject project = readProject(module, workspace);
            projects.put(module, project);
            idToModule.put(moduleId(project), module);
        }
        Map<Path, Set<Path>> dependencies = new java.util.LinkedHashMap<>();
        for (Path module : workspace.modules()) {
            Set<Path> deps = new LinkedHashSet<>();
            for (String id : declaredIds(projects.get(module))) {
                Path dependency = idToModule.get(id);
                if (dependency != null && !dependency.equals(module)) {
                    deps.add(dependency);
                }
            }
            dependencies.put(module, deps);
        }
        return dependencies;
    }

    private static List<String> declaredIds(JenoProject project) {
        List<String> ids = new ArrayList<>();
        for (Requirement requirement : project.requirements()) {
            ids.add(project.effective(requirement).id());
        }
        for (Requirement requirement : project.devRequirements()) {
            ids.add(project.effective(requirement).id());
        }
        for (Requirement requirement : project.processorRequirements()) {
            ids.add(project.effective(requirement).id());
        }
        return ids;
    }

    private static JenoProject readProject(Path module, Workspace workspace) {
        return readProject(workspace.root(), module);
    }

    private static JenoProject readProject(Path root, Path module) {
        String legacy = ProjectFiles.legacyProblem(module);
        if (legacy != null) {
            throw new LegacyNames.LegacyException(legacy);
        }
        try {
            return ProjectReader.parse(Files.readString(module.resolve("jeno.toml")));
        } catch (IOException | RuntimeException e) {
            throw new WorkspaceException("cannot read " + display(root, module)
                    + "/jeno.toml — " + e.getMessage());
        }
    }

    /** {@code file:line:column: } — the prefix every workspace schema error carries. */
    private static String at(Path file, SchemaSource.Site site) {
        return site == null ? file + ": "
                : file + ":" + site.line() + ":" + site.column() + ": ";
    }

    /** A module path as the workspace file spells it: relative, forward slashes. */
    static String display(Path root, Path module) {
        try {
            return root.relativize(module).toString().replace('\\', '/');
        } catch (IllegalArgumentException differentRoot) {
            // A module on another drive has no relative spelling; keep a stable one.
            return module.toString().replace('\\', '/');
        }
    }

    /** Parses one file; {@code root} is the directory it lives in. */
    public static Workspace parse(Path root, Path file) {
        String text;
        try {
            text = Files.readString(file);
        } catch (IOException e) {
            throw new WorkspaceException("cannot read " + file + " — " + e.getMessage());
        }
        Map<String, Object> document;
        try {
            document = TomlUtils.parse(text);
        } catch (RuntimeException e) {
            throw new WorkspaceException(at(file, null) + e.getMessage());
        }
        SchemaSource source = SchemaSource.scan(text);

        for (String section : document.keySet()) {
            if (!section.equals("ws")) {
                throw new WorkspaceException(at(file, source.section(section))
                        + "unknown section [" + section + "] — a workspace file holds [ws] only");
            }
        }
        Object section = document.get("ws");
        if (!(section instanceof Map<?, ?> table)) {
            throw new WorkspaceException(at(file, null) + "[ws] is required");
        }
        for (Object key : table.keySet()) {
            if (!key.equals("modules") && !key.equals("tasks")) {
                throw new WorkspaceException(at(file, source.key("ws", String.valueOf(key)))
                        + "[ws]." + key + " is not a key — allowed: modules, tasks");
            }
        }
        Map<String, String> tasks = new LinkedHashMap<>();
        Object taskValue = table.get("tasks");
        if (taskValue != null) {
            SchemaSource.Site tasksSite = source.key("ws", "tasks");
            if (!(taskValue instanceof Map<?, ?> taskTable)) {
                throw new WorkspaceException(at(file, tasksSite)
                        + "[ws.tasks] must be a table of task = \"command\" strings");
            }
            for (Map.Entry<?, ?> task : taskTable.entrySet()) {
                String name = String.valueOf(task.getKey());
                SchemaSource.Site site = source.key("ws.tasks", name);
                if (name.isBlank() || name.chars().anyMatch(Character::isISOControl)) {
                    throw new WorkspaceException(at(file, site == null ? tasksSite : site)
                            + "[ws.tasks] task name '" + name
                            + "' must not be blank or contain control characters");
                }
                if (!(task.getValue() instanceof String command) || command.isBlank()) {
                    throw new WorkspaceException(at(file, site == null ? tasksSite : site)
                            + "[ws.tasks]." + name + " must be a non-blank command string");
                }
                tasks.put(name, command);
            }
        }
        SchemaSource.Site modulesSite = source.key("ws", "modules");
        Object listed = table.get("modules");
        if (!(listed instanceof List<?> entries)) {
            throw new WorkspaceException(at(file, modulesSite)
                    + "[ws].modules must be an array of paths");
        }
        if (entries.isEmpty()) {
            throw new WorkspaceException(at(file, modulesSite)
                    + "[ws].modules must not be empty");
        }

        Path rootReal;
        try {
            rootReal = root.toRealPath();
        } catch (IOException e) {
            throw new WorkspaceException("the workspace root " + root + " is not a directory");
        }
        if (Files.isRegularFile(root.resolve("jeno.toml"))) {
            throw new WorkspaceException("the workspace root " + root
                    + " is also a module (it has jeno.toml) — a directory cannot be both");
        }

        Set<Path> seen = new LinkedHashSet<>();
        List<Path> modules = new ArrayList<>();
        List<String> declared = new ArrayList<>();
        Path normalizedRoot = root.toAbsolutePath().normalize();
        for (Object entry : entries) {
            if (!(entry instanceof String modulePath) || modulePath.isBlank()) {
                throw new WorkspaceException(at(file, modulesSite)
                        + "[ws].modules entries must be non-blank strings");
            }
            declared.add(modulePath);
            Path module = normalizedRoot.resolve(modulePath).normalize();
            if (!module.startsWith(normalizedRoot)) {
                throw new WorkspaceException(at(file, modulesSite)
                        + "module '" + modulePath + "' must stay inside the workspace root "
                        + root);
            }
            if (!Files.isDirectory(module)) {
                throw new WorkspaceException(at(file, modulesSite)
                        + "module '" + modulePath + "' does not exist under " + root);
            }
            if (!Files.isRegularFile(module.resolve("jeno.toml"))) {
                if (Files.isRegularFile(module.resolve(LegacyNames.MANIFEST))) {
                    throw new LegacyNames.LegacyException(LegacyNames.manifest(module));
                }
                throw new WorkspaceException(at(file, modulesSite)
                        + "module '" + modulePath + "' has no jeno.toml");
            }
            Path real;
            try {
                real = module.toRealPath();
            } catch (IOException e) {
                throw new WorkspaceException(at(file, modulesSite)
                        + "module '" + modulePath + "' cannot be resolved");
            }
            if (!real.startsWith(rootReal)) {
                throw new WorkspaceException(at(file, modulesSite)
                        + "module '" + modulePath + "' resolves outside the workspace root "
                        + root);
            }
            if (!seen.add(real)) {
                throw new WorkspaceException(at(file, modulesSite)
                        + "modules " + declared + " name the same directory twice (" + real + ")");
            }
            modules.add(real);
        }

        // Two modules claiming one id make every replacement and every root
        // orchestration ambiguous, so the file is rejected the moment it is read
        // — not only when a classpath happens to ask about that id.
        Map<String, Path> byId = new java.util.LinkedHashMap<>();
        for (Path module : modules) {
            String id = moduleId(readProject(rootReal, module));
            Path previous = byId.putIfAbsent(id, module);
            if (previous != null) {
                throw new WorkspaceException(at(file, modulesSite) + "two modules claim '"
                        + id + "': " + display(rootReal, previous) + " and "
                        + display(rootReal, module));
            }
        }
        return new Workspace(rootReal, file, List.copyOf(modules), tasks);
    }

    /** A workspace file that cannot be read or does not make sense. */
    public static class WorkspaceException extends RuntimeException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;
        WorkspaceException(String message) {
            super(message);
        }
    }

    /** A {@code --module} argument the user has to fix — a usage error, not a file error. */
    public static final class UsageException extends WorkspaceException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;
        UsageException(String message) {
            super(message);
        }
    }
}
