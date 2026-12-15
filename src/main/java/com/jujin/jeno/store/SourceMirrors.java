package com.jujin.jeno.store;

import com.jujin.freeway.commons.toml.TomlUtils;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Machine-level source rewrites for mirrors and relocated repositories.
 *
 * <p>Descriptors deliberately carry the logical source URL, not a consumer's
 * mirror policy. This file supplies the missing machine-local translation:
 *
 * <pre>
 * [mirrors]
 * "https://origin.example/" = "https://mirror.example/"
 * "https://github.com/" = ["https://github-mirror.example/"]
 * </pre>
 *
 * <p>A mapping key is a URL prefix; the longest matching prefix wins. Values
 * may be a string or an ordered array (fallback order). The file lives at
 * {@code ${XDG_CONFIG_HOME:-~/.config}/jeno/mirrors.toml}; override with
 * {@code -Djeno.mirrors=<path>}. It is not an artifact fact and never enters a
 * descriptor, lock or published package.
 */
public final class SourceMirrors {

    private record Rule(String prefix, List<String> replacements) {}

    private static volatile List<Rule> rules;

    private SourceMirrors() {}

    /**
     * The endpoint candidates for a logical URL, in fallback order. A URL with
     * no matching rule returns itself unchanged. File URLs are never rewritten.
     */
    public static List<String> candidates(String url) {
        if (url == null || url.isBlank() || url.startsWith("file:")) {
            return List.of(url);
        }
        for (Rule rule : rules()) {
            if (url.startsWith(rule.prefix())) {
                String suffix = url.substring(rule.prefix().length());
                List<String> result = new ArrayList<>();
                for (String replacement : rule.replacements()) {
                    result.add(replacement + suffix);
                }
                return List.copyOf(result);
            }
        }
        return List.of(url);
    }

    /** Convenience for one-shot callers that do not need fallback. */
    public static String first(String url) {
        return candidates(url).getFirst();
    }

    /** Drop the cache after {@code jeno.mirrors} changes (tests/embedding). */
    public static void reloadForTesting() {
        synchronized (SourceMirrors.class) {
            rules = null;
        }
    }

    private static List<Rule> rules() {
        List<Rule> loaded = rules;
        if (loaded != null) {
            return loaded;
        }
        synchronized (SourceMirrors.class) {
            if (rules == null) {
                rules = load(path());
            }
            return rules;
        }
    }

    private static Path path() {
        String override = System.getProperty("jeno.mirrors");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        String environment = System.getenv("JENO_MIRRORS");
        if (environment != null && !environment.isBlank()) {
            return Path.of(environment);
        }
        Path config = Paths.xdgOr(System.getenv("XDG_CONFIG_HOME"),
                Path.of(System.getProperty("user.home"), ".config"));
        return config.resolve("jeno").resolve("mirrors.toml");
    }

    private static List<Rule> load(Path file) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        Map<String, Object> root;
        try {
            root = TomlUtils.parse(Files.readString(file));
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("cannot read Jeno mirrors from " + file
                    + " — " + e.getMessage(), e);
        }
        for (String key : root.keySet()) {
            if (!key.equals("mirrors")) {
                throw new IllegalArgumentException(file + ": unknown section [" + key
                        + "] — allowed: mirrors");
            }
        }
        Object mirrors = root.get("mirrors");
        if (mirrors == null) {
            return List.of();
        }
        if (!(mirrors instanceof Map<?, ?> table)) {
            throw new IllegalArgumentException(file + ": [mirrors] must be a table");
        }
        Map<String, Rule> byPrefix = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : table.entrySet()) {
            String rawPrefix = String.valueOf(entry.getKey());
            String prefix = base(rawPrefix, file);
            URI prefixUri;
            try {
                prefixUri = URI.create(prefix);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(file + ": mirrors." + rawPrefix
                        + " is not a valid URL");
            }
            if (prefixUri.getRawUserInfo() != null) {
                throw new IllegalArgumentException(file + ": mirrors." + rawPrefix
                        + " must not embed credentials — use credentials.toml");
            }
            if (prefixUri.getHost() == null) {
                throw new IllegalArgumentException(file + ": mirrors." + rawPrefix
                        + " must name a host");
            }
            if (!"http".equalsIgnoreCase(prefixUri.getScheme())
                    && !"https".equalsIgnoreCase(prefixUri.getScheme())) {
                throw new IllegalArgumentException(file + ": mirrors." + rawPrefix
                        + " must be an http:// or https:// URL");
            }
            if (prefixUri.getRawQuery() != null || prefixUri.getRawFragment() != null) {
                throw new IllegalArgumentException(file + ": mirrors." + rawPrefix
                        + " must not contain a query or fragment — it is concatenated as a path prefix");
            }
            if (byPrefix.containsKey(prefix)) {
                throw new IllegalArgumentException(file + ": mirrors." + rawPrefix
                        + " duplicates the mirror prefix " + prefix);
            }
            List<String> replacements = replacements(entry.getValue(), file, rawPrefix);
            byPrefix.put(prefix, new Rule(prefix, replacements));
        }
        return byPrefix.values().stream()
                .sorted(Comparator.comparingInt((Rule rule) -> rule.prefix().length()).reversed())
                .toList();
    }

    private static List<String> replacements(Object value, Path file, String key) {
        List<String> values = new ArrayList<>();
        if (value instanceof String string) {
            values.add(string);
        } else if (value instanceof List<?> list) {
            for (Object entry : list) {
                if (!(entry instanceof String string)) {
                    throw new IllegalArgumentException(file + ": mirrors." + key
                            + " entries must be strings");
                }
                values.add(string);
            }
        } else {
            throw new IllegalArgumentException(file + ": mirrors." + key
                    + " must be a string or an array of strings");
        }
        if (values.isEmpty()) {
            throw new IllegalArgumentException(file + ": mirrors." + key + " is empty");
        }
        List<String> result = new ArrayList<>();
        for (String valueString : values) {
            String mirror = base(valueString, file);
            URI uri;
            try {
                uri = URI.create(mirror);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(file + ": mirrors." + key
                        + " has an invalid URL: " + valueString);
            }
            if (uri.getScheme() == null || uri.getHost() == null) {
                throw new IllegalArgumentException(file + ": mirrors." + key
                        + " must name an absolute URL, got " + valueString);
            }
            if (!"http".equalsIgnoreCase(uri.getScheme())
                    && !"https".equalsIgnoreCase(uri.getScheme())) {
                throw new IllegalArgumentException(file + ": mirrors." + key
                        + " must be an http:// or https:// URL, got " + valueString);
            }
            if (uri.getRawUserInfo() != null) {
                throw new IllegalArgumentException(file + ": mirrors." + key
                        + " must not embed credentials — use credentials.toml");
            }
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalArgumentException(file + ": mirrors." + key
                        + " must not contain a query or fragment — it is concatenated as a path prefix");
            }
            result.add(mirror);
        }
        return List.copyOf(result);
    }

    private static String base(String value, Path file) {
        String stripped = value == null ? "" : value.strip();
        if (stripped.isBlank() || !stripped.contains("://")) {
            throw new IllegalArgumentException(file + ": mirror entries must be absolute URLs");
        }
        return stripped.endsWith("/") ? stripped : stripped + "/";
    }
}
