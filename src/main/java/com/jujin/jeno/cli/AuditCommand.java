package com.jujin.jeno.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.jeno.project.Repository;
import com.jujin.jeno.resolve.Versions;
import com.jujin.jeno.store.LockFileReader;
import com.jujin.jeno.store.LockedArtifact;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code jeno audit} — known vulnerabilities for the locked closure, from OSV.
 *
 * <p>Only artifacts addressed by Maven coordinates are checked: OSV's Maven
 * ecosystem is keyed by {@code group:artifact}, which a {@code gh:} release, a
 * jeno-native repository, a local repository or a bare URL do not have. Those
 * are listed as <em>not checked</em> with the reason — never as clean, because
 * "nothing found" and "nothing could be asked" are different answers.
 *
 * <p>Exit code: 1 when anything is vulnerable or any query failed (a failed
 * query cannot be reported as clean), 0 when every checked artifact is clean.
 * {@code --offline} is refused: the whole answer lives on the network.
 */
public final class AuditCommand implements Command {

    private static final String OSV_DEFAULT = "https://api.osv.dev";

    // HTTP/1.1 on purpose, for the same reason the store is pinned there: a
    // single small request gains nothing from multiplexing, and HTTP/2 was the
    // transport that failed on the real network where HTTP/1.1 was stable.
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final Path projectDir;

    public AuditCommand(Path projectDir) {
        this.projectDir = projectDir;
    }

    @Override
    public String name() {
        return "audit";
    }

    @Override
    public String summary() {
        return "check locked dependencies for known vulnerabilities (OSV)";
    }

    @Override
    public String usage() {
        return "[--json] [--dev]";
    }

    @Override
    public boolean supportsOffline() {
        // every answer comes from an online database
        return false;
    }

    /** One advisory as the report needs it. */
    private record Advisory(String id, String severity, String summary, String fixed,
                            List<String> aliases) {}

    /** A vulnerable artifact and its advisories, in lock order. */
    private record Vulnerable(String id, String version, List<Advisory> advisories) {}

    private record NotChecked(String id, String reason) {}

    private record Failed(String id, String error) {}

    @Override
    public Command.Category category() {
        return Command.Category.INSPECT;
    }

    @Override
    public int order() {
        return 60;
    }

    @Override
    public CommandCapabilities capabilities() {
        return CommandCapabilities.builder()
                .json()
                .network(CommandCapabilities.NetworkMode.ALWAYS)
                .workspace(CommandCapabilities.WorkspaceMode.MODULE)
                .build();
    }

    @Override
    public String terminatedOptionMessage(List<String> args, String arg) {
        return "audit takes --json and --dev only — got '" + arg + "'";
    }

