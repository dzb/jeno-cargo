package com.jujin.jeno.cli;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.jeno.project.CoverageConfig;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.store.ArtifactStore;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code jeno coverage}: the native coverage loop. It runs the project's tests
 * with the configured JaCoCo agent attached (unless {@code --skip-tests}),
 * invokes the configured JaCoCo CLI on {@code target/classes}, reads the XML
 * report's report-level LINE/BRANCH counters, and enforces the configured
 * thresholds.
 *
 * <p>Jeno itself still does not embed a coverage engine or download one; the
 * project points {@code [coverage]} at the agent/CLI jars it already has.
 */
public final class CoverageCommand implements Command {

    private final ArtifactStore store;
    private final Path projectDir;

    @Inject
    public CoverageCommand(ArtifactStore store, Path projectDir) {
        this.store = store;
        this.projectDir = projectDir;
    }

    @Override
    public String name() {
        return "coverage";
    }

    @Override
    public String summary() {
        return "run tests under the configured coverage agent and enforce the gate";
    }

    @Override
    public String usage() {
        return "[--skip-tests]";
    }

    @Override
    public Command.Category category() {
        return Command.Category.BUILD;
    }

    @Override
    public int order() {
        return 25;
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
        return "unknown coverage option '" + arg + "' — use --skip-tests";
    }

    @Override
    public int execute(List<String> args) {
        ProjectFiles.rejectLegacy(projectDir);
        boolean json = args.contains("--json");
        List<String> cleaned = args.stream().filter(arg -> !arg.equals("--json")).toList();
        if (json) {
            return JsonWorkspace.run("coverage", projectDir, cleaned, this::jsonModule);
        }
        return executeHuman(cleaned);
    }

    private int executeHuman(List<String> args) {
        Integer workspace = WorkspaceRun.orchestrate(projectDir, args, "covered", false,
                (dir, rest) -> new CoverageCommand(store, dir).execute(rest));
        if (workspace != null) {
            return workspace;
        }
        boolean skipTests = false;
        for (String arg : args) {
            if (arg.equals("--skip-tests")) {
                skipTests = true;
            } else {
                System.err.println(Ui.errPrefix() + "unknown coverage option '" + arg
                        + "' — use --skip-tests");
                return 2;
            }
        }
        boolean skip = skipTests;
        return ProjectLock.with(projectDir, () -> run(skip));
    }

    private int run(boolean skipTests) {
        JenoProject project;
        try {
            project = ProjectReader.parse(Files.readString(projectDir.resolve("jeno.toml")));
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "no jeno.toml in " + projectDir
                    + " — run jeno init to create one");
            return 1;
        } catch (RuntimeException e) {
            System.err.println(Ui.errPrefix() + "jeno.toml is invalid — " + e.getMessage());
            return 1;
        }
        CoverageConfig coverage = project.coverage();
        if (coverage == null) {
            System.err.println(Ui.errPrefix() + "no [coverage] in jeno.toml — declare agent and "
                    + "cli (for example under tools/jacoco/) to run jeno coverage");
            return 1;
        }
        Path agent = resolve(coverage.agent());
        Path cli = resolve(coverage.cli());
        if (!Files.isRegularFile(agent)) {
            System.err.println(Ui.errPrefix() + "[coverage].agent '" + coverage.agent()
                    + "' does not exist (" + agent + ")");
            return 1;
        }
        if (!Files.isRegularFile(cli)) {
            System.err.println(Ui.errPrefix() + "[coverage].cli '" + coverage.cli()
                    + "' does not exist (" + cli + ")");
            return 1;
        }
        Path classes = projectDir.resolve("target/classes");
        if (!Files.isDirectory(classes)) {
            System.err.println(Ui.errPrefix() + "target/classes is missing — run jeno build first");
            return 1;
        }
        Path exec = resolve(coverage.exec());
        Path reportDir = resolve(coverage.report());
        Path sourceDir = projectDir.resolve("src/main/java");

