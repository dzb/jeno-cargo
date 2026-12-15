package com.jujin.jeno.cli;

import com.jujin.freeway.commons.toml.TomlUtils;
import com.jujin.jeno.project.NativeCoordinate;
import com.jujin.jeno.project.Repository;
import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.resolve.Versions;
import com.jujin.jeno.store.ReadAuth;
import com.jujin.jeno.store.SourceMirrors;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One {@code index.jeno.toml} beside a named jeno artifact:
 * {@code <base>/<group path>/<name>/index.jeno.toml}. It lists the versions a named jeno
 * repository publishes for that artifact. It is discovery metadata only: the
 * artifact descriptor and the lockfile remain the source of truth.
 */
final class JenoIndex {

    static final String FILE = "index.jeno.toml";
    static final int SCHEMA_VERSION = 1;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(MetadataVersions.requestTimeout())
            .build();

    record Index(String name, List<String> versions) {
        Index {
            versions = List.copyOf(versions);
        }

        static Index empty(String coordinate) {
            return new Index(NativeCoordinate.nameOf(coordinate), List.of());
        }

        Index withVersion(String version) {
            if (!Versions.isNativeSemver(version)) {
                throw new IndexException("version '" + version
                        + "' is not jeno-native semver and cannot enter " + FILE);
            }
            if (versions.contains(version)) {
                return this;
            }
            List<String> merged = new ArrayList<>(versions);
            merged.add(version);
            merged.sort(Versions::compare);
            return new Index(name, merged);
        }
    }

