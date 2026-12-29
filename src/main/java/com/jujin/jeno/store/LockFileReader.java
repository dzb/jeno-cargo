package com.jujin.jeno.store;

import com.jujin.freeway.commons.toml.TomlUtils;
import com.jujin.jeno.cli.LegacyNames;
import com.jujin.jeno.project.Repository;
import com.jujin.jeno.resolve.Scope;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads jeno.lock back into typed rows (SPEC.md §4). The schema is closed like
 * every jeno file: unknown keys in a row, a missing digest on a remote row, or
 * a depth below one are errors — a hand-edited lock is a bug to surface, not a
 * hint. In v5 a local-repository row must omit both digests and pair its
 * local source with a {@code file:} URL.
 */
public final class LockFileReader {

    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern VERSION_MARKER =
            Pattern.compile("^# jeno-lockfile-version:\\s*(\\d+)\\s*$");

    private LockFileReader() {}

    public static List<LockedArtifact> read(String text) {
        int lockVersion = lockfileVersion(text);
        Map<String, Object> root = TomlUtils.parse(text);
        for (Map.Entry<String, Object> entry : root.entrySet()) {
            if (!entry.getKey().equals("artifacts")) {
                throw new StoreException("jeno.lock: unknown section [" + entry.getKey()
                        + "] — the lockfile holds [[artifacts]] rows only");
            }
        }
        Object artifacts = root.get("artifacts");
        if (artifacts == null) {
            // A no-dependency project serializes a lock with no rows — the
            // array of tables cannot be written empty, absence is empty.
            return List.of();
        }
        if (!(artifacts instanceof List<?> rows)) {
            throw new StoreException("jeno.lock: [artifacts] is not an array of tables");
        }
        List<LockedArtifact> result = new ArrayList<>();
        Set<String> ids = new java.util.HashSet<>();
        Map<String, String> idsByUrl = new java.util.HashMap<>();
        for (Object rowObject : rows) {
            if (!(rowObject instanceof Map<?, ?> row)) {
                throw new StoreException("jeno.lock: an [[artifacts]] row is not a table");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> fields = (Map<String, Object>) row;
            for (String key : fields.keySet()) {
                if (!Set.of("id", "version", "source", "url", "sha256", "meta-sha256", "depth",
                        "scope", "api", "processor").contains(key)) {
                    throw new StoreException("jeno.lock: unknown field '" + key
                            + "' in the row for '" + fields.get("id") + "'");
                }
            }
            String rawSource = string(fields, "source");
            if (rawSource.startsWith(LegacyNames.REPOSITORY_PREFIX)) {
                throw new LegacyNames.LegacyException(LegacyNames.lockSource(
                        string(fields, "id"), rawSource));
            }
            if (rawSource.startsWith("gitee:")) {
                // every reader of a lock gets the same sentence: build, info, test,
                // outdated — the species is gone, the row has to be re-declared
                throw new StoreException("this jeno.lock pins gitee: artifacts, and the "
                        + "gitee: species was removed (its release assets need a token to "
                        + "read) — give '" + fields.get("id") + "' a release jar URL or a "
                        + "[repos] entry in jeno.toml, then run jeno lock");
            }
            String id = string(fields, "id");
            String source = normalizedSource(rawSource, lockVersion, id);
            String url = string(fields, "url");
            validateUrl(id, url);
            boolean localSource = Repository.isLocalSource(source);
            boolean localUrl = url.startsWith("file:");
            if (lockVersion >= 5 && localSource && !localUrl) {
                throw new StoreException("jeno.lock: row '" + id
                        + "' has a local repository source but a non-file URL — use a file: URL"
                        + " (got source '" + rawSource + "', url '" + url + "')");
            }
            // v4 and earlier kept local rows digest-pinned; v5 makes them live
            // path sources, so digest presence must not silently change meaning.
            boolean local = localSource || localUrl;
            String sha = fields.containsKey("sha256") ? string(fields, "sha256") : null;
            String metaSha = fields.containsKey("meta-sha256")
                    ? string(fields, "meta-sha256") : null;
            if (lockVersion >= 5 && local) {
                if (sha != null || metaSha != null) {
                    throw new StoreException("jeno.lock: local row '" + id
                            + "' must omit sha256/meta-sha256 in lockfile version " + lockVersion
                            + " — remove the digest field(s) or run jeno lock");
                }
            } else if (sha == null) {
                if (!local) {
                    throw new StoreException("jeno.lock: sha256 for '" + id
                            + "' is missing — remote rows must be pinned");
                }
                if (lockVersion < 5) {
                    throw new StoreException("jeno.lock: sha256 for '" + id
                            + "' is required in lockfile version " + lockVersion
                            + " — run jeno lock with this jeno to migrate");
                }
            } else if (!HEX64.matcher(sha).matches()) {
                throw new StoreException("jeno.lock: sha256 for '" + id
                        + "' is not 64 hex characters");
            }
            if (metaSha != null && !HEX64.matcher(metaSha).matches()) {
                throw new StoreException("jeno.lock: meta-sha256 for '" + id
                        + "' is not 64 hex characters");
            }
            LockedArtifact artifact = new LockedArtifact(
                    id, string(fields, "version"), source, url, sha, metaSha,
                    depth(fields), scope(fields), api(fields), processor(fields));
            if (artifact.id().contains("\\")
                    || artifact.id().chars().anyMatch(Character::isISOControl)
                    || artifact.version().contains("/") || artifact.version().contains("\\")
                    || artifact.version().chars().anyMatch(Character::isISOControl)) {
                throw new StoreException("jeno.lock: id/version for '" + artifact.id()
                        + "' must not contain path separators or control characters");
            }
            if (!ids.add(artifact.id())) {
                throw new StoreException("jeno.lock: '" + artifact.id()
                        + "' appears twice — one id, one version");
            }
            String previousId = idsByUrl.putIfAbsent(artifact.url(), artifact.id());
            if (previousId != null && !previousId.equals(artifact.id())) {
                throw new StoreException("jeno.lock: '" + previousId + "' and '"
                        + artifact.id() + "' point at the same source " + artifact.url()
                        + " — one source, one id");
            }
            result.add(artifact);
        }
        return List.copyOf(result);
    }

    /** The lockfile-format marker, exposed for callers that must reject a stale shape. */
    public static int version(String text) {
        return lockfileVersion(text);
    }

    private static boolean processor(Map<String, Object> fields) {
        Object value = fields.get("processor");
        if (value == null) {
            return false;
        }
        if (!(value instanceof Boolean flag)) {
            throw new StoreException("jeno.lock: processor for '" + fields.get("id")
                    + "' must be true or false");
        }
        return flag;
    }

    private static boolean api(Map<String, Object> fields) {
        Object value = fields.get("api");
        if (value == null) {
            return false;
        }
        if (!(value instanceof Boolean flag)) {
            throw new StoreException("jeno.lock: api for '" + fields.get("id")
                    + "' must be true or false");
        }
        return flag;
    }

    /**
     * The format marker is a comment, not a TOML key: older jeno readers
     * ignore it, while this reader can refuse a future format instead of
     * guessing. A lock written before the marker existed is version 1.
     */
    private static int lockfileVersion(String text) {
        boolean sawArtifacts = false;
        boolean sawVersion = false;
        int foundVersion = 1;
        for (String line : text.split("\n", -1)) {
            String stripped = line.strip();
            if (stripped.equals("[[artifacts]]")) {
                sawArtifacts = true;
                continue;
            }
            var matcher = VERSION_MARKER.matcher(stripped);
            if (!matcher.matches()) {
                continue;
            }
            if (sawArtifacts) {
                throw new StoreException("jeno.lock: lockfile version marker must precede "
                        + "[[artifacts]]");
            }
            if (sawVersion) {
                throw new StoreException("jeno.lock: duplicate lockfile version marker");
            }
            sawVersion = true;
            int version;
            try {
                version = Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException e) {
                throw new StoreException("jeno.lock: invalid lockfile version marker");
            }
            if (version < 1) {
                throw new StoreException("jeno.lock: lockfile version must be >= 1");
            }
            if (version > com.jujin.jeno.resolve.LockFile.VERSION) {
                throw new StoreException("jeno.lock: lockfile version " + version
                        + " is newer than this jeno supports ("
                        + com.jujin.jeno.resolve.LockFile.VERSION
                        + ") — upgrade jeno before using this lock");
            }
            foundVersion = version;
        }
        return foundVersion;
    }

    /**
     * Keep the in-memory canonical source spelling stable for every command.
     * v3+'s jeno-default grammar is normalized back to the internal
     * {@code jeno:...} form. The lock file itself writes that spelling, so
     * this translation is confined to the reader; obsolete lock versions are
     * rejected rather than interpreted with a second grammar.
     */
    private static String normalizedSource(String source, int lockVersion, String id) {
        if (lockVersion <= 2) {
            return source;
        }
        if (source.equals("central") || source.equals("url")
                || source.startsWith("gh:")) {
            return source;
        }
        try {
            return Repository.parseLockSource(source, lockVersion).declaration();
        } catch (IllegalArgumentException e) {
            throw new StoreException("jeno.lock: invalid source for '" + id + "': "
                    + e.getMessage() + " (lockfile v3+ uses jeno layout by default; "
                    + "write maven:<URL> for a Maven repository)");
        }
    }

    /** SPEC §4.2 #3: a locked url is https, file, or a literal private-network http URL. */
    private static void validateUrl(String id, String url) {
        if (url.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            throw new StoreException("jeno.lock: url for '" + id
                    + "' must not contain whitespace or control characters");
        }
        try {
            java.net.URI uri = java.net.URI.create(url);
            if (uri.getRawUserInfo() != null) {
                throw new StoreException("jeno.lock: url for '" + id
                        + "' must not embed credentials — use credentials.toml instead");
            }
        } catch (IllegalArgumentException e) {
            throw new StoreException("jeno.lock: url for '" + id + "' is not a valid URL");
        }
        if (url.startsWith("https://") || url.startsWith("file:")) {
            return;
        }
        if (url.startsWith("http://") && Repository.isLocalNetworkHttp(url)) {
            return;
        }
        throw new StoreException("jeno.lock: url for '" + id
                + "' must be https://, file:, or a private-network http:// URL — got " + url);
    }

    private static String string(Map<String, Object> fields, String key) {
        Object value = fields.get(key);
        if (!(value instanceof String string) || string.isBlank()) {
            throw new StoreException("jeno.lock: '" + key + "' must be a non-blank string");
        }
        return string;
    }

    private static int depth(Map<String, Object> fields) {
        Object value = fields.get("depth");
        if (!(value instanceof Long depth) || depth < 1 || depth > Integer.MAX_VALUE) {
            throw new StoreException("jeno.lock: 'depth' must be an integer >= 1");
        }
        return depth.intValue();
    }

    /**
     * An absent {@code scope} is MAIN — every lockfile written before
     * {@code [deps-dev]} existed pins no scope and must read unchanged.
     */
    private static Scope scope(Map<String, Object> fields) {
        Object value = fields.get("scope");
        if (value == null) {
            return Scope.MAIN;
        }
        if (!(value instanceof String text)) {
            throw new StoreException("jeno.lock: 'scope' is absent (main), \"dev\" or "
                    + "\"processor\" — got " + value);
        }
        return switch (text) {
            case "dev" -> Scope.DEV;
            case "processor" -> Scope.PROCESSOR;
            default -> throw new StoreException("jeno.lock: 'scope' is absent (main), \"dev\" "
                    + "or \"processor\" — got \"" + text + "\"");
        };
    }
}