        try {
            // Clear last run's report up front so a failed test run cannot leave
            // stale XML/HTML that looks like this run's result.
            DistOutput.clear(reportDir);
            Files.createDirectories(reportDir);
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot prepare " + reportDir + " — "
                    + e.getMessage());
            return 1;
        }

        if (!skipTests) {
            try {
                if (exec.getParent() != null) {
                    Files.createDirectories(exec.getParent());
                }
                Files.deleteIfExists(exec);
            } catch (IOException e) {
                System.err.println(Ui.errPrefix() + "cannot prepare " + exec + " — "
                        + e.getMessage());
                return 1;
            }
            String agentArg = "-javaagent:" + agent + "=destfile=" + exec;
            int testExit = new TestCommand(store, projectDir, null, List.of(agentArg))
                    .execute(List.of());
            if (testExit != 0) {
                return testExit;
            }
        }
        if (!Files.isRegularFile(exec)) {
            System.err.println(Ui.errPrefix() + exec + " not found — run jeno test with the "
                    + "[coverage].agent attached first");
            return 1;
        }

        Path xml = reportDir.resolve("jacoco.xml");
        Path csv = reportDir.resolve("jacoco.csv");
        Path html = reportDir.resolve("html");

        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                        ? "java.exe" : "java");
        List<String> command = new ArrayList<>(List.of(
                java.toString(), "-jar", cli.toString(), "report", exec.toString(),
                "--classfiles", classes.toString()));
        if (Files.isDirectory(sourceDir)) {
            command.add("--sourcefiles");
            command.add(sourceDir.toString());
        }
        command.addAll(List.of(
                "--encoding", "UTF-8",
                "--xml", xml.toString(),
                "--csv", csv.toString(),
                "--html", html.toString()));
        int cliExit;
        String cliOutput;
        try {
            Process process = new ProcessBuilder(command)
                    .directory(projectDir.toFile())
                    .redirectErrorStream(true)
                    .start();
            cliOutput = new String(process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            cliExit = process.waitFor();
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot run coverage CLI " + cli + " — "
                    + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        }
        if (cliExit != 0) {
            System.err.println(Ui.errPrefix() + "coverage report failed (exit " + cliExit + ")"
                    + (cliOutput.isBlank() ? "" : ":\n" + cliOutput.strip()));
            return 1;
        }

        CoverageSummary summary;
        try {
            summary = CoverageSummary.read(xml);
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "coverage: " + e.getMessage());
            return 1;
        }
        boolean passed = summary.passes(coverage.minLines(), coverage.minBranches());
        printSummary(summary, coverage, passed);
        return passed ? 0 : 1;
    }

    private void printSummary(CoverageSummary summary, CoverageConfig coverage, boolean passed) {
        System.out.printf(Locale.ROOT, "coverage: lines %.2f%% (%d/%d), branches %.2f%% (%d/%d)%n",
                summary.linePercent(), summary.lineCovered(), summary.lineTotal(),
                summary.branchPercent(), summary.branchCovered(), summary.branchTotal());
        if (passed) {
            System.out.printf(Locale.ROOT,
                    "coverage gate passed (line >= %.2f%%, branch >= %.2f%%)%n",
                    coverage.minLines(), coverage.minBranches());
            return;
        }
        if (summary.linePercent() + 1e-9 < coverage.minLines()) {
            System.err.printf(Locale.ROOT, "coverage gate failed: line coverage %.2f%% < %.2f%%%n",
                    summary.linePercent(), coverage.minLines());
        }
        if (summary.branchPercent() + 1e-9 < coverage.minBranches()) {
            System.err.printf(Locale.ROOT,
                    "coverage gate failed: branch coverage %.2f%% < %.2f%%%n",
                    summary.branchPercent(), coverage.minBranches());
        }
    }

    private JsonWorkspace.ModuleResult jsonModule(Path moduleDir, List<String> args) {
        long started = System.nanoTime();
        JsonCapture.Result captured = JsonCapture.runStdout(() ->
                new CoverageCommand(store, moduleDir).executeHuman(args));
        try {
            JenoProject project = ProjectReader.parse(
                    Files.readString(moduleDir.resolve("jeno.toml")));
            CoverageConfig coverage = project.coverage();
            if (coverage == null) {
                return JsonWorkspace.ModuleResult.failed(1, "COVERAGE_NOT_CONFIGURED",
                        "no [coverage] in jeno.toml");
            }
            Path xml = resolve(moduleDir, coverage.report(), "jacoco.xml");
            Path csv = resolve(moduleDir, coverage.report(), "jacoco.csv");
            Path html = resolve(moduleDir, coverage.report(), "html");
            if (!Files.isRegularFile(xml)) {
                return JsonWorkspace.ModuleResult.failed(captured.exitCode() == 2 ? 2 : 1,
                        captured.exitCode() == 2 ? "USAGE" : "COVERAGE_FAILED",
                        captured.message());
            }
            CoverageSummary summary = CoverageSummary.read(xml);
            boolean passed = summary.passes(coverage.minLines(), coverage.minBranches());
            JsonObject data = JsonUtils.object();
            data.put("passed", passed);
            data.put("lines", metric(summary.lineCovered(), summary.lineMissed(),
                    summary.linePercent(), coverage.minLines()));
            data.put("branches", metric(summary.branchCovered(), summary.branchMissed(),
                    summary.branchPercent(), coverage.minBranches()));
            JsonObject reports = JsonUtils.object();
            reports.put("xml", xml.toString());
            reports.put("csv", csv.toString());
            reports.put("html", html.toString());
            data.put("reports", reports);
            data.put("durationMs", (System.nanoTime() - started) / 1_000_000L);
            if (captured.exitCode() == 0 && passed) {
                return JsonWorkspace.ModuleResult.ok(data);
            }
            if (!passed) {
                return JsonWorkspace.ModuleResult.completed(captured.exitCode() == 0 ? 1
                                : captured.exitCode(), data, "COVERAGE_GATE_FAILED",
                        String.format(Locale.ROOT,
                                "coverage below threshold (lines %.2f%% >= %.2f%%, "
                                        + "branches %.2f%% >= %.2f%%)",
                                summary.linePercent(), coverage.minLines(),
                                summary.branchPercent(), coverage.minBranches()));
            }
            return JsonWorkspace.ModuleResult.failed(captured.exitCode(),
                    "COVERAGE_TEST_FAILED", captured.message());
        } catch (IOException | RuntimeException e) {
            return JsonWorkspace.ModuleResult.failed(captured.exitCode() == 2 ? 2 : 1,
                    captured.exitCode() == 2 ? "USAGE" : "COVERAGE_FAILED",
                    e.getMessage() == null ? captured.message() : e.getMessage());
        }
    }

    private static JsonObject metric(long covered, long missed, double percent, double min) {
        JsonObject metric = JsonUtils.object();
        metric.put("covered", covered);
        metric.put("missed", missed);
        metric.put("percent", percent);
        metric.put("min", min);
        return metric;
    }

    private Path resolve(String value) {
        return resolve(projectDir, value, null);
    }

    private static Path resolve(Path base, String value, String child) {
        Path path = Path.of(value);
        Path resolved = (path.isAbsolute() ? path : base.resolve(path)).normalize();
        return child == null ? resolved : resolved.resolve(child);
    }

    /** Report-level LINE/BRANCH counters from the JaCoCo XML report. */
    record CoverageSummary(long lineMissed, long lineCovered,
                           long branchMissed, long branchCovered) {
        long lineTotal() {
            return lineMissed + lineCovered;
        }

        long branchTotal() {
            return branchMissed + branchCovered;
        }

        double linePercent() {
            return percent(lineMissed, lineCovered);
        }

        double branchPercent() {
            return percent(branchMissed, branchCovered);
        }

        boolean passes(double minLines, double minBranches) {
            return linePercent() + 1e-9 >= minLines
                    && branchPercent() + 1e-9 >= minBranches;
        }

        private static double percent(long missed, long covered) {
            long total = missed + covered;
            return total == 0 ? 100.0 : covered * 100.0 / total;
        }

        static CoverageSummary read(Path xml) throws IOException {
            Document document;
            try {
                DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
                factory.setExpandEntityReferences(false);
                factory.setValidating(false);
                document = factory.newDocumentBuilder().parse(xml.toFile());
            } catch (ParserConfigurationException | SAXException e) {
                throw new IOException("cannot read " + xml + ": " + e.getMessage(), e);
            }
            Element root = document.getDocumentElement();
            Map<String, long[]> counters = new LinkedHashMap<>();
            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                if (!(children.item(i) instanceof Element element)
                        || !element.getTagName().equals("counter")) {
                    continue;
                }
                String type = element.getAttribute("type");
                try {
                    counters.put(type, new long[]{
                            Long.parseLong(element.getAttribute("missed")),
                            Long.parseLong(element.getAttribute("covered"))});
                } catch (NumberFormatException ignored) {
                    throw new IOException(xml + " has a non-numeric " + type + " counter");
                }
            }
            long[] line = counters.get("LINE");
            long[] branch = counters.get("BRANCH");
            if (line == null || branch == null) {
                throw new IOException(xml
                        + " has no report-level LINE/BRANCH counters");
            }
            return new CoverageSummary(line[0], line[1], branch[0], branch[1]);
        }
    }
}
