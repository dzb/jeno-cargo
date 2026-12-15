package com.jujin.jeno.cli;

import com.jujin.jeno.project.Repository;
import com.jujin.jeno.store.ReadAuth;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * HTTP PUT/GET for jeno-layout repositories, shared by publish, release and
 * per-artifact index updates.
 *
 * <p>Uploads use PUT, not POST. The jeno layout gives every byte a final,
 * deterministic URL, and PUT makes that URL the resource itself: retrying an
 * interrupted publish is idempotent and the server does not have to invent a
 * name or return a Location. POST is the right verb for a server-assigned
 * upload endpoint or a multipart form, but that would require a host-specific
 * protocol and break jeno's "a repository is a URL" contract. A POST-only host
 * can expose a small PUT gateway if it wants to serve jeno repositories.
 */
final class JenoUploads {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private JenoUploads() {}

    private static URI uri(String url) throws IOException {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid URL " + url + ": " + e.getMessage(), e);
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IOException("repository uploads need an http/https URL, got " + url);
        }
        return uri;
    }

    /** One PUT with the generic binary content type. */
    static void put(String url, byte[] bytes) throws IOException, InterruptedException {
        put(url, "application/octet-stream", bytes, false);
    }

    /** One PUT with an explicit repository-level insecure-token opt-in. */
    static void put(String url, byte[] bytes, boolean allowInsecureToken)
            throws IOException, InterruptedException {
        put(url, "application/octet-stream", bytes, allowInsecureToken);
    }

    /** One PUT, treating 200/201/204 as success; JENO_PUBLISH_TOKEN is optional. */
    static void put(String url, String contentType, byte[] bytes)
            throws IOException, InterruptedException {
        put(url, contentType, bytes, false);
    }

    /**
     * The guarded form. A token may cross cleartext non-loopback HTTP only
     * when the repository itself opts in with {@code insecure = true}, or
     * when the process-wide {@code JENO_ALLOW_INSECURE_TOKEN=1} escape hatch
     * is explicitly set. The repository-local opt-in is preferred because it
     * binds the exception to one destination rather than every upload in the
     * process.
     */
    static void put(String url, String contentType, byte[] bytes,
                    boolean allowInsecureToken)
            throws IOException, InterruptedException {
        String token = System.getenv("JENO_PUBLISH_TOKEN");
        if (token != null && !token.isBlank() && !tokenMayCrossCleartext(url, allowInsecureToken)) {
            throw new IOException("refusing to send JENO_PUBLISH_TOKEN over plain HTTP ("
                    + url + ") — declare the target repository with insecure = true, "
                    + "or set JENO_ALLOW_INSECURE_TOKEN=1 only for a trusted LAN");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(url))
                .timeout(MetadataVersions.requestTimeout())
                .header("Content-Type", contentType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        } else {
            // A private Maven/Jeno host may use Basic auth. credentials.toml
            // supplies the optional fallback when JENO_PUBLISH_TOKEN is absent.
            String authorization = ReadAuth.authorizationFor(url, allowInsecureToken);
            if (authorization != null) {
                builder.header("Authorization", authorization);
            }
        }
        HttpResponse<String> response = HTTP.send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (status != 200 && status != 201 && status != 204) {
            throw new IOException("server answered " + status
                    + (response.body().isBlank() ? "" : ": " + response.body().substring(
                            0, Math.min(200, response.body().length()))));
        }
    }

    /** Whether a URL would put the bearer token on an unencrypted LAN. */
    static boolean isCleartextNonLoopback(String url) {
        return url != null && url.startsWith("http://")
                && !Repository.isLoopbackHttp(url);
    }

    /**
     * The single token-transport policy, exposed so repository-local opt-in can
     * be tested without mutating the process environment.
     */
    static boolean tokenMayCrossCleartext(String url, boolean allowInsecureToken) {
        return !isCleartextNonLoopback(url)
                || allowInsecureToken
                || "1".equals(System.getenv("JENO_ALLOW_INSECURE_TOKEN"));
    }

    /** One GET that treats 404 as absence and preserves every other failure. */
    static byte[] getIfExists(String url) throws IOException, InterruptedException {
        return getIfExists(url, false);
    }

    /** Same, with the repository-level cleartext token opt-in. */
    static byte[] getIfExists(String url, boolean allowInsecureToken)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(url))
                .timeout(MetadataVersions.requestTimeout())
                .GET();
        String authorization = null;
        String publishToken = System.getenv("JENO_PUBLISH_TOKEN");
        if (publishToken != null && !publishToken.isBlank()
                && (!isCleartextNonLoopback(url) || allowInsecureToken
                || "1".equals(System.getenv("JENO_ALLOW_INSECURE_TOKEN")))) {
            authorization = "Bearer " + publishToken;
        }
        if (authorization == null) {
            authorization = ReadAuth.authorizationFor(url, allowInsecureToken);
        }
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        HttpResponse<byte[]> response = HTTP.send(builder.build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() == 404) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw new IOException(url + " answered " + response.statusCode());
        }
        return response.body();
    }

    /** One GET; the release read-back check. */
    static byte[] get(String url) throws IOException, InterruptedException {
        return get(url, false);
    }

    /** Same, with the repository-level cleartext token opt-in. */
    static byte[] get(String url, boolean allowInsecureToken) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(url))
                .timeout(MetadataVersions.requestTimeout())
                .GET();
        String authorization = null;
        String publishToken = System.getenv("JENO_PUBLISH_TOKEN");
        if (publishToken != null && !publishToken.isBlank()
                && (!isCleartextNonLoopback(url) || allowInsecureToken
                || "1".equals(System.getenv("JENO_ALLOW_INSECURE_TOKEN")))) {
            authorization = "Bearer " + publishToken;
        }
        if (authorization == null) {
            authorization = ReadAuth.authorizationFor(url, allowInsecureToken);
        }
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        HttpResponse<byte[]> response = HTTP.send(builder.build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new IOException(url + " answered " + response.statusCode());
        }
        return response.body();
    }
}
