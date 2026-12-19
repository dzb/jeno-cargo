package com.jujin.jeno.cli;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.NativeCoordinate;
import com.jujin.jeno.project.Repository;
import com.jujin.jeno.project.Species;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.project.Requirement;
import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.resolve.Versions;
import com.jujin.jeno.store.ArtifactStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code jeno publish [target|repo-name]} — the decentralized release (DESIGN.md §7.2).
 *
 * <p>Generates the three-piece artifact into target/dist/, then — when a target is
 * given — uploads it via the platform's release API:
 *
 * <pre>
 *   jeno publish                    → target/dist/ + upload hint
 *   jeno publish gh:owner/repo     → target/dist/ + GitHub native upload
 *   jeno publish https://host/     → target/dist/ + group-aware jeno layout PUT
 *                                  and GET-read-back verification of all three files
 *   jeno publish http://192.168.1.39:8080/upload/ → same, plain http on a
 *                                 literal private-network address (warning: not encrypted)
 *   jeno publish local:<dir>       → target/dist/ + the same layout on disk
 *   jeno publish <declared-repo>   → target/dist/ + that [repos.<name>] jeno repository
 * </pre>
 *
 * <p>publish only writes the native jeno layout, so a bare https/local target
 * means that layout. Maven is an explicit exception ({@code maven:<declaration>})
 * and is refused: Jeno writes no POM. Reading Maven repositories stays
 * supported; only publishing to one is not.
 *
 * <p>Authentication: {@code JENO_GITHUB_TOKEN} for gh: targets, and
 * {@code JENO_PUBLISH_TOKEN} for jeno-layout hosts that want one. Without a
 * token, the files are generated but not uploaded — the checklist is printed
 * instead.
 */
public final class PublishCommand implements Command {

    private static final String CLASSES = "target/classes";

    private final Path projectDir;

    @Inject
    public PublishCommand(Path projectDir) {
        this.projectDir = projectDir;
    }

    @Override
    public String name() {
        return "publish";
    }

    @Override
    public String summary() {
        return "write the release triple and upload it to gh:, a Jeno URL/directory, "
                + "or a declared Jeno repository";
    }

    @Override
    public String help() {
        return """
               targets Jeno can read back: gh:<owner>/<repo>, https://host/,
               http://<private-ip>/, local:<dir>, or the name of a declared
               [repos.<name>] with type = "jeno"; no target only prepares
               target/dist/. --dry-run validates the plan without writing target/dist
               or uploading. plain http is for literal private addresses only
               (LAN); public hosts need https. a Maven-layout target (a declared
               Maven repository, or
               maven:<declaration>) is refused: Jeno writes no POM.
               dependencies from another Jeno repository are written into the
               descriptor as absolute https://repo.example/@version facts;
               network Maven dependencies become absolute
               maven:https://repo.example/@version facts; same-repository
               native dependencies remain bare sibling versions.
               a published name@version is immutable: exact retries are idempotent,
               different bytes for an existing version are refused.
               --test-jar also publishes the tests companion (name-version-tests.jar
               and name-version-tests.sha256) that jeno package --test-jar built;
               consumers declare "<coordinate>:tests" in [deps-dev].
               """ + "\n" + RepositoryHelp.INSECURE_TOKEN;
    }
    @Override
    public String usage() {
        return "[target|repo-name] [--test-jar] [--dry-run]";
    }


