package com.jujin.jeno.cli;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.jeno.pom.PomSource;
import com.jujin.jeno.project.DescriptorSource;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.project.Requirement;
import com.jujin.jeno.resolve.ResolvedGraph;
import com.jujin.jeno.store.ArtifactStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code jeno why &lt;id&gt;}: every introduction path of one artifact — the
 * "who pulled this in" answer that turns a depth-budget breach or a version
 * surprise into a readable decision (DESIGN.md §4.2's review moment).
 */
public final class WhyCommand implements Command {

    private final ArtifactStore store;
    private final PomSource pomSource;
    private final DescriptorSource descriptorSource;
    private final Path projectDir;

    @Inject
    public WhyCommand(ArtifactStore store, PomSource pomSource,
                      DescriptorSource descriptorSource, Path projectDir) {
        this.store = store;
        this.pomSource = pomSource;
        this.descriptorSource = descriptorSource;
        this.projectDir = projectDir;
    }

    @Override
    public String name() {
        return "why";
    }

    @Override
    public String summary() {
        return "every path that introduces one artifact";
    }
    @Override
    public String help() {
        return """
               paths print as id@version chains. A transition carried by an
               explicit [deps-api] edge prints as '--api->'; an id named in
               [overrides] carries ', pinned'; an artifact that entered through
               [replacements] carries ', replaced'. JSON keeps paths[][] and adds
               pathEdges[][] with {from,to,api} for each transition; artifact
               carries booleans pinned and replaced.""";
    }

    @Override
    public String usage() {
        return "<id>";
    }


    @Override
    public Command.Category category() {
        return Command.Category.INSPECT;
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
                .writes(CommandCapabilities.WriteScope.CACHE)
                .workspace(CommandCapabilities.WorkspaceMode.MODULE)
                .build();
    }

    @Override
    public String terminatedOptionMessage(List<String> args, String arg) {
        return "unknown why option '" + arg + "' — why takes exactly one id";
    }

    @Override
    public int execute(List<String> args) {
        ProjectFiles.rejectLegacy(projectDir);
        boolean json = args.contains("--json");
        if (json && Workspaces.rootAt(projectDir).isPresent() && !hasModuleOption(args)) {
            JsonResult.error("why", 2, "MODULE_REQUIRED",
                    "this directory is a workspace root — say which module: --module <path>")
                    .emit(2);
            return 2;
        }
        WorkspaceRun.Child route = (dir, rest) ->
                new WhyCommand(store, pomSource, descriptorSource, dir).execute(rest);
        Integer workspace = json
                ? WorkspaceRun.requireModuleJson("why", projectDir, args, route)
                : WorkspaceRun.requireModule(projectDir, args, route);
        if (workspace != null) {
            return workspace;
        }

        String target = null;
        for (String arg : args) {
            if (arg.equals("--json")) {
                continue;
            }
            if (arg.startsWith("-") && arg.length() > 1) {
                String message = "unknown why option '" + arg
                        + "' — why takes exactly one id";
                if (json) {
                    JsonResult.error("why", 2, "USAGE", message).emit(2);
                } else {
                    System.err.println(Ui.errPrefix() + message);
                }
                return 2;
            }
            if (target != null) {
                String message = "why takes exactly one id — got '" + arg + "'";
                if (json) {
                    JsonResult.error("why", 2, "USAGE", message).emit(2);
                } else {
                    System.err.println(Ui.errPrefix() + message);
                }
                return 2;
            }
            target = arg;
        }
        if (target == null) {
            String message = "why needs an id — jeno why <group:artifact> (or a name)";
            if (json) {
                JsonResult.error("why", 2, "USAGE", message).emit(2);
            } else {
                System.err.println(Ui.errPrefix() + message);
            }
            return 2;
        }

        final String wanted = target;
        JenoProject project;
        try {
            project = ProjectReader.parse(Files.readString(projectDir.resolve("jeno.toml")));
        } catch (IOException e) {
            String message = "no jeno.toml in " + projectDir + " — run jeno init to create one";
            if (json) {
                JsonResult.error("why", 1, "MANIFEST_MISSING", message).emit(1);
            } else {
                System.err.println(Ui.errPrefix() + message);
            }
            return 1;
        } catch (LegacyNames.LegacyException e) {
            throw e;
        } catch (RuntimeException e) {
            String message = "jeno.toml is invalid — " + e.getMessage();
            if (json) {
                JsonResult.error("why", 1, "MANIFEST_INVALID", message).emit(1);
            } else {
                System.err.println(Ui.errPrefix() + message);
            }
            return 1;
        }
        ResolvedGraph graph;
        try {
            graph = LockedGraphView.graph(projectDir, project, pomSource, descriptorSource);
        } catch (LockedGraphView.OutOfDateException e) {
            if (json) {
                JsonResult.error("why", 1, "LOCK_STALE", e.getMessage()).emit(1);
            } else {
                System.err.println(Ui.errPrefix() + e.getMessage());
            }
            return 1;
        } catch (LegacyNames.LegacyException e) {
            throw e;
        } catch (RuntimeException e) {
            String message = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            if (json) {
                JsonResult.error("why", 1, "RESOLVE_FAILED", message).emit(1);
            } else {
                System.err.println(Ui.errPrefix() + message);
            }
            return 1;
        }
        Substitutions substitutions = Substitutions.forProject(projectDir);

        ResolvedGraph.ResolvedArtifact artifact = graph.artifacts().stream()
                .filter(a -> a.id().equals(wanted))
                .findFirst()
                .orElse(null);
        if (artifact == null) {
            Requirement replacement = project.replacementFor(target);
            if (json) {
                JsonResult result = JsonResult.start("why")
                        .workspace(projectDir, "single")
                        .put("found", false)
                        .put("target", target);
                if (replacement != null) {
                    result.put("replacedBy", replacement.id());
                }
                result.emit(0);
                return 0;
            }
            if (replacement != null) {
                System.out.println("'" + target + "' is not in the graph — it was replaced by '"
                        + replacement.id() + "'");
            } else {
                System.out.println("'" + target + "' is not in the graph — it is not declared "
                        + "and no dependency pulls it");
            }
            return 0;
        }

        List<TracedPath> paths = paths(graph, target, project);
        Set<String> replacedFrom = graph.replacedFrom().getOrDefault(artifact.id(), Set.of());
        if (json) {
            JsonObject identity = JsonUtils.object();
            identity.put("id", artifact.id());
            identity.put("version", artifact.version());
            identity.put("depth", artifact.depth());
            identity.put("declared", artifact.declared());
            identity.put("scope", artifact.scope().name()
                    .toLowerCase(java.util.Locale.ROOT));
            identity.put("api", artifact.api());
            identity.put("pinned", project.overrides().containsKey(artifact.id()));
            identity.put("replaced", !replacedFrom.isEmpty());
            if (!replacedFrom.isEmpty()) {
                JsonArray from = JsonUtils.array();
                replacedFrom.stream().sorted().forEach(from::add);
                identity.put("replacedFrom", from);
            }
            identity.put("marker", substitutions.marker(artifact.id()));
            JsonArray pathsJson = JsonUtils.array();
            JsonArray pathEdgesJson = JsonUtils.array();
            for (TracedPath path : paths) {
                JsonArray one = JsonUtils.array();
                path.nodes().forEach(one::add);
                pathsJson.add(one);
                JsonArray edges = JsonUtils.array();
                for (int i = 1; i < path.nodes().size(); i++) {
                    JsonObject edge = JsonUtils.object();
                    edge.put("from", path.nodes().get(i - 1));
                    edge.put("to", path.nodes().get(i));
                    edge.put("api", path.apiEdges().get(i - 1));
                    edges.add(edge);
                }
                pathEdgesJson.add(edges);
            }
            JsonResult.start("why")
                    .workspace(projectDir, "single")
                    .put("found", true)
                    .put("artifact", identity)
                    .put("paths", pathsJson)
                    .put("pathEdges", pathEdgesJson)
                    .put("introductionPaths", paths.size())
                    .emit(0);
            return 0;
        }

        System.out.println(target + "@" + artifact.version() + " — depth " + artifact.depth()
                + (artifact.declared() ? ", declared directly" : "")
                + (artifact.api() ? ", api" : "")
                + (project.overrides().containsKey(artifact.id()) ? ", pinned" : "")
                + (!replacedFrom.isEmpty() ? ", replaced" : "")
                + substitutions.marker(artifact.id()));
        if (paths.isEmpty()) {
            System.out.println("  (declared: the root of its own path)");
            return 0;
        }
        for (TracedPath path : paths) {
            StringBuilder line = new StringBuilder("  via ");
            for (int i = 0; i < path.nodes().size(); i++) {
                if (i > 0) {
                    line.append(path.apiEdges().get(i - 1) ? " --api-> " : " -> ");
                }
                line.append(path.nodes().get(i));
            }
            System.out.println(line);
        }
        if (paths.size() > 1) {
            System.out.println(paths.size() + " introduction paths; the depth budget counts "
                    + "the longest");
        }
        return 0;
    }

    /** One path plus whether each transition is an explicit API edge. */
    private record TracedPath(List<String> nodes, List<Boolean> apiEdges) {}

    /**
     * A dense graph can have exponentially many simple paths; refuse to
     * allocate unbounded output and point at the smaller diagnostic instead.
     */
    private static final int MAX_PATHS = 10_000;

    /** Every simple path from a declared root (main, dev or processor) to {@code target}. */
    private static List<TracedPath> paths(ResolvedGraph graph, String target, JenoProject project) {
        Map<String, ResolvedGraph.ResolvedArtifact> byId = new java.util.HashMap<>();
        for (ResolvedGraph.ResolvedArtifact artifact : graph.artifacts()) {
            byId.put(artifact.id(), artifact);
        }
        java.util.Set<String> rootIds = new java.util.LinkedHashSet<>();
        for (com.jujin.jeno.project.Requirement requirement : project.requirements()) {
            rootIds.add(project.effective(requirement).id());
        }
        for (com.jujin.jeno.project.Requirement requirement : project.devRequirements()) {
            rootIds.add(project.effective(requirement).id());
        }
        for (com.jujin.jeno.project.Requirement requirement : project.processorRequirements()) {
            rootIds.add(project.effective(requirement).id());
        }
        List<TracedPath> found = new ArrayList<>();
        for (String rootId : rootIds) {
            ResolvedGraph.ResolvedArtifact root = byId.get(rootId);
            if (root == null) {
                continue;
            }
            List<String> rootPath = List.of(display(root));
            if (root.id().equals(target)) {
                found.add(new TracedPath(rootPath, List.of()));
                continue;
            }
            java.util.Set<String> onPath = new java.util.HashSet<>();
            onPath.add(root.id());
            collect(byId, root.id(), target, graph.edges(), graph.apiEdges(), rootPath,
                    new ArrayList<>(), found, Math.max(1, graph.artifacts().size() + 1),
                    onPath);
        }
        return found;
    }

    private static void collect(Map<String, ResolvedGraph.ResolvedArtifact> byId,
                                String current, String target,
                                Map<String, List<String>> edges,
                                Map<String, Set<String>> apiEdges,
                                List<String> path, List<Boolean> pathApiEdges,
                                List<TracedPath> found, int budget,
                                Set<String> onPath) {
        if (budget <= 0) {
            return;  // defensive: a graph that deep has already failed the budget
        }
        for (String child : edges.getOrDefault(current, List.of())) {
            ResolvedGraph.ResolvedArtifact childArtifact = byId.get(child);
            String childDisplay = childArtifact == null ? child : display(childArtifact);
            List<String> next = new ArrayList<>(path);
            next.add(childDisplay);
            List<Boolean> nextApiEdges = new ArrayList<>(pathApiEdges);
            nextApiEdges.add(apiEdges.getOrDefault(current, Set.of()).contains(child));
            if (!onPath.add(child)) {
                continue;  // a cycle cannot be on a simple path to the target
            }
            if (child.equals(target)) {
                if (found.size() >= MAX_PATHS) {
                    throw new IllegalStateException("more than " + MAX_PATHS
                            + " introduction paths lead to '" + target
                            + "' — use jeno tree or [overrides] to narrow the graph");
                }
                found.add(new TracedPath(List.copyOf(next), List.copyOf(nextApiEdges)));
                onPath.remove(child);
                continue;
            }
            collect(byId, child, target, edges, apiEdges, next, nextApiEdges, found,
                    budget - 1, onPath);
            onPath.remove(child);
        }
    }

    private static String display(ResolvedGraph.ResolvedArtifact artifact) {
        return artifact.id() + "@" + artifact.version();
    }
    private static boolean hasModuleOption(List<String> args) {
        return args.stream().anyMatch(arg ->
                arg.equals("--module") || arg.startsWith("--module="));
    }

}
