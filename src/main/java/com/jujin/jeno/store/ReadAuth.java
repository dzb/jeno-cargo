package com.jujin.jeno.store;

import com.jujin.freeway.commons.toml.TomlUtils;
import com.jujin.jeno.project.Repository;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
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
 *
 * [hosts."nexus.example"]
 * username-env = "NEXUS_USER"
 * password-env = "NEXUS_PASSWORD"
 * </pre>
 *
 * <p>{@code token-env}/{@code username-env}/{@code password-env} are preferred.
 * Literal values are accepted for local tooling and tests; the file should then
 * be mode 0600. The file is read lazily and cached; set
 * {@code -Djeno.credentials=<path>} to use another location.
 */
public final class ReadAuth {

    private record Credential(String token, String tokenEnv,
                               String username, String usernameEnv,
                               String password, String passwordEnv) {}

    private static volatile Map<String, Credential> credentials;

    private ReadAuth() {}

    /**
     * A complete Authorization header value for this URL, or null when none is
     * configured. Bearer tokens are preferred; username/password credentials
     * produce HTTP Basic, which is common for Nexus/Artifactory.
     */
    public static String authorizationFor(String url) {
        return authorizationFor(url, false);
    }

    /**
     * Same, with a caller-provided cleartext opt-in. This is used only when a
     * repository target explicitly sets {@code insecure = true} for its write
     * and readback path.
     */
    public static String authorizationFor(String url, boolean allowInsecureToken) {
        Credential credential = credentialFor(url);
        if (credential == null) {
            return null;
        }
        String token = resolve(credential.token(), credential.tokenEnv());
        String authorization;
        if (token != null) {
            authorization = "Bearer " + token;
        } else {
            String username = resolve(credential.username(), credential.usernameEnv());
            String password = resolve(credential.password(), credential.passwordEnv());
            if (username == null || password == null) {
                return null;
            }
            String basic = Base64.getEncoder().encodeToString(
                    (username + ":" + password).getBytes(StandardCharsets.UTF_8));
            authorization = "Basic " + basic;
        }
        // Do not leak credentials to a cleartext non-loopback host unless the
        // operator explicitly opts in. Read URLs can come from a descriptor and
        // have no manifest repository entry to bind the policy to.
        if (Repository.isCleartextHttp(url) && !Repository.isLoopbackHttp(url)
                && !allowInsecureToken
                && !"1".equals(System.getenv("JENO_ALLOW_INSECURE_READ_TOKEN"))) {
            return null;
        }
        return authorization;
    }

    /** A bearer token for legacy callers/tests; Basic credentials return null. */
    public static String bearerFor(String url) {
        String authorization = authorizationFor(url);
        return authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring("Bearer ".length()) : null;
    }

    /** The configured bearer token before transport/header formation. */
    static String tokenFor(String url) {
        Credential credential = credentialFor(url);
        return credential == null ? null
                : resolve(credential.token(), credential.tokenEnv());
    }

    private static Credential credentialFor(String url) {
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
        String hostKey = host.toLowerCase(Locale.ROOT);
        String authority = hostKey + (uri.getPort() >= 0 ? ":" + uri.getPort() : "");
        Credential credential = credentials().get(authority);
        if (credential == null) {
            // Host-only is the convenient default; host:port is the precise
            // scope when one host serves repositories with different tokens.
            credential = credentials().get(hostKey);
        }
        if (credential == null && "github.com".equalsIgnoreCase(host)) {
            String github = System.getenv("JENO_GITHUB_TOKEN");
            if (github != null && !github.isBlank()) {
                return new Credential(github, null, null, null, null, null);
            }
        }
        return credential;
    }

    private static String resolve(String literal, String environment) {
        if (environment != null && !environment.isBlank()) {
            String value = System.getenv(environment);
            return value == null || value.isBlank() ? null : value;
        }
        return literal == null || literal.isBlank() ? null : literal;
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
        Path config = Paths.xdgOr(System.getenv("XDG_CONFIG_HOME"),
                Path.of(System.getProperty("user.home"), ".config"));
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
        for (String key : root.keySet()) {
            if (!key.equals("hosts")) {
                throw new IllegalArgumentException(file + ": unknown section [" + key
                        + "] — allowed: hosts");
            }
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
            if (host.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))
                    || host.contains("/") || host.contains("@")) {
                throw new IllegalArgumentException(file + ": hosts." + host
                        + " is not a host[:port] key");
            }
            if (!(entry.getValue() instanceof Map<?, ?> fields)) {
                throw new IllegalArgumentException(file + ": hosts." + host + " must be a table");
            }
            for (Object key : fields.keySet()) {
                if (!key.equals("token") && !key.equals("token-env")
                        && !key.equals("username") && !key.equals("username-env")
                        && !key.equals("password") && !key.equals("password-env")) {
                    throw new IllegalArgumentException(file + ": hosts." + host + "." + key
                            + " is not a key — allowed: token, token-env, username, "
                            + "username-env, password, password-env");
                }
            }
            if (result.containsKey(host)) {
                throw new IllegalArgumentException(file + ": hosts." + host
                        + " is declared more than once");
            }
            String token = string(fields.get("token"), file, host, "token");
            String tokenEnv = string(fields.get("token-env"), file, host, "token-env");
            String username = string(fields.get("username"), file, host, "username");
            String usernameEnv = string(fields.get("username-env"), file, host, "username-env");
            String password = string(fields.get("password"), file, host, "password");
            String passwordEnv = string(fields.get("password-env"), file, host, "password-env");
            boolean bearer = nonBlank(token) || nonBlank(tokenEnv);
            boolean basic = nonBlank(username) || nonBlank(usernameEnv)
                    || nonBlank(password) || nonBlank(passwordEnv);
            if (bearer && basic) {
                throw new IllegalArgumentException(file + ": hosts." + host
                        + " must choose bearer (token/token-env) or basic "
                        + "(username/username-env + password/password-env)");
            }
            if (!bearer && !basic) {
                throw new IllegalArgumentException(file + ": hosts." + host
                        + " needs token/token-env or username/password credentials");
            }
            if (basic && !(nonBlank(username) || nonBlank(usernameEnv))
                    || basic && !(nonBlank(password) || nonBlank(passwordEnv))) {
                throw new IllegalArgumentException(file + ": hosts." + host
                        + " basic credentials need username and password");
            }
            result.put(host, new Credential(token, tokenEnv, username, usernameEnv,
                    password, passwordEnv));
        }
        return Map.copyOf(result);
    }

    private static String string(Object value, Path file, String host, String field) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(file + ": hosts." + host + "." + field
                    + " must be a string");
        }
        return text;
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }
}
