package com.jujin.jeno.project;

/**
 * {@code [coverage]} — the external JaCoCo agent/CLI this project uses with
 * the native {@code jeno coverage} command. Agent and CLI are paths (relative
 * to the project root or absolute) to the jars; thresholds are percentages
 * checked against the report-level LINE/BRANCH counters.
 */
public record CoverageConfig(
        String agent,
        String cli,
        String exec,
        String report,
        double minLines,
        double minBranches) {
}
