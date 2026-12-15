package com.jujin.jeno.cli;

import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.store.ReadAuth;
import com.jujin.jeno.store.SourceMirrors;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code maven-metadata.xml}'s version list, straight from the repository —
 * the one fact Maven's layout exposes that jeno's own descriptor formats do not
 * repeat.
 *
 * <p>Shared by {@code jeno add} (choosing a version to declare) and
 * {@code jeno outdated} (comparing what is pinned against what exists), so both
 * answer "which versions are there" the same way — including the HTTP/file
 * fetch itself ({@link #text}), so the repository's wire format is read by one
 * piece of code.
 */
final class MetadataVersions {

    /**
     * A repository that accepts the connection and then never answers would
     * otherwise hang the command forever. Ten seconds is enough for DNS and a
     * TCP handshake over any link that is going to work; thirty is generous for
     * a slow mirror to produce headers, and short enough that a user does not
     * sit staring. The request timeout is read per call so a test can prove the
     * bound in under a second instead of waiting out the real one.
     */
    private static final java.time.Duration CONNECT_TIMEOUT =
            java.time.Duration.ofSeconds(10);

    // HTTP/1.1 on purpose: version lists are small single documents, and HTTP/2
    // failed on the real network where HTTP/1.1 was stable on every attempt.
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(CONNECT_TIMEOUT)
            .build();

    /**
     * The request timeout, clamped to 100 ms … 120 s. The property exists so a
     * test can prove the bound quickly; it must never turn the tool into a
     * patient waiter — 0 or a negative value would mean "no deadline" and a
     * huge one is a hang by another name, so out-of-range values are raised or
     * capped instead of trusted.
     */
    static java.time.Duration requestTimeout() {
        long millis = Long.getLong("jeno.http.request.timeout.ms", 30_000L);
        millis = Math.max(100L, Math.min(120_000L, millis));
        return java.time.Duration.ofMillis(millis);
    }

    private MetadataVersions() {}

    /**
     * Every version listed for a Central coordinate, in document order.
     * Throws with the URL when the metadata cannot be read.
     */
    static List<String> central(String coordinate) {
        int colon = coordinate.indexOf(':');
        if (colon < 0) {
            throw new IllegalArgumentException("'" + coordinate
                    + "' must be group:artifact");
        }
        String group = coordinate.substring(0, colon);
        String artifactId = coordinate.substring(colon + 1);
        int classifier = artifactId.indexOf(':');
        if (classifier >= 0) {
            artifactId = artifactId.substring(0, classifier);
        }
        return from(ArtifactLocations.centralBase(), group, artifactId);
    }

    /** Every version listed under {@code base/group/path/artifact/maven-metadata.xml}. */
    static List<String> from(String base, String group, String artifactId) {
        group = mavenPart(group, "groupId");
        artifactId = mavenPart(artifactId, "artifactId");
        String root = base.endsWith("/") ? base : base + "/";
        String url = root + group.replace('.', '/') + "/" + artifactId + "/maven-metadata.xml";
        return parse(text(url), url);
    }

    private static String mavenPart(String value, String what) {
        if (value == null || value.isBlank() || value.equals(".") || value.equals("..")
                || value.contains("..")
                || !value.matches("[A-Za-z0-9_.-]+")) {
            throw new IllegalArgumentException(what + " '" + value
                    + "' is not a valid Maven path segment");
        }
        return value;
    }

    private static final int MAX_METADATA_CHARS = 2 * 1024 * 1024;

    /** The version list in a metadata document; public for tests. */
    static List<String> parse(String xml, String url) {
        if (xml == null || xml.length() > MAX_METADATA_CHARS) {
            throw new IllegalStateException("maven-metadata.xml from " + url
                    + " is too large (max " + MAX_METADATA_CHARS + " characters)");
        }
        List<String> versions = new ArrayList<>();
        try {
            XMLInputFactory factory = XMLInputFactory.newFactory();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
            factory.setProperty(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setProperty(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            XMLStreamReader reader = factory.createXMLStreamReader(new StringReader(xml));
            List<String> parents = new ArrayList<>();
            List<String> versionList = List.of("metadata", "versioning", "versions");
            try {
                while (reader.hasNext()) {
                    int event = reader.next();
                    if (event == XMLStreamReader.DTD) {
                        throw new IllegalStateException("maven-metadata.xml must not contain a DTD");
                    }
                    if (event == XMLStreamReader.START_ELEMENT) {
                        String name = reader.getLocalName();
                        if ("version".equals(name) && parents.equals(versionList)) {
                            String version = reader.getElementText().trim();
                            if (!version.isEmpty()) {
                                versions.add(version);
                            }
                        } else {
                            parents.add(name);
                        }
                    } else if (event == XMLStreamReader.END_ELEMENT) {
                        parents.remove(parents.size() - 1);
                    }
                }
            } finally {
                reader.close();
            }
            return versions;
        } catch (Exception e) {
            throw new IllegalStateException("cannot read maven-metadata.xml from " + url, e);
        }
    }

    private static URI uri(String url) {
        return URI.create(url);
    }

    /** One GET (or {@code file:} read) — metadata here, the Central index in {@code jeno add}. */
    static String text(String url) {
        if (url.startsWith("file:/")) {
            try {
                return Files.readString(Path.of(URI.create(url)));
            } catch (IOException | RuntimeException e) {
                throw new IllegalStateException("cannot read " + url, e);
            }
        }
        IllegalStateException last = null;
        List<String> candidates;
        try {
            candidates = SourceMirrors.candidates(url);
        } catch (RuntimeException e) {
            throw new IllegalStateException("cannot resolve a mirror for " + url + " — "
                    + e.getMessage(), e);
        }
        for (String candidate : candidates) {
            URI target;
            try {
                target = uri(candidate);
            } catch (IllegalArgumentException e) {
                last = new IllegalStateException("invalid URL " + candidate
                        + " — " + e.getMessage(), e);
                continue;
            }
            String authorization;
            try {
                authorization = ReadAuth.authorizationFor(candidate);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("cannot read credentials for " + candidate
                        + " — " + e.getMessage(), e);
            }
            try {
                HttpRequest.Builder request = HttpRequest.newBuilder(target)
                        .timeout(requestTimeout())
                        .GET();
                if (authorization != null) {
                    request.header("Authorization", authorization);
                }
                HttpResponse<String> response = HTTP.send(request.build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return response.body();
                }
                last = new IllegalStateException(candidate + " answered " + response.statusCode());
            } catch (IOException e) {
                last = new IllegalStateException("cannot fetch " + candidate
                        + " — " + e.getMessage(), e);
            } catch (IllegalArgumentException e) {
                last = new IllegalStateException("invalid HTTP request for " + candidate
                        + " — " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted fetching " + candidate, e);
            }
        }
        throw last == null ? new IllegalStateException("cannot fetch " + url) : last;
    }
}
