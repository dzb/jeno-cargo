package com.jujin.jeno.store;

import com.jujin.freeway.commons.toml.TomlUtils;
import com.jujin.jeno.project.Repository;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Read credentials for remote repositories. Credentials are deliberately kept
 * out of {@code jeno.toml}, descriptors and locks: they are a property of the
 * machine, never an artifact fact.
 *
 * <p>The default file is
 * {@code ${XDG_CONFIG_HOME:-~/.config}/jeno/credentials.toml}:
 *
 * <pre>
 * [hosts."nexus.example"]
 * token-env = "NEXUS_TOKEN"
 *
 * [hosts."github.com"]
 * token-env = "JENO_GITHUB_TOKEN"
 * </pre>
 *
 * <p>{@code token-env} is preferred. A literal {@code token} is accepted for
 * local tooling and tests; the file should then be mode 0600. The file is read
 * lazily and cached; set {@code -Djeno.credentials=<path>} to use another
 * location.
 */
public final class ReadAuth {

    private record Credential(String token, String tokenEnv) {}

    private static volatile Map<String, Credential> credentials;

    private ReadAuth() {}

    /** A bearer token for this URL, or null when none is configured. */
    public static String bearerFor(String url) {
        String token = tokenFor(url);
        if (token == null) {
            return null;
        }
        // Do not leak a read token to a cleartext non-loopback host unless the
        // operator explicitly opts in. The repository-level write opt-in does
        // not apply here because read URLs can come from a descriptor and have
        // no manifest repository entry to bind to.
        if (url.startsWith("http://") && !Repository.isLoopbackHttp(url)
                && !"1".equals(System.getenv("JENO_ALLOW_INSECURE_READ_TOKEN"))) {
            return null;
        }
        return token;
    }

    /** The configured token before the cleartext transport policy is applied. */
    static String tokenFor(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return null;
        }
        Credential credential = credentials().get(host.toLowerCase(Locale.ROOT));
        if (credential == null && "github.com".equalsIgnoreCase(host)) {
            String github = System.getenv("JENO_GITHUB_TOKEN");
            return github == null || github.isBlank() ? null : github;
        }
        if (credential == null) {
            return null;
        }
        if (credential.tokenEnv() != null && !credential.tokenEnv().isBlank()) {
            String value = System.getenv(credential.tokenEnv());
            return value == null || value.isBlank() ? null : value;
        }
        return credential.token() == null || credential.token().isBlank()
                ? null : credential.token();
    }

    /** The credential table, loaded once per process. */
    private static Map<String, Credential> credentials() {
        Map<String, Credential> loaded = credentials;
        if (loaded != null) {
            return loaded;
        }
        synchronized (ReadAuth.class) {
            if (credentials == null) {
                credentials = load(credentialsPath());
            }
            return credentials;
        }
    }

    /** Drop the cache after {@code jeno.credentials} changes (tests and embedding). */
    public static void reloadForTesting() {
        synchronized (ReadAuth.class) {
            credentials = null;
        }
    }

    private static Path credentialsPath() {
        String override = System.getProperty("jeno.credentials");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        String environment = System.getenv("JENO_CREDENTIALS");
        if (environment != null && !environment.isBlank()) {
            return Path.of(environment);
        }
        String xdg = System.getenv("XDG_CONFIG_HOME");
        Path config = xdg == null || xdg.isBlank()
                ? Path.of(System.getProperty("user.home"), ".config")
                : Path.of(xdg);
        return config.resolve("jeno").resolve("credentials.toml");
    }

    private static Map<String, Credential> load(Path file) {
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        Map<String, Object> root;
        try {
            root = TomlUtils.parse(Files.readString(file));
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("cannot read Jeno credentials from " + file
                    + " — " + e.getMessage(), e);
        }
        Object hosts = root.get("hosts");
        if (hosts == null) {
            return Map.of();
        }
        if (!(hosts instanceof Map<?, ?> table)) {
            throw new IllegalArgumentException(file + ": [hosts] must be a table");
        }
        Map<String, Credential> result = new HashMap<>();
        for (Map.Entry<?, ?> entry : table.entrySet()) {
            String host = String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT);
            if (host.isBlank()) {
                throw new IllegalArgumentException(file + ": credential host must not be blank");
            }
            if (!(entry.getValue() instanceof Map<?, ?> fields)) {
                throw new IllegalArgumentException(file + ": hosts." + host + " must be a table");
            }
            String token = string(fields.get("token"));
            String tokenEnv = string(fields.get("token-env"));
            if ((token == null || token.isBlank())
                    && (tokenEnv == null || tokenEnv.isBlank())) {
                throw new IllegalArgumentException(file + ": hosts." + host
                        + " needs token or token-env");
            }
            for (Object key : fields.keySet()) {
                if (!key.equals("token") && !key.equals("token-env")) {
                    throw new IllegalArgumentException(file + ": hosts." + host + "." + key
                            + " is not a key — allowed: token, token-env");
                }
            }
            result.put(host, new Credential(token, tokenEnv));
        }
        return Map.copyOf(result);
    }

    private static String string(Object value) {
        return value instanceof String text ? text : null;
    }
}