    @Override
    public Command.Category category() {
        return Command.Category.PUBLISH;
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public CommandCapabilities capabilities() {
        return CommandCapabilities.builder()
                .json()
                .network(CommandCapabilities.NetworkMode.OPTIONAL)
                .writes(CommandCapabilities.WriteScope.TARGET,
                        CommandCapabilities.WriteScope.REMOTE)
                .workspace(CommandCapabilities.WorkspaceMode.MODULE)
                .dryRun()
                .build();
    }

    @Override
    public String terminatedOptionMessage(List<String> args, String arg) {
        return "unknown publish option '" + arg
                + "' — publish takes [target|repo-name] [--test-jar] [--dry-run]";
    }

    @Override
    public int execute(List<String> args) {
        ProjectFiles.rejectLegacy(projectDir);
        boolean json = args.contains("--json");
        boolean dryRun = args.contains("--dry-run");
        boolean testJar = args.contains("--test-jar");
        List<String> cleaned = args.stream()
                .filter(arg -> !arg.equals("--json") && !arg.equals("--dry-run")
                        && !arg.equals("--test-jar"))
                .toList();
        if (json || dryRun) {
            return planOrExecute(cleaned, json, dryRun, testJar);
        }
        return executeHuman(args, testJar);
    }

    private int planOrExecute(List<String> args, boolean json, boolean dryRun,
                              boolean testJar) {
        Path moduleDir = projectDir;
        List<String> moduleArgs = args;
        if (Workspaces.rootAt(projectDir).isPresent()) {
            WorkspaceRun.Run run;
            try {
                run = WorkspaceRun.root(projectDir, args);
            } catch (Workspaces.UsageException e) {
                return error(json, dryRun, 2, "USAGE", e.getMessage());
            } catch (Workspaces.WorkspaceException e) {
                return error(json, dryRun, 1, "WORKSPACE_INVALID", e.getMessage());
            }
            if (run == null || run.module() == null) {
                return error(json, dryRun, 2, "MODULE_REQUIRED",
                        "this directory is a workspace root — say which module: --module <path>");
            }
            moduleDir = run.module();
            moduleArgs = run.args();
        } else if (moduleArgs.stream().anyMatch(arg -> arg.equals("--module")
                || arg.startsWith("--module="))) {
            return error(json, dryRun, 2, "MODULE_WITHOUT_WORKSPACE",
                    "--module is only used at a workspace root");
        }
        for (String arg : moduleArgs) {
            if (arg.startsWith("-") && arg.length() > 1) {
                return error(json, dryRun, 2, "USAGE",
                        "unknown publish option '" + arg
                                + "' — publish takes [target|repo-name] [--test-jar] [--dry-run]");
            }
        }
        if (moduleArgs.size() > 1) {
            return error(json, dryRun, 2, "USAGE",
                    "publish takes at most one target — got '" + moduleArgs.get(1) + "'");
        }

        String target = moduleArgs.isEmpty() ? null : moduleArgs.getFirst();
        final Path targetModule = moduleDir;
        PublishPlan plan;
        try {
            plan = WorkspaceRun.withProjectRoot(targetModule,
                    () -> publishPlan(targetModule, target, testJar));
        } catch (RuntimeException e) {
            return error(json, dryRun, 1, "PUBLISH_PLAN_FAILED", e.getMessage());
        }
        if (ArtifactStore.isOffline() && plan.network()) {
            return error(json, dryRun, 2, "OFFLINE_FORBIDDEN",
                    "publish to " + target + " requires network access");
        }
        if (!dryRun) {
            Path targetDir = moduleDir;
            List<String> targetArgs = moduleArgs;
            JsonCapture.Result captured = WorkspaceRun.withProjectRoot(targetModule, () ->
                    JsonCapture.run(() ->
                            new PublishCommand(targetDir).executeHuman(targetArgs, testJar)));
            if (captured.exitCode() != 0) {
                return error(json, dryRun, captured.exitCode(), "PUBLISH_FAILED", captured.message());
            }
            try {
                plan = WorkspaceRun.withProjectRoot(targetModule,
                        () -> publishPlan(targetModule, target, testJar));
            } catch (RuntimeException e) {
                return error(json, dryRun, 1, "PUBLISH_PLAN_FAILED", e.getMessage());
            }
        }

        if (json) {
            emitJson(plan, dryRun);
        } else {
            emitPlan(plan, dryRun);
        }
        return 0;
    }

    private int error(boolean json, boolean dryRun, int exit, String code, String message) {
        if (json) {
            JsonResult.error("publish", exit, code, message).dryRun(dryRun).emit(exit);
        } else {
            System.err.println(Ui.errPrefix() + message);
        }
        return exit;
    }

    private int executeHuman(List<String> args, boolean testJar) {
        Integer workspace = WorkspaceRun.requireModule(projectDir, args,
                (dir, rest) -> new PublishCommand(dir).execute(rest));
        if (workspace != null) {
            return workspace;
        }
        List<String> targets = new ArrayList<>();
        for (String arg : args) {
            if (arg.equals("--test-jar")) {
                continue;
            }
            if (arg.startsWith("-") && arg.length() > 1) {
                System.err.println(Ui.errPrefix() + "unknown publish option '" + arg
                        + "' — publish takes [target|repo-name] [--test-jar] [--dry-run]");
                return 2;
            }
            targets.add(arg);
        }
        if (targets.size() > 1) {
            System.err.println(Ui.errPrefix() + "publish takes at most one target — got '"
                    + targets.get(1) + "'");
            return 2;
        }
        // The upload reads the bytes in target/dist/, so the lock covers the network
        // phase too: locking only the write phase would let clean --dist pull a
        // jar out from under a running upload. The cost is that another writer
        // waits for the upload — on purpose (REMINDS 13).
        return WorkspaceRun.withProjectRoot(projectDir,
                () -> ProjectLock.with(projectDir, () -> publish(targets, testJar)));
    }

    private int publish(List<String> args, boolean testJar) {
        JenoProject project;
        try {
            project = ProjectReader.parse(Files.readString(projectDir.resolve("jeno.toml")));
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "no jeno.toml in " + projectDir
                    + " — run jeno init to create one");
            return 1;
        }

        String name = project.name();
        String version = project.version();
        if (!Versions.isNativeSemver(version)) {
            System.err.println(Ui.errPrefix() + "project version '" + version
                    + "' is not jeno-native semver (X.Y.Z with an optional -prerelease)"
                    + " — publish requires semver");
            return 1;
        }
        String jarName = name + "-" + version + ".jar";
        String descriptorName = name + "-" + version + ".jeno.toml";
        String shaName = name + "-" + version + ".sha256";
        String testsJarName = name + "-" + version + "-tests.jar";
        String testsShaName = name + "-" + version + "-tests.sha256";

        Path classes = projectDir.resolve(CLASSES);
        if (!Files.isDirectory(classes)) {
            System.err.println(Ui.errPrefix() + CLASSES + " is missing — run jeno build first");
            return 1;
        }

        String target = args.isEmpty() ? null : args.getFirst();
        // Only targets jeno itself can read back. Maven layouts are refused
        // before anything is written: jeno emits no POM, so neither jeno nor
        // Maven could consume what it just uploaded.
        Repository publishTarget = null;
        if (target != null && target.startsWith("gh:")) {
            try {
                GitHubReleases.parseOrigin(target);
            } catch (IllegalArgumentException e) {
                System.err.println(Ui.errPrefix() + e.getMessage());
                return 1;
            }
        } else if (target != null) {
            try {
                publishTarget = Repository.resolveJenoTarget(project, target);
            } catch (IllegalArgumentException e) {
                System.err.println(Ui.errPrefix() + e.getMessage());
                return 1;
            }
            if (publishTarget.layout() == Repository.Layout.MAVEN) {
                System.err.println(Ui.errPrefix() + "cannot publish to a Maven-layout target — "
                        + "Jeno writes no POM, so neither Jeno nor Maven can read it back; "
                        + "use gh:<owner>/<repo>, https://host/, "
                        + "http://<private-ip>/ (or local:<dir>), or a declared "
                        + "type = \"jeno\" repository");
                return 1;
            }
            if (publishTarget.isPlainHttp() && !publishTarget.isLoopbackNetwork()) {
                System.err.println("warning: publishing over plain HTTP ("
                        + publishTarget.location() + ") — the traffic and JENO_PUBLISH_TOKEN"
                        + " are not encrypted");
            }
        }
        boolean networkTarget = target != null
                && (target.startsWith("gh:") || (publishTarget != null && !publishTarget.isLocal()));
        if (ArtifactStore.isOffline() && networkTarget) {
            System.err.println(Ui.errPrefix() + "publish to " + target
                    + " requires network access — drop --offline or use a local target");
            return 2;
        }
        // Same-repository natives stay bare siblings; native dependencies from
        // another network jeno repository are serialized as absolute source
        // facts. Local sources and repository aliases cannot travel in a
        // descriptor.
        String publishBase = publishTarget != null && publishTarget.isJenoLayout()
                ? ArtifactLocations.canonicalLocation(publishTarget) : null;
        DependencyPlan dependencyPlan = dependencyPlan(project, publishBase);
        if (dependencyPlan.error() != null) {
            System.err.println(Ui.errPrefix() + dependencyPlan.error());
            return 1;
        }
        java.util.Set<String> siblings = dependencyPlan.siblings();

        if (!Files.isDirectory(projectDir.resolve("target/dist"))
                && DistOutput.legacyPresent(projectDir)) {
            System.err.println(Ui.errPrefix() + "deliverables moved to target/dist — the old dist/ is "
                    + "no longer read; rerun jeno package (or bundle) to write the new location");
            return 1;
        }

        Path dist;
        try {
            dist = DistOutput.dist(projectDir);
            // clear only what publish writes. The jar belongs to `jeno package`
            // — publishing does not regenerate it, and deleting it here would
            // make the two commands fight over the same path.
            List<String> generated = new ArrayList<>(List.of(descriptorName, shaName));
            if (testJar) {
                generated.add(testsShaName);
            }
            for (String file : generated) {
                DistOutput.clear(dist.resolve(file));
            }
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot prepare target/dist/: " + e.getMessage());
            return 1;
        }

        // publish uploads what package built — it never builds its own jar.
        // Building one here would silently overwrite jeno package's output with a
        // different (manifest-less) jar, and a release would then carry bytes
        // nobody reviewed.
        Path jarFile = dist.resolve(jarName);
        if (!Files.exists(jarFile)) {
            System.err.println(Ui.errPrefix() + jarFile + " is missing — run jeno package first "
                    + "(publish uploads what package builds; it does not build its own jar)");
            return 1;
        }
        Path testsJarFile = null;
        if (testJar) {
            testsJarFile = dist.resolve(testsJarName);
            if (!Files.isRegularFile(testsJarFile)) {
                System.err.println(Ui.errPrefix() + testsJarFile + " is missing — run jeno "
                        + "package --test-jar first (publish uploads what package builds; "
                        + "it does not build its own tests jar)");
                return 1;
            }
        }

        try {
            writeAtomically(dist.resolve(descriptorName),
                    descriptor(project, siblings).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            writeAtomically(dist.resolve(shaName),
                    (ArtifactStore.sha256(jarFile) + "\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (testsJarFile != null) {
                writeAtomically(dist.resolve(testsShaName),
                        (ArtifactStore.sha256(testsJarFile) + "\n")
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot write the descriptor or sha256 into target/dist/");
            return 1;
        }

        List<Path> files = new ArrayList<>(List.of(
                jarFile, dist.resolve(descriptorName), dist.resolve(shaName)));
        if (testsJarFile != null) {
            files.add(testsJarFile);
            files.add(dist.resolve(testsShaName));
        }

        System.out.println(Ui.heading("published the release "
                + (testJar ? "files (with tests companion)" : "triple")
                + " into target/dist/:"));
        for (Path file : files) {
            System.out.println("  " + file);
        }

        if (args.isEmpty()) {
            System.out.println("upload the " + (testJar ? "five" : "three")
                    + " files to a GitHub release or a Jeno-native repository, "
                    + "then tell a teammate:");
            System.out.println("  jeno add \"" + nativeCoordinate(project)
                    + "\" gh:<owner>/" + name + "@v" + version);
            System.out.println("  (or publish https://host/ — or"
                    + " http://<private-ip>/ on a LAN — to host it yourself)");
            return 0;
        }

        // target given — only the jeno layout is allowed by this point
        if (publishTarget != null) {
            return publishTarget.isLocal()
                    ? publishToLocalJenoRepository(publishTarget, project, dist, files)
                    : uploadToJenoRepository(publishTarget, project, dist, files);
        }

        String token = GitHubReleases.token();
        if (token == null || token.isBlank()) {
            System.err.println(Ui.errPrefix() + "JENO_GITHUB_TOKEN environment variable is not set — "
                    + "set it to your GitHub personal access token, or run without the "
                    + "target to get the upload checklist");
            return 1;
        }

        System.out.println(Ui.dim("uploading to " + target + " …"));
        return upload(target, token, project, files);
    }

    // ------------------------------------------------------------------
    // jeno-layout uploads — HTTP PUT or a local directory
    // ------------------------------------------------------------------

    /**
     * Descriptor-transportable dependency check shared by real publish and its
     * dry-run/JSON planning path. Keep those paths from disagreeing about
     * whether a manifest can become a published fact.
     */
    private record DependencyPlan(String error, java.util.Set<String> siblings) {}

    private static DependencyPlan dependencyPlan(JenoProject project, String publishBase) {
        java.util.Set<String> siblings = new java.util.HashSet<>();
        for (Requirement requirement : project.requirements()) {
            if (requirement.species() == Species.NAMED) {
                String source = namedSource(project, requirement);
                Repository sourceRepository;
                try {
                    sourceRepository = Repository.parse(source);
                } catch (IllegalArgumentException e) {
                    return new DependencyPlan("cannot resolve source of '" + requirement.id()
                            + "' (" + source + ") — " + e.getMessage(), java.util.Set.of());
                }
                if (publishBase != null
                        && publishBase.equals(ArtifactLocations.canonicalLocation(sourceRepository))) {
                    siblings.add(requirement.id());
                    continue;
                }
                if (sourceRepository.transport() != Repository.Transport.NETWORK) {
                    return new DependencyPlan("'" + requirement.id()
                            + "' is a local Jeno source (" + source + ") — a descriptor "
                            + "cannot carry a filesystem path; publish it to a network Jeno "
                            + "repository or keep it in the same repository as the artifact",
                            java.util.Set.of());
                }
                continue;
            }
            if (requirement.repository() != null) {
                Repository declared = project.repos().get(requirement.repository());
                if (requirement.species() == Species.CENTRAL
                        && declared != null
                        && declared.layout() == Repository.Layout.MAVEN
                        && declared.transport() == Repository.Transport.NETWORK) {
                    continue;
                }
                String where = declared == null
                        ? "unknown" : ArtifactLocations.canonicalLocation(declared);
                return new DependencyPlan("'" + requirement.id()
                        + "' belongs to Maven repository '" + requirement.repository() + "' ("
                        + where + ") — a descriptor can carry only a network Maven source; "
                        + "move the dependency to a network repository, Central, or a "
                        + "Jeno-native source", java.util.Set.of());
            }
            if (requirement.species() == Species.CENTRAL && requirement.repositoryUrl() != null) {
                Repository source = Repository.parse(requirement.repositoryUrl());
                if (source.layout() == Repository.Layout.MAVEN
                        && source.transport() == Repository.Transport.NETWORK) {
                    continue;
                }
                return new DependencyPlan("'" + requirement.id()
                        + "' has a non-network Maven source (" + requirement.repositoryUrl()
                        + ") — a descriptor can carry only a network Maven source",
                        java.util.Set.of());
            }
        }
        return new DependencyPlan(null, java.util.Set.copyOf(siblings));
    }

    /**
     * A published remote native coordinate is immutable. Exact byte-identical
     * retries are harmless; a different jar/descriptor/sha256 for the same
     * name@version must get a new version. Local targets are deliberate
     * development staging repositories and remain replaceable.
     */
    private int refuseOverwrite(Repository repository, JenoProject project,
                                Path dist, List<String> fileNames) {
        java.util.Map<String, byte[]> replacements = new java.util.LinkedHashMap<>();
        try {
            for (String fileName : fileNames) {
                replacements.put(fileName, Files.readAllBytes(dist.resolve(fileName)));
            }
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot read publish payload — " + e.getMessage());
            return 1;
        }
        String problem = overwriteProblem(repository, project, replacements);
        if (problem != null) {
            System.err.println(Ui.errPrefix() + problem);
            return 1;
        }
        return 0;
    }

    private static String nativeCoordinate(JenoProject project) {
        return NativeCoordinate.of(project);
    }

    private static String nativeDirectory(JenoProject project) {
        return NativeCoordinate.pathOf(nativeCoordinate(project)) + "/"
                + project.version() + "/";
    }

    private static String overwriteProblem(Repository repository, JenoProject project,
                                             java.util.Map<String, byte[]> replacements) {
        String root = repository.networkBase();
        String directory = nativeDirectory(project);
        for (java.util.Map.Entry<String, byte[]> entry : replacements.entrySet()) {
            String url = root + directory + entry.getKey();
            try {
                byte[] existing = JenoUploads.getIfExists(url, repository.insecure());
                if (existing != null && !java.util.Arrays.equals(existing, entry.getValue())) {
                    return "refusing to overwrite " + nativeCoordinate(project) + "@"
                            + project.version() + " " + entry.getKey() + " at " + url
                            + " — a published coordinate is immutable; bump the version";
                }
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                return "cannot check existing " + url + " — " + e.getMessage();
            }
        }
        return null;
    }

    /**
     * Publishes the triple to a jeno-layout repository over HTTP:
     * {@code <base>/<group path>/<name>/<version>/<name>-<version>.{jar,jeno.toml,sha256}}.
     * The same group-aware layout {@code [repos]} reads for an {@code jeno:}
     * entry; an unscoped project retains the legacy two-level path.
     *
     * <p>Upload is HTTP PUT (WebDAV/object-store semantics), one file per
     * request, followed by GET-read-back verification. PUT is deliberate: the
     * jeno layout gives each byte a final deterministic URL, PUT is idempotent,
     * and a retry cannot create a duplicate. POST is for server-assigned
     * upload endpoints and multipart forms; using it here would need a
     * host-specific protocol and would make the published layout unknowable.
     * A POST-only host can front the repository with a PUT-capable gateway.
     *
     * <p>A host that accepts PUT is enough (nginx with dav_module, Apache
     * mod_dav, most object-storage gateways); {@code JENO_PUBLISH_TOKEN}, when
     * set, is sent as a bearer token. jeno speaks exactly one upload protocol on
     * purpose — and it writes no POM, which is why a Maven-layout target is not
     * accepted at all.
     */
    private int uploadToJenoRepository(Repository repository, JenoProject project, Path dist,
                                      List<Path> files) {
        int overwrite = refuseOverwrite(repository, project, dist,
                files.stream().map(file -> file.getFileName().toString()).toList());
        if (overwrite != 0) {
            return overwrite;
        }
        String target = repository.location();
        String root = repository.networkBase();
        String directory = nativeDirectory(project);

        for (Path file : files) {
            String url = root + directory + file.getFileName();
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file);
                JenoUploads.put(url, contentType(file), bytes, repository.insecure());
            } catch (IOException | InterruptedException e) {
                System.err.println(Ui.errPrefix() + "PUT " + url + " failed — " + e.getMessage());
                System.err.println("  Jeno uploads to the final artifact URL with HTTP PUT because "
                        + "the Jeno layout is deterministic and retries must be idempotent.");
                System.err.println("  the host must accept HTTP PUT (WebDAV/object-store style); "
                        + "a POST-only upload form is not enough.");
                return 1;
            }
            try {
                byte[] readBack = JenoUploads.get(url, repository.insecure());
                if (!java.util.Arrays.equals(bytes, readBack)) {
                    System.err.println(Ui.errPrefix() + "uploaded " + url
                            + " but read-back returned different bytes — the repository is not "
                            + "serving what was written");
                    System.err.println("  check that the host stores the exact PUT body and that "
                            + "no CDN is serving a stale representation");
                    return 1;
                }
            } catch (IOException | InterruptedException e) {
                System.err.println(Ui.errPrefix() + "uploaded " + url
                        + " but could not read it back — " + e.getMessage());
                System.err.println("  a Jeno repository must be readable; configure read "
                        + "credentials or fix the read path, then re-run publish");
                return 1;
            }
            System.out.println("  " + Ui.ok("PUT " + url + " (verified)"));
        }

        updateIndex(repository, nativeCoordinate(project), project.version());

        System.out.println(Ui.ok("published to " + target + " — consume it with:"));
        printConsumeHint(repository, project);
        return 0;
    }

    private int publishToLocalJenoRepository(Repository repository, JenoProject project, Path dist,
                                            List<Path> files) {
        String target = repository.location();
        Path directory;
        try {
            directory = ArtifactLocations.localDirectory(repository)
                    .resolve(NativeCoordinate.pathOf(nativeCoordinate(project)))
                    .resolve(project.version());
        } catch (RuntimeException e) {
            System.err.println(Ui.errPrefix() + "cannot resolve " + target + " — " + e.getMessage());
            return 1;
        }

        try {
            Files.createDirectories(directory);
            for (Path file : files) {
                writeAtomically(directory.resolve(file.getFileName()),
                        Files.readAllBytes(file));
            }
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot write " + directory + " — " + e.getMessage());
            return 1;
        }
        for (Path file : files) {
            System.out.println("  " + directory.resolve(file.getFileName()));
        }

        updateIndex(repository, nativeCoordinate(project), project.version());

        System.out.println(Ui.ok("published to " + target + " — consume it with:"));
        printConsumeHint(repository, project);
        return 0;
    }

    /**
     * Updates the per-artifact discovery index after the artifact triple is
     * successfully present and readable. The index is discovery metadata, not a
     * build fact: an unavailable or malformed index is reported as a warning,
     * but the already-published artifact remains a success.
     */
    private static void updateIndex(Repository repository, String coordinate, String version) {
        try {
            JenoIndex.Index index = JenoIndex.update(repository, coordinate, version);
            System.out.println("  " + Ui.ok("index updated: " + JenoIndex.FILE + " ("
                    + index.versions().size() + " version(s))"));
        } catch (RuntimeException e) {
            System.err.println(Ui.warn("artifact published, but " + JenoIndex.FILE
                    + " was not updated — " + e.getMessage()));
        }
    }

    /** Writes beside the target and moves it into place, so a reader never sees half a file. */
    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        AtomicFiles.write(target, bytes);
    }

    /** The content type of one jeno-layout artifact. */
    private static String contentType(Path file) {
        String name = file.getFileName().toString();
        if (name.endsWith(".jar")) {
            return "application/java-archive";
        }
        if (name.endsWith(".jeno.toml")) {
            return "application/toml; charset=utf-8";
        }
        if (name.endsWith(".sha256")) {
            return "text/plain; charset=utf-8";
        }
        return "application/octet-stream";
    }

    // ------------------------------------------------------------------
    // JSON / dry-run planning
    // ------------------------------------------------------------------

    private record PublishPlan(Path projectDir, JenoProject project, String target,
                               Path dist, List<PlannedArtifact> artifacts,
                               boolean network, boolean insecureHttp) {}

    private record PlannedArtifact(String kind, Path path, String sha256, long bytes,
                                   String url, boolean wouldWrite, boolean wouldUpload) {}

    private PublishPlan publishPlan(Path moduleDir, String target, boolean testJar) {
        JenoProject project;
        try {
            project = ProjectReader.parse(Files.readString(moduleDir.resolve("jeno.toml")));
        } catch (IOException e) {
            throw new IllegalStateException("no jeno.toml in " + moduleDir
                    + " — run jeno init to create one");
        }
        if (!Versions.isNativeSemver(project.version())) {
            throw new IllegalStateException("project version '" + project.version()
                    + "' is not jeno-native semver (X.Y.Z with an optional -prerelease)"
                    + " — publish requires semver");
        }
        if (!Files.isDirectory(moduleDir.resolve(CLASSES))) {
            throw new IllegalStateException(CLASSES + " is missing — run jeno build first");
        }

        Repository repository = null;
        boolean network = false;
        if (target != null) {
            if (target.startsWith("gh:")) {
                network = true;
            } else {
                repository = Repository.resolveJenoTarget(project, target);
                if (repository.layout() == Repository.Layout.MAVEN) {
                    throw new IllegalStateException("cannot publish to a Maven-layout target — "
                            + "Jeno writes no POM; use gh:<owner>/<repo>, https://host/, "
                            + "or local:<dir>");
                }
                network = !repository.isLocal();
            }
        }
        String publishBase = repository != null && repository.isJenoLayout()
                ? ArtifactLocations.canonicalLocation(repository) : null;
        DependencyPlan dependencyPlan = dependencyPlan(project, publishBase);
        if (dependencyPlan.error() != null) {
            throw new IllegalStateException(dependencyPlan.error());
        }

        String jarName = project.name() + "-" + project.version() + ".jar";
        String descriptorName = project.name() + "-" + project.version() + ".jeno.toml";
        String shaName = project.name() + "-" + project.version() + ".sha256";
        String testsJarName = project.name() + "-" + project.version() + "-tests.jar";
        String testsShaName = project.name() + "-" + project.version() + "-tests.sha256";
        Path dist = moduleDir.resolve("target/dist");
        Path jar = dist.resolve(jarName);
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException(jar + " is missing — run jeno package first");
        }
        Path testsJar = dist.resolve(testsJarName);
        if (testJar && !Files.isRegularFile(testsJar)) {
            throw new IllegalStateException(testsJar + " is missing — run jeno package "
                    + "--test-jar first");
        }
        List<PlannedArtifact> artifacts = new ArrayList<>();
        artifacts.add(plannedArtifact("jar", jar, target, project, repository, false, false));
        Path descriptor = dist.resolve(descriptorName);
        Path sha = dist.resolve(shaName);
        boolean descriptorExists = Files.isRegularFile(descriptor);
        boolean shaExists = Files.isRegularFile(sha);
        artifacts.add(new PlannedArtifact("descriptor", descriptor,
                descriptorExists ? ArtifactStore.sha256(descriptor) : null,
                descriptorExists ? sizeOf(descriptor) : 0,
                artifactUrl(target, repository, project, descriptorName),
                !descriptorExists, target != null));
        artifacts.add(new PlannedArtifact("sha256", sha,
                shaExists ? ArtifactStore.sha256(sha) : null,
                shaExists ? sizeOf(sha) : 0,
                artifactUrl(target, repository, project, shaName),
                !shaExists, target != null));
        if (testJar) {
            artifacts.add(plannedArtifact("test-jar", testsJar, target, project, repository,
                    false, false));
            Path testsSha = dist.resolve(testsShaName);
            boolean testsShaExists = Files.isRegularFile(testsSha);
            artifacts.add(new PlannedArtifact("test-sha256", testsSha,
                    testsShaExists ? ArtifactStore.sha256(testsSha) : null,
                    testsShaExists ? sizeOf(testsSha) : 0,
                    artifactUrl(target, repository, project, testsShaName),
                    !testsShaExists, target != null));
        }
        boolean insecureHttp = repository != null && repository.isPlainHttp()
                && !repository.isLoopbackNetwork();
        return new PublishPlan(moduleDir, project, target, dist,
                List.copyOf(artifacts), network, insecureHttp);
    }

