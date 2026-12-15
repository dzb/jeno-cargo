package com.jujin.jeno.store;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Where jeno keeps the things that are not the project: the content-addressed
 * store, extracted source trees, and the per-project lock files.
 *
 * <pre>
 *   store   ${XDG_CACHE_HOME:-~/.cache}/jeno/store
 *   sources ${XDG_CACHE_HOME:-~/.cache}/jeno/sources
 *   locks   ${XDG_STATE_HOME:-~/.local/state}/jeno/locks
 * </pre>
 *
 * <p>A directory that already exists under the pre-XDG {@code ~/.jeno} keeps
 * being used — no moving, no error — so an upgrade never re-downloads a store
 * or strands a project lock. New machines start in the XDG locations.
 */
public final class Paths {

    /** The three roots, already decided. */
    public record Layout(Path store, Path sources, Path locks) {}

    private static final Path LEGACY = Path.of(System.getProperty("user.home"), ".jeno");

    private static final Layout LAYOUT = resolve(System.getenv(),
            Path.of(System.getProperty("user.home")));

    /** Tests replace the roots; nothing else writes this. */
    private static volatile Layout override;

    static {
        List<String> legacy = new ArrayList<>();
        if (LAYOUT.store().startsWith(LEGACY) || LAYOUT.sources().startsWith(LEGACY)) {
            legacy.add("store/sources");
        }
        if (LAYOUT.locks().startsWith(LEGACY)) {
            legacy.add("locks");
        }
        if (!legacy.isEmpty()) {
            System.err.println("Jeno: still using the old ~/.jeno " + String.join(" and ", legacy)
                    + " — run `jeno cache purge` once (alias: clean) to move store/sources to the XDG "
                    + "location (locks move after the old directory is removed)");
        }
    }

    private Paths() {}

    /** The same decision, from an explicit environment and home — the seam tests use. */
    static Layout resolve(Map<String, String> env, Path home) {
        Path legacy = home.resolve(".jeno");
        Path cache = cacheHome(env, home).resolve("jeno");
        Path state = stateHome(env, home).resolve("jeno");
        return new Layout(
                choose(legacy.resolve("store"), cache.resolve("store")),
                choose(legacy.resolve("sources"), cache.resolve("sources")),
                choose(legacy.resolve("locks"), state.resolve("locks")));
    }

    private static Path choose(Path legacy, Path modern) {
        return Files.exists(legacy) ? legacy : modern;
    }

    private static Path cacheHome(Map<String, String> env, Path home) {
        return xdgOr(env.get("XDG_CACHE_HOME"), home.resolve(".cache"));
    }

    private static Path stateHome(Map<String, String> env, Path home) {
        return xdgOr(env.get("XDG_STATE_HOME"), home.resolve(".local/state"));
    }

    /**
     * An XDG base-directory value, or {@code fallback}. The XDG spec says
     * relative and malformed values must be ignored, not resolved against the
     * current working directory (which would make cache paths move with cwd).
     */
    static Path xdgOr(String value, Path fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            Path path = Path.of(value);
            return path.isAbsolute() ? path : fallback;
        } catch (java.nio.file.InvalidPathException e) {
            return fallback;
        }
    }

    public static Path store() {
        Layout layout = override != null ? override : LAYOUT;
        return layout.store();
    }

    public static Path sources() {
        Layout layout = override != null ? override : LAYOUT;
        return layout.sources();
    }

    public static Path locks() {
        Layout layout = override != null ? override : LAYOUT;
        return layout.locks();
    }

    /** Tests only: point the three roots at scratch directories. */
    public static void useForTesting(Path store, Path sources, Path locks) {
        override = new Layout(store, sources, locks);
    }

    public static void resetForTesting() {
        override = null;
    }
}