    /** The index does not exist yet; discovery can degrade to “not checked”. */
    static final class IndexUnavailable extends IndexException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        IndexUnavailable(String message) {
            super(message);
        }
    }

    /** The index exists but is malformed or unreadable. */
    static class IndexException extends RuntimeException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        IndexException(String message) {
            super(message);
        }

        IndexException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Striped queues: same-JVM local publishes must not lose each other's versions. */
    private static final java.util.concurrent.locks.ReentrantLock[] UPDATE_LOCKS =
            new java.util.concurrent.locks.ReentrantLock[64];

    static {
        for (int i = 0; i < UPDATE_LOCKS.length; i++) {
            UPDATE_LOCKS[i] = new java.util.concurrent.locks.ReentrantLock();
        }
    }

    private JenoIndex() {}

    /** Read an index, or throw {@link IndexUnavailable} when it is absent. */
    static Index read(Repository repository, String artifactName) {
        String text = fetch(repository, artifactName);
        if (text == null) {
            throw new IndexUnavailable("no " + FILE + " at " + indexLocation(repository, artifactName));
        }
        return parse(text, artifactName, indexLocation(repository, artifactName));
    }

    /** Read an index, treating absence as an empty index. */
    static Index readOrEmpty(Repository repository, String artifactName) {
        String text = fetch(repository, artifactName);
        return text == null ? Index.empty(artifactName)
                : parse(text, artifactName, indexLocation(repository, artifactName));
    }

    /** Add {@code version} to the artifact's index and write it back. */
    static Index update(Repository repository, String artifactName, String version) {
        validateCoordinate(artifactName);
        String key = repository.isLocal()
                ? canonicalIndexKey(indexPath(repository, artifactName))
                : indexUrl(repository, artifactName);
        java.util.concurrent.locks.ReentrantLock queue =
                UPDATE_LOCKS[Math.floorMod(key.hashCode(), UPDATE_LOCKS.length)];
        queue.lock();
        try {
            Path lockFile = indexLockFile(key);
            try {
                Files.createDirectories(lockFile.getParent());
                try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                        lockFile, java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.WRITE);
                     java.nio.channels.FileLock lock = channel.lock()) {
                    if (!lock.isValid()) {
                        throw new IOException("cannot acquire index lock " + lockFile);
                    }
                    Index updated = readOrEmpty(repository, artifactName).withVersion(version);
                    write(repository, artifactName, updated);
                    return updated;
                }
            } catch (IOException e) {
                throw new IndexException("cannot lock index " + key + " — " + e.getMessage(), e);
            }
        } finally {
            queue.unlock();
        }
    }

    /** Canonical key for a local index path, so symlinked routes share one lock. */
    private static String canonicalIndexKey(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Path probe = absolute;
        while (probe != null && !Files.exists(probe)) {
            probe = probe.getParent();
        }
        if (probe == null) {
            return absolute.toString();
        }
        try {
            Path real = probe.toRealPath();
            return real.resolve(probe.relativize(absolute)).toString();
        } catch (IOException e) {
            return absolute.toString();
        }
    }

    /** Process-shared lock for one local index path, kept outside the repository tree. */
    private static Path indexLockFile(String key) {
        String name = com.jujin.jeno.store.ArtifactStore.sha256(
                key.getBytes(StandardCharsets.UTF_8)) + ".lock";
        return com.jujin.jeno.store.Paths.locks().resolve("index").resolve(name);
    }

    static Index parse(String text, String expectedName, String source) {
        Map<String, Object> root;
        try {
            root = TomlUtils.parse(text);
        } catch (RuntimeException e) {
            throw new IndexException("cannot parse " + source + " — " + e.getMessage(), e);
        }
        Set<String> allowed = Set.of("schemaVersion", "name", "versions");
        for (String key : root.keySet()) {
            if (!allowed.contains(key)) {
                throw new IndexException(source + ": unknown key '" + key
                        + "' — allowed: schemaVersion, name, versions");
            }
        }
        Object schema = root.get("schemaVersion");
        if (!(schema instanceof Long schemaVersion) || schemaVersion != SCHEMA_VERSION) {
            throw new IndexException(source + ": schemaVersion must be integer "
                    + SCHEMA_VERSION);
        }
        Object nameValue = root.get("name");
        if (!(nameValue instanceof String name) || name.isBlank()) {
            throw new IndexException(source + ": name must be a non-blank string");
        }
        String expectedShortName = NativeCoordinate.nameOf(expectedName);
        if (!name.equals(expectedShortName)) {
            throw new IndexException(source + ": index names '" + name
                    + "' but was read for '" + expectedName + "' (native name '"
                    + expectedShortName + "')");
        }
        Object versionsValue = root.get("versions");
        if (!(versionsValue instanceof List<?> rawVersions)) {
            throw new IndexException(source + ": versions must be a string array");
        }
        List<String> versions = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object raw : rawVersions) {
            if (!(raw instanceof String candidate) || candidate.isBlank()) {
                throw new IndexException(source + ": versions entries must be non-blank strings");
            }
            if (!Versions.isNativeSemver(candidate)) {
                throw new IndexException(source + ": version '" + candidate
                        + "' is not jeno-native semver");
            }
            if (!seen.add(candidate)) {
                throw new IndexException(source + ": version '" + candidate
                        + "' appears twice");
            }
            versions.add(candidate);
        }
        if (versions.isEmpty()) {
            throw new IndexException(source + ": versions must not be empty");
        }
        versions.sort(Versions::compare);
        return new Index(name, versions);
    }

    static String render(Index index) {
        StringBuilder out = new StringBuilder();
        out.append("schemaVersion = ").append(SCHEMA_VERSION).append('\n');
        out.append("name = ").append(string(index.name())).append('\n');
        out.append("versions = [");
        for (int i = 0; i < index.versions().size(); i++) {
            if (i > 0) {
                out.append(", ");
            }
            out.append(string(index.versions().get(i)));
        }
        out.append("]\n");
        return out.toString();
    }

    private static String fetch(Repository repository, String artifactName) {
        validateCoordinate(artifactName);
        if (repository.layout() != Repository.Layout.JENO) {
            throw new IndexException("index.jeno.toml only exists for jeno-layout repositories");
        }
        if (repository.isLocal()) {
            Path path = indexPath(repository, artifactName);
            if (!Files.isRegularFile(path)) {
                return null;
            }
            try {
                return Files.readString(path);
            } catch (IOException e) {
                throw new IndexException("cannot read " + path + " — " + e.getMessage(), e);
            }
        }
        String url = indexUrl(repository, artifactName);
        IndexException last = null;
        boolean missing = false;
        List<String> candidates;
        try {
            candidates = SourceMirrors.candidates(url);
        } catch (RuntimeException e) {
            throw new IndexException("cannot resolve a mirror for " + url + " — "
                    + e.getMessage(), e);
        }
        for (String candidate : candidates) {
            URI target;
            try {
                target = URI.create(candidate);
            } catch (IllegalArgumentException e) {
                last = new IndexException("invalid URL " + candidate + " — " + e.getMessage(), e);
                continue;
            }
            String authorization;
            try {
                authorization = ReadAuth.authorizationFor(candidate);
            } catch (IllegalArgumentException e) {
                throw new IndexException("cannot read credentials for " + candidate
                        + " — " + e.getMessage(), e);
            }
            try {
                HttpRequest.Builder request = HttpRequest.newBuilder(target)
                        .timeout(MetadataVersions.requestTimeout())
                        .GET();
                if (authorization != null) {
                    request.header("Authorization", authorization);
                }
                HttpResponse<String> response = HTTP.send(request.build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() == 200) {
                    return response.body();
                }
                if (response.statusCode() == 404) {
                    missing = true;
                    continue;
                }
                last = new IndexException(candidate + " answered " + response.statusCode());
            } catch (IOException e) {
                last = new IndexException("cannot fetch " + candidate + " — " + e.getMessage(), e);
            } catch (IllegalArgumentException e) {
                last = new IndexException("invalid HTTP request for " + candidate
                        + " — " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IndexException("interrupted fetching " + candidate, e);
            }
        }
        if (last != null) {
            throw last;
        }
        if (missing) {
            return null;
        }
        throw new IndexException("cannot fetch " + url);
    }

    private static void write(Repository repository, String coordinate, Index index) {
        validateCoordinate(coordinate);
        byte[] bytes = render(index).getBytes(StandardCharsets.UTF_8);
        if (repository.isLocal()) {
            Path path = indexPath(repository, coordinate);
            try {
                Files.createDirectories(path.getParent());
                AtomicFiles.write(path, bytes);
                return;
            } catch (IOException e) {
                throw new IndexException("cannot write " + path + " — " + e.getMessage(), e);
            }
        }
        String url = indexUrl(repository, coordinate);
        try {
            JenoUploads.put(url, "application/toml; charset=utf-8", bytes,
                    repository.insecure());
            byte[] readBack = JenoUploads.get(url, repository.insecure());
            if (!java.util.Arrays.equals(bytes, readBack)) {
                throw new IndexException(url + " read-back returned different bytes");
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IndexException("cannot write " + url + " — " + e.getMessage(), e);
        }
    }

    private static String indexUrl(Repository repository, String coordinate) {
        return repository.networkBase() + NativeCoordinate.pathOf(coordinate) + "/" + FILE;
    }

    private static void validateCoordinate(String coordinate) {
        if (!NativeCoordinate.isValidCoordinate(coordinate)) {
            throw new IndexException("artifact coordinate '" + coordinate
                    + "' must be a native coordinate: group/name or [a-z][a-z0-9-]*");
        }
    }

    private static Path indexPath(Repository repository, String coordinate) {
        return repository.directory(ArtifactLocations.projectRoot())
                .resolve(NativeCoordinate.pathOf(coordinate)).resolve(FILE);
    }

    private static String indexLocation(Repository repository, String coordinate) {
        return repository.isLocal() ? indexPath(repository, coordinate).toString()
                : indexUrl(repository, coordinate);
    }

    private static String string(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
