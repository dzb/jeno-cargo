package com.jujin.jeno.resolve;

/**
 * A resolved artifact's reach: {@link #MAIN} artifacts feed the compile
 * visibility, the runtime classpath and the published descriptor;
 * {@link #DEV} artifacts (declared in {@code [deps-dev]}) exist for tests
 * only — they resolve into the same lockfile, but never leak into a build,
 * a run, a package, a dist or a published descriptor.
 *
 * <p>Precedence is <b>MAIN &gt; DEV &gt; PROCESSOR</b>: production reach wins
 * over test-only reach, which wins over processor-only reach. The processor
 * flag is independent of this enum, so a shared DEV/PROCESSOR artifact keeps
 * scope DEV and {@code processor = true}.
 */
public enum Scope {
    MAIN,
    DEV,
    /**
     * Annotation-processor reach ({@code [build].processors}). Resolves into
     * the lockfile and is handed to javac's {@code -processorpath}, and
     * nowhere else: not the compile classpath (a processor is not an API), not
     * the runtime closure, not a published descriptor. Precedence is
     * MAIN &gt; DEV &gt; PROCESSOR; this scope is used only when no MAIN or
     * DEV root reaches the artifact.
     */
    PROCESSOR
}