    @Override
    public int execute(List<String> args) {
        ProjectFiles.rejectLegacy(projectDir);
        boolean json = args.contains("--json");
        if (json && Workspaces.rootAt(projectDir).isPresent() && !hasModuleOption(args)) {
            JsonResult.error("audit", 2, "MODULE_REQUIRED",
                    "this directory is a workspace root — say which module: --module <path>")
                    .emit(2);
            return 2;
        }
        WorkspaceRun.Child route = (dir, rest) -> new AuditCommand(dir).execute(rest);
        Integer workspace = json
                ? WorkspaceRun.requireModuleJson("audit", projectDir, args, route)
                : WorkspaceRun.requireModule(projectDir, args, route);
        if (workspace != null) {
            return workspace;
        }
        boolean includeDev = false;
        for (String arg : args) {
            switch (arg) {
                case "--json" -> { }
                case "--dev" -> includeDev = true;
                default -> {
                    String message = "audit takes --json and --dev only — got '" + arg + "'";
                    if (json) {
                        JsonResult.error("audit", 2, "USAGE", message).emit(2);
                    } else {
                        System.err.println(Ui.errPrefix() + message);
                    }
                    return 2;
                }
            }
        }

        List<LockedArtifact> locked;
        try {
            Path lock = projectDir.resolve("jeno.lock");
            if (!Files.exists(lock)) {
                String message = "no jeno.lock in " + projectDir + " — run jeno lock first";
                if (json) {
                    JsonResult.error("audit", 1, "LOCK_MISSING", message).emit(1);
                } else {
                    System.err.println(Ui.errPrefix() + message);
                }
                return 1;
            }
            locked = LockFileReader.read(Files.readString(lock));
        } catch (IOException e) {
            String message = "cannot read jeno.lock in " + projectDir;
            if (json) {
                JsonResult.error("audit", 1, "LOCK_UNREADABLE", message).emit(1);
            } else {
                System.err.println(Ui.errPrefix() + message);
            }
            return 1;
        } catch (LegacyNames.LegacyException e) {
            throw e;
        } catch (RuntimeException e) {
            if (json) {
                JsonResult.error("audit", 1, "LOCK_INVALID", e.getMessage()).emit(1);
            } else {
                System.err.println(Ui.errPrefix() + e.getMessage());
            }
            return 1;
        }

        List<LockedArtifact> scoped = new ArrayList<>();
        for (LockedArtifact artifact : locked) {
            if (includeDev || artifact.isMain()) {
                scoped.add(artifact);
            }
        }

        List<LockedArtifact> queryable = new ArrayList<>();
        List<NotChecked> notChecked = new ArrayList<>();
        for (LockedArtifact artifact : scoped) {
            if (isMavenCoordinate(artifact)) {
                queryable.add(artifact);
            } else {
                notChecked.add(new NotChecked(artifact.id(), ArtifactReasons.of(artifact)));
            }
        }

        List<Failed> failures = new ArrayList<>();
        Map<String, List<String>> advisoryIds = new LinkedHashMap<>();
        if (!queryable.isEmpty()) {
            try {
                queryAdvisories(queryable, advisoryIds, failures);
            } catch (IOException e) {
                failures.add(new Failed("(querybatch)", e.getMessage()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failures.add(new Failed("(querybatch)", "interrupted"));
            }
        }

        Map<String, Advisory> details = new HashMap<>();
        List<Vulnerable> vulnerable = new ArrayList<>();
        boolean interrupted = false;
        int index = 0;
        for (; index < queryable.size(); index++) {
            LockedArtifact artifact = queryable.get(index);
            List<String> ids = advisoryIds.get(artifact.id());
            if (ids == null) {
                continue;  // the batch itself failed; already a named failure
            }
            String coordinate = mavenCoordinate(artifact.id());
            List<Advisory> advisories = new ArrayList<>();
            for (String id : ids) {
                String cacheKey = id + "@" + coordinate + "@" + artifact.version();
                Advisory advisory = details.get(cacheKey);
                if (advisory == null) {
                    try {
                        advisory = fetchDetail(id, artifact.version(), coordinate);
                        details.put(cacheKey, advisory);  // fixed/cache facts depend on version + package
                    } catch (IOException e) {
                        failures.add(new Failed(artifact.id(),
                                "advisory " + id + ": " + e.getMessage()));
                        continue;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        failures.add(new Failed(artifact.id(),
                                "advisory " + id + ": interrupted"));
                        interrupted = true;
                        break;
                    }
                }
                if (advisory != null) {
                    advisories.add(advisory);
                }
            }
            if (!advisories.isEmpty()) {
                vulnerable.add(new Vulnerable(artifact.id(), artifact.version(), advisories));
            }
            if (interrupted) {
                break;
            }
        }
        if (interrupted) {
            for (int remaining = index + 1; remaining < queryable.size(); remaining++) {
                failures.add(new Failed(queryable.get(remaining).id(), "interrupted"));
            }
        }

        if (json) {
            printJson(vulnerable, notChecked, failures);
        } else {
            report(vulnerable, notChecked, failures, queryable.size());
        }
        return vulnerable.isEmpty() && failures.isEmpty() ? 0 : 1;
    }

    // ------------------------------------------------------------------
    // OSV
    // ------------------------------------------------------------------

    /** One batch POST; each result slot lines up with the query list. */
    private void queryAdvisories(List<LockedArtifact> artifacts,
                                 Map<String, List<String>> advisoryIds,
                                 List<Failed> failures)
            throws IOException, InterruptedException {
        var root = JsonUtils.object();
        var queries = JsonUtils.array();
        for (LockedArtifact artifact : artifacts) {
            var query = JsonUtils.object();
            var pkg = JsonUtils.object();
            pkg.put("name", mavenCoordinate(artifact.id()));
            pkg.put("ecosystem", "Maven");
            query.put("package", pkg);
            query.put("version", artifact.version());
            queries.add(query);
        }
        root.put("queries", queries);

        HttpRequest request = HttpRequest.newBuilder(URI.create(host() + "/v1/querybatch"))
                .timeout(MetadataVersions.requestTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(root.toString()))
                .build();
        HttpResponse<String> response = HTTP.send(request,
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            for (LockedArtifact artifact : artifacts) {
                failures.add(new Failed(artifact.id(),
                        "querybatch answered " + response.statusCode()));
            }
            return;
        }

        List<?> results;
        try {
            Object parsed = JsonUtils.parseObject(response.body()).toMap().get("results");
            results = parsed instanceof List<?> list ? list : List.of();
        } catch (LegacyNames.LegacyException e) {
            throw e;
        } catch (RuntimeException e) {
            for (LockedArtifact artifact : artifacts) {
                failures.add(new Failed(artifact.id(), "unreadable querybatch response"));
            }
            return;
        }
        if (results.size() != artifacts.size()) {
            for (LockedArtifact artifact : artifacts) {
                failures.add(new Failed(artifact.id(),
                        "querybatch returned " + results.size() + " results for "
                                + artifacts.size() + " queries"));
            }
            return;
        }
        for (int i = 0; i < artifacts.size(); i++) {
            LockedArtifact artifact = artifacts.get(i);
            List<String> ids = new ArrayList<>();
            if (results.get(i) instanceof Map<?, ?> slot
                    && slot.get("vulns") instanceof List<?> vulns) {
                for (Object vuln : vulns) {
                    if (vuln instanceof Map<?, ?> entry && entry.get("id") != null) {
                        ids.add(String.valueOf(entry.get("id")));
                    }
                }
            }
            advisoryIds.put(artifact.id(), ids);
        }
    }

    /** One advisory document, reduced to the facts the report shows. */
    private Advisory fetchDetail(String id, String version, String coordinate)
            throws IOException, InterruptedException {
        String encodedId = java.net.URLEncoder.encode(id == null ? "" : id,
                        java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(host() + "/v1/vulns/" + encodedId))
                .timeout(MetadataVersions.requestTimeout())
                .GET()
                .build();
        HttpResponse<String> response = HTTP.send(request,
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("answered " + response.statusCode());
        }
        Map<String, Object> map;
        try {
            map = JsonUtils.parseObject(response.body()).toMap();
        } catch (LegacyNames.LegacyException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("unreadable advisory document");
        }
        return new Advisory(
                map.get("id") == null ? id : String.valueOf(map.get("id")),
                severity(map),
                summary(map),
                fixed(map, version, coordinate),
                aliases(map));
    }

    /**
     * Severity has several shapes: OSV's own {@code database_specific.severity}
     * ("MODERATE"…), a CVSS vector array whose entries carry a {@code type}
     * ("CVSS_V4"…), or neither. The database's own label is the human one; the
     * CVSS type is the fallback and says only which scoring system was used.
     */
    private static String severity(Map<String, Object> map) {
        if (map.get("database_specific") instanceof Map<?, ?> database) {
            Object label = database.get("severity");
            if (label != null && !String.valueOf(label).isBlank()) {
                return String.valueOf(label);
            }
        }
        if (map.get("severity") instanceof List<?> vectors && !vectors.isEmpty()
                && vectors.getFirst() instanceof Map<?, ?> first) {
            Object type = first.get("type");
            if (type != null && !String.valueOf(type).isBlank()) {
                return String.valueOf(type);
            }
        }
        return null;
    }

    private static String summary(Map<String, Object> map) {
        Object summary = map.get("summary");
        if (summary != null && !String.valueOf(summary).isBlank()) {
            return String.valueOf(summary).strip();
        }
        Object details = map.get("details");
        if (details == null) {
            return null;
        }
        String text = String.valueOf(details).strip().lines().findFirst().orElse("");
        return text.length() <= 160 ? text : text.substring(0, 160) + "…";
    }

    /** The smallest {@code fixed} event above the current version. */
    private static String fixed(Map<String, Object> map, String version, String coordinate) {
        if (!(map.get("affected") instanceof List<?> affected)) {
            return null;
        }
        String best = null;
        for (Object entry : affected) {
            if (!(entry instanceof Map<?, ?> affectedEntry)) {
                continue;
            }
            if (affectedEntry.get("package") instanceof Map<?, ?> pkg) {
                Object ecosystem = pkg.get("ecosystem");
                if (ecosystem != null && !"Maven".equals(String.valueOf(ecosystem))) {
                    continue;
                }
                Object name = pkg.get("name");
                if (name != null && !coordinate.equals(String.valueOf(name))) {
                    continue;
                }
            }
            if (!(affectedEntry.get("ranges") instanceof List<?> ranges)) {
                continue;
            }
            for (Object range : ranges) {
                if (!(range instanceof Map<?, ?> rangeEntry)
                        || !(rangeEntry.get("events") instanceof List<?> events)) {
                    continue;
                }
                for (Object event : events) {
                    if (!(event instanceof Map<?, ?> eventEntry)
                            || eventEntry.get("fixed") == null) {
                        continue;
                    }
                    String candidate = String.valueOf(eventEntry.get("fixed"));
                    if (Versions.compare(candidate, version) <= 0) {
                        continue;
                    }
                    if (best == null || Versions.compare(candidate, best) < 0) {
                        best = candidate;
                    }
                }
            }
        }
        return best;
    }

    private static List<String> aliases(Map<String, Object> map) {
        if (!(map.get("aliases") instanceof List<?> aliases)) {
            return List.of();
        }
        Set<String> values = new LinkedHashSet<>();
        for (Object alias : aliases) {
            if (alias != null) {
                values.add(String.valueOf(alias));
            }
        }
        return List.copyOf(values);
    }

    private static String host() {
        String host = System.getProperty("jeno.osv.host", OSV_DEFAULT);
        return host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
    }

    // ------------------------------------------------------------------
    // classification
    // ------------------------------------------------------------------

    /** OSV's Maven ecosystem is keyed by {@code group:artifact}; the source layout
     * does not change that coordinate. Named/private Maven repositories are
     * therefore queried by the same coordinate as Central. */
    private static boolean isMavenCoordinate(LockedArtifact artifact) {
        if (!artifact.id().contains(":")) {
            return false;
        }
        if (artifact.source().equals("central")) {
            return true;
        }
        try {
            return Repository.parse(artifact.source()).layout() == Repository.Layout.MAVEN;
        } catch (IllegalArgumentException unknownSource) {
            return false;
        }
    }

    /** OSV's Maven package name is group:artifact, never the classifier-qualified id. */
    private static String mavenCoordinate(String id) {
        int first = id.indexOf(':');
        if (first < 0) {
            return id;
        }
        int second = id.indexOf(':', first + 1);
        return second < 0 ? id : id.substring(0, second);
    }

    // ------------------------------------------------------------------
    // output
    // ------------------------------------------------------------------

    private void printJson(List<Vulnerable> vulnerable, List<NotChecked> notChecked,
                           List<Failed> failures) {
        var root = JsonUtils.object();
        boolean failed = !vulnerable.isEmpty() || !failures.isEmpty();
        root.put("schemaVersion", CommandCatalog.SCHEMA_VERSION);
        root.put("kind", "commandResult");
        root.put("command", "audit");
        root.put("status", failed ? "failed" : "ok");
        root.put("exitCode", failed ? 1 : 0);
        root.put("dryRun", false);
        root.put("offline", com.jujin.jeno.store.ArtifactStore.isOffline());
        root.put("diagnostics", JsonUtils.array());

        var vulnArray = JsonUtils.array();
        for (Vulnerable entry : vulnerable) {
            var object = JsonUtils.object();
            object.put("id", entry.id());
            object.put("version", entry.version());
            var advisories = JsonUtils.array();
            for (Advisory advisory : entry.advisories()) {
                var doc = JsonUtils.object();
                doc.put("id", advisory.id());
                if (advisory.severity() != null) {
                    doc.put("severity", advisory.severity());
                }
                if (advisory.summary() != null) {
                    doc.put("summary", advisory.summary());
                }
                if (advisory.fixed() != null) {
                    doc.put("fixed", advisory.fixed());
                }
                var aliasArray = JsonUtils.array();
                for (String alias : advisory.aliases()) {
                    aliasArray.add(alias);
                }
                doc.put("aliases", aliasArray);
                advisories.add(doc);
            }
            object.put("advisories", advisories);
            vulnArray.add(object);
        }
        root.put("vulnerabilities", vulnArray);

        var skippedArray = JsonUtils.array();
        for (NotChecked entry : notChecked) {
            var object = JsonUtils.object();
            object.put("id", entry.id());
            object.put("reason", entry.reason());
            skippedArray.add(object);
        }
        root.put("notChecked", skippedArray);

        var failedArray = JsonUtils.array();
        for (Failed failure : failures) {
            var object = JsonUtils.object();
            object.put("id", failure.id());
            object.put("error", failure.error());
            failedArray.add(object);
        }
        root.put("failures", failedArray);
        JsonResult.markEmitted();
        System.out.println(root);
    }

    private void report(List<Vulnerable> vulnerable, List<NotChecked> notChecked,
                        List<Failed> failures, int checked) {
        if (vulnerable.isEmpty()) {
            // a failed query means the closure was not fully checked, so the
            // report must not say "clean" — only the checked part is clean
            String summary = failures.isEmpty()
                    ? "checked " + checked + " dependencies; no known vulnerabilities"
                    : "checked " + checked + " dependencies; " + failures.size()
                            + " could not be checked";
            System.out.println(failures.isEmpty() ? Ui.ok(summary) : Ui.warn(summary));
        } else {
            System.out.println(Ui.fail("vulnerabilities:"));
            for (Vulnerable entry : vulnerable) {
                System.out.println("  " + entry.id() + " " + entry.version());
                for (Advisory advisory : entry.advisories()) {
                    StringBuilder line = new StringBuilder("    ").append(advisory.id());
                    if (advisory.severity() != null) {
                        line.append("  [").append(advisory.severity()).append("]");
                    }
                    if (advisory.summary() != null) {
                        line.append("  ").append(advisory.summary());
                    }
                    if (advisory.fixed() != null) {
                        line.append("  (fixed in ").append(advisory.fixed()).append(")");
                    }
                    System.out.println(line);
                }
            }
        }
        if (!notChecked.isEmpty()) {
            System.out.println(Ui.dim("not checked:"));
            for (NotChecked entry : notChecked) {
                System.out.println("  " + entry.id() + " — " + entry.reason());
            }
        }
        if (!failures.isEmpty()) {
            System.out.println(Ui.fail("failures:"));
            for (Failed failure : failures) {
                System.out.println("  " + failure.id() + " — " + failure.error());
            }
        }
    }
    private static boolean hasModuleOption(List<String> args) {
        return args.stream().anyMatch(arg ->
                arg.equals("--module") || arg.startsWith("--module="));
    }

}