    private static PlannedArtifact plannedArtifact(String kind, Path path, String target,
                                                   JenoProject project,
                                                   Repository repository,
                                                   boolean wouldWrite,
                                                   boolean wouldUpload) {
        return new PlannedArtifact(kind, path, ArtifactStore.sha256(path), sizeOf(path),
                artifactUrl(target, repository, project, path.getFileName().toString()),
                wouldWrite, wouldUpload || target != null);
    }

    private static String artifactUrl(String target, Repository repository,
                                      JenoProject project, String fileName) {
        if (target == null) {
            return null;
        }
        if (target.startsWith("gh:")) {
            GitHubReleases.Origin origin = GitHubReleases.parseOrigin(target);
            return ArtifactLocations.githubHost() + "/" + origin.owner() + "/"
                    + origin.repo() + "/releases/download/v" + project.version()
                    + "/" + fileName;
        }
        if (repository.isLocal()) {
            return ArtifactLocations.localDirectory(repository)
                    .resolve(NativeCoordinate.pathOf(nativeCoordinate(project)))
                    .resolve(project.version()).resolve(fileName).toUri().toString();
        }
        String base = repository.networkBase();
        if (!base.endsWith("/")) {
            base += "/";
        }
        return base + nativeDirectory(project) + fileName;
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0;
        }
    }

    private void emitPlan(PublishPlan plan, boolean dryRun) {
        if (dryRun && plan.insecureHttp()) {
            System.err.println("warning: publishing over plain HTTP ("
                    + plan.target() + ") — the traffic and JENO_PUBLISH_TOKEN"
                    + " are not encrypted");
        }
        if (dryRun) {
            System.out.println("dry run — would publish "
                    + (plan.target() == null ? "target/dist/" : plan.target()) + ":");
        } else {
            System.out.println(Ui.ok("published " + nativeCoordinate(plan.project()) + "@"
                    + plan.project().version()
                    + (plan.target() == null ? " into target/dist/" : " to " + plan.target())));
        }
        for (PlannedArtifact artifact : plan.artifacts()) {
            System.out.println("  " + artifact.path()
                    + (artifact.wouldWrite() ? " (would write)" : "")
                    + (artifact.url() == null ? "" : " → " + artifact.url()));
        }
    }

    private void emitJson(PublishPlan plan, boolean dryRun) {
        JsonArray artifacts = JsonUtils.array();
        boolean uploaded = !dryRun && plan.target() != null;
        for (PlannedArtifact artifact : plan.artifacts()) {
            JsonObject entry = JsonUtils.object();
            entry.put("kind", artifact.kind());
            entry.put("path", artifact.path().toAbsolutePath().normalize().toString());
            entry.put("bytes", artifact.bytes());
            if (artifact.sha256() != null) {
                entry.put("sha256", artifact.sha256());
            }
            if (artifact.url() != null) {
                entry.put("url", artifact.url());
            }
            entry.put("wouldWrite", dryRun && artifact.wouldWrite());
            entry.put("wouldUpload", artifact.wouldUpload());
            entry.put("uploaded", uploaded);
            artifacts.add(entry);
        }
        JsonObject project = JsonUtils.object();
        project.put("name", plan.project().name());
        if (plan.project().group() != null) {
            project.put("group", plan.project().group());
        }
        project.put("coordinate", nativeCoordinate(plan.project()));
        project.put("version", plan.project().version());
        JsonResult result = JsonResult.start("publish")
                .workspace(plan.projectDir(), "single")
                .put("dryRun", dryRun)
                .put("target", plan.target())
                .put("project", project)
                .put("artifacts", artifacts)
                .put("uploaded", uploaded)
                .put("verified", uploaded && plan.target() != null
                        && !plan.target().startsWith("gh:"));
        if (plan.insecureHttp()) {
            result.diagnostic("warning", "PLAIN_HTTP_INSECURE",
                    "publishing over plain HTTP (" + plan.target() + ") — the traffic and"
                            + " JENO_PUBLISH_TOKEN are not encrypted", List.of());
        }
        result.emit(0);
    }

    // ------------------------------------------------------------------
    // native upload
    // ------------------------------------------------------------------

    private int upload(String target, String token, JenoProject project, List<Path> files) {
        String origin = target;
        String host = ArtifactLocations.githubHost();
        GitHubReleases.Origin parsed;
        try {
            parsed = GitHubReleases.parseOrigin(target);
        } catch (IllegalArgumentException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 1;
        }
        String owner = parsed.owner();
        String repo = parsed.repo();
        String version = project.version();
        String tag = "v" + version;

        String releaseId;
        try {
            JsonObject releaseBody = JsonUtils.object();
            releaseBody.put("tag_name", tag);
            releaseBody.put("name", tag);
            releaseBody.put("body", "released with Jeno publish");
            releaseId = GitHubReleases.create(origin, owner, repo, tag, token,
                    releaseBody.toString());
        } catch (IOException | InterruptedException e) {
            System.err.println(Ui.errPrefix() + e.getMessage());
            return 1;
        }

        for (Path file : files) {
            try {
                GitHubReleases.upload(owner, repo, releaseId, file, token);
            } catch (IOException | InterruptedException e) {
                System.err.println(Ui.errPrefix() + "upload failed for " + file.getFileName() + ": "
                        + e.getMessage());
                return 1;
            }
        }

        System.out.println(Ui.ok("uploaded; share it with:"));
        System.out.println("  jeno add \"" + nativeCoordinate(project) + "\" "
                + target + "@" + tag);

        System.out.println("  " + host + "/" + owner + "/" + repo + "/releases/tag/" + tag);
        return 0;
    }

    private static String descriptor(JenoProject project, java.util.Set<String> siblings) {
        StringBuilder out = new StringBuilder();
        out.append("[project]\n");
        out.append("name = \"").append(escape(project.name())).append("\"\n");
        if (project.group() != null) {
            out.append("group = \"").append(escape(project.group())).append("\"\n");
        }
        out.append("version = \"").append(escape(project.version())).append("\"\n");
        // identity facts travel with the release: they are what `jeno info`
        // shows a stranger who is deciding whether to depend on this
        if (project.summary() != null) {
            out.append("summary = \"").append(escape(project.summary())).append("\"\n");
        }
        if (project.homepage() != null) {
            out.append("homepage = \"").append(escape(project.homepage())).append("\"\n");
        }
        if (project.license() != null) {
            out.append("license = \"").append(escape(project.license())).append("\"\n");
        }
        if (project.javaVersion() != null) {
            out.append("\n[java]\nversion = ").append(project.javaVersion()).append('\n');
        }
        if (!project.requirements().isEmpty()) {
            out.append("\n[deps]\n");
            for (Requirement requirement : project.requirements()) {
                out.append("\"").append(escape(requirement.id())).append("\" = \"")
                        .append(escape(requirementValue(project, requirement,
                                siblings.contains(requirement.id()))))
                        .append("\"\n");
            }
        }
        if (!project.apiRequirements().isEmpty()) {
            out.append("\n[deps-api]\n");
            for (Requirement requirement : project.requirements()) {
                if (!project.apiRequirements().contains(requirement.id())) {
                    continue;
                }
                out.append("\"").append(escape(requirement.id())).append("\" = \"")
                        .append(escape(requirementValue(project, requirement,
                                siblings.contains(requirement.id()))))
                        .append("\"\n");
            }
        }
        return out.toString();
    }

    /** TOML basic-string escaping for the identity facts (quotes, backslashes). */
    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\b' -> out.append("\\b");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\f' -> out.append("\\f");
                case '\r' -> out.append("\\r");
                default -> {
                    if (c < 0x20 || c == 0x7F) {
                        out.append("\\u").append(String.format("%04X", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static String requirementValue(JenoProject project, Requirement requirement,
                                           boolean sibling) {
        return switch (requirement.species()) {
            case CENTRAL -> centralDescriptorValue(project, requirement);
            case GH -> requirement.origin() + "@" + requirement.tag();
            case URL -> requirement.url();
            case NAMED -> sibling
                    ? requirement.version()
                    : nativeDescriptorValue(namedSource(project, requirement),
                            requirement.version());
        };
    }

    private static String centralDescriptorValue(JenoProject project, Requirement requirement) {
        if (requirement.repositoryUrl() != null) {
            return requirement.repositoryUrl() + "@" + requirement.version();
        }
        if (requirement.repository() != null) {
            Repository repository = project.repos().get(requirement.repository());
            if (repository == null || repository.layout() != Repository.Layout.MAVEN
                    || repository.transport() != Repository.Transport.NETWORK) {
                throw new IllegalStateException("only network Maven repositories can be "
                        + "serialized: " + requirement.repository());
            }
            return "maven:" + repository.networkBase() + "@" + requirement.version();
        }
        return requirement.version();
    }

    /** Resolve a native requirement's canonical source for descriptor generation. */
    private static String namedSource(JenoProject project, Requirement requirement) {
        if (requirement.repositoryUrl() != null) {
            return requirement.repositoryUrl();
        }
        if (requirement.repository() != null) {
            Repository repository = project.repos().get(requirement.repository());
            if (repository != null) {
                return repository.declaration();
            }
        }
        throw new IllegalStateException("native requirement '" + requirement.id()
                + "' has no repository source");
    }

    /** The structured [repos] hint for a Jeno-native repository. */
    private static void printConsumeHint(Repository repository, JenoProject project) {
        String location = repository.location();
        System.out.println("  [repos.mine]");
        System.out.println("  url = \"" + escape(location) + "\"");
        System.out.println("  \"" + nativeCoordinate(project) + "\" = \"mine:"
                + project.version() + "\"");
    }

    private static String nativeDescriptorValue(String source, String version) {
        Repository repository = Repository.parse(source);
        if (repository.layout() != Repository.Layout.JENO
                || repository.transport() != Repository.Transport.NETWORK) {
            throw new IllegalStateException(
                    "only network Jeno sources can be serialized: " + source);
        }
        return repository.networkBase() + "@" + version;
    }


}
