package com.jujin.jeno.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * minisign signing for release assets: the tar, the bootstrap setup and
 * {@code release.json}. The secret key is never printed and never copied into
 * the repository; jeno only invokes the user's minisign binary.
 *
 * <p>Signing is opt-in: {@code jeno release} is unsigned by default, while
 * {@code --sign} requires {@code JENO_MINISIGN_KEY}. {@code JENO_MINISIGN_PUBKEY}
 * is optional and is derived with {@code minisign -R} when absent;
 * {@code JENO_MINISIGN} names the binary (default {@code minisign}).
 */
final class ReleaseSigner {

    /** Whether a release will be signed, and the public key to embed. */
    record Preview(boolean signed, String publicKey) {}

    /** A signing attempt that must stop the release. */
    static final class SigningException extends RuntimeException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;
        SigningException(String message) {
            super(message);
        }
    }

    private ReleaseSigner() {}

    /**
     * Decides whether this release is signed and obtains the public key. This
     * runs before any file is written so a missing key fails early when signing
     * was requested. Without {@code --sign}, releases are unsigned and any key
     * in the environment is ignored.
     */
    static Preview prepare(boolean sign) {
        if (!sign) {
            return new Preview(false, null);
        }
        String key = setting("JENO_MINISIGN_KEY", "jeno.minisign.key");
        String binary = setting("JENO_MINISIGN", "jeno.minisign.bin");
        if (binary == null) {
            binary = "minisign";
        }
        if (key == null || key.isBlank()) {
            throw new SigningException("--sign requires JENO_MINISIGN_KEY (and a working"
                    + " minisign binary); omit --sign for an unsigned release");
        }
        Path keyFile = keyPath(key);
        if (!Files.isRegularFile(keyFile)) {
            throw new SigningException("JENO_MINISIGN_KEY points at " + key + ", which is not a file");
        }
        return new Preview(true, publicKey(binary, keyFile));
    }

    /** Signs {@code files} into {@code releaseDir} as {@code <name>.minisig}. */
    static List<Path> sign(Path releaseDir, List<Path> files, Preview preview) {
        if (!preview.signed()) {
            return List.of();
        }
        String key = setting("JENO_MINISIGN_KEY", "jeno.minisign.key");
        if (key == null || key.isBlank()) {
            throw new SigningException("--sign requires JENO_MINISIGN_KEY (and a working"
                    + " minisign binary); omit --sign for an unsigned release");
        }
        String binary = setting("JENO_MINISIGN", "jeno.minisign.bin");
        if (binary == null) {
            binary = "minisign";
        }
        Path keyFile = keyPath(key);
        if (!Files.isRegularFile(keyFile)) {
            throw new SigningException("JENO_MINISIGN_KEY points at " + key + ", which is not a file");
        }
        List<Path> signatures = new ArrayList<>();
        for (Path file : files) {
            Path signature = releaseDir.resolve(file.getFileName() + ".minisig");
            signFile(binary, keyFile, file, signature);
            signatures.add(signature);
        }
        return List.copyOf(signatures);
    }

    private static Path keyPath(String value) {
        try {
            return Path.of(value);
        } catch (RuntimeException e) {
            throw new SigningException("JENO_MINISIGN_KEY is not a valid path — "
                    + e.getMessage());
        }
    }

    /** Verifies one file against its signature with the given public key. */
    static void verify(Path file, Path signature, String publicKey) {
        String binary = setting("JENO_MINISIGN", "jeno.minisign.bin");
        if (binary == null) {
            binary = "minisign";
        }
        run(List.of(binary, "-V", "-q", "-P", publicKey, "-m", file.toString(),
                "-x", signature.toString()), "signature verification failed for "
                + file.getFileName());
    }

    /** The public key's base64 line, from the env file or derived from the secret. */
    private static String publicKey(String binary, Path keyFile) {
        String declared = setting("JENO_MINISIGN_PUBKEY", "jeno.minisign.pubkey");
        try {
            if (declared != null && !declared.isBlank()) {
                Path declaredPath;
                try {
                    declaredPath = Path.of(declared);
                } catch (RuntimeException e) {
                    throw new SigningException("JENO_MINISIGN_PUBKEY is not a valid path — "
                            + e.getMessage());
                }
                return publicKeyLine(declaredPath);
            }
            // minisign -R refuses to overwrite its output path, so create a
            // directory and give it a path that does not exist yet.
            Path tempDir = Files.createTempDirectory("jeno-minisign-");
            Path derived = tempDir.resolve("public-key.pub");
            try {
                run(List.of(binary, "-R", "-s", keyFile.toString(),
                        "-p", derived.toString()), "could not derive the minisign public key");
                return publicKeyLine(derived);
            } finally {
                try {
                    Files.deleteIfExists(derived);
                } catch (IOException ignored) {
                    // best-effort cleanup of the derived public key file
                }
                try {
                    Files.deleteIfExists(tempDir);
                } catch (IOException ignored) {
                    // best-effort cleanup of the temporary directory
                }
            }
        } catch (IOException e) {
            throw new SigningException("cannot read the minisign public key — " + e.getMessage());
        }
    }

    /** Environment first, then a system property for tests and CI. */
    private static String setting(String environment, String property) {
        String value = System.getenv(environment);
        if (value != null && !value.isBlank()) {
            return value;
        }
        return System.getProperty(property);
    }

    /** The last non-comment line of a minisign public key file. */
    private static String publicKeyLine(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file);
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i).strip();
            if (!line.isEmpty() && !line.startsWith("untrusted comment:")) {
                if (!line.matches("[A-Za-z0-9+/]{8,}={0,2}")) {
                    throw new SigningException("the minisign public key in " + file
                            + " is not a base64 key line");
                }
                return line;
            }
        }
        throw new SigningException("no public key in " + file);
    }

    private static void signFile(String binary, Path keyFile, Path file, Path signature) {
        try {
            Files.createDirectories(signature.getParent());
            // Delete first: an existing symlink is replaced, never written through.
            Files.deleteIfExists(signature);
        } catch (IOException e) {
            throw new SigningException("cannot write " + signature + " — " + e.getMessage());
        }
        run(List.of(binary, "-S", "-q", "-s", keyFile.toString(),
                "-m", file.toString(), "-x", signature.toString()),
                "signing " + file.getFileName() + " failed");
    }

    /** Runs minisign, reporting its own stderr when it fails. */
    private static void run(List<String> command, String what) {
        Process process = null;
        java.io.ByteArrayOutputStream errors = new java.io.ByteArrayOutputStream();
        try {
            process = new ProcessBuilder(command)
                    .redirectInput(ProcessBuilder.Redirect.INHERIT)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.PIPE)
                    .start();
            Process running = process;
            Thread drain = new Thread(() -> {
                try (var in = running.getInputStream()) {
                    in.transferTo(errors);
                } catch (IOException ignored) {
                    // process teardown closes the pipe; exit status is the useful fact
                }
            }, "minisign-output");
            drain.setDaemon(true);
            drain.start();
            if (!process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                drain.join(1000);
                throw new SigningException(what + " — minisign timed out");
            }
            drain.join(1000);
            if (process.exitValue() != 0) {
                String detail = errors.toString(java.nio.charset.StandardCharsets.UTF_8).strip();
                throw new SigningException(what + (detail.isBlank() ? "" : " — " + detail));
            }
        } catch (IOException e) {
            if (process != null) {
                process.destroyForcibly();
            }
            throw new SigningException(what + " — cannot run minisign (" + e.getMessage()
                    + "); set JENO_MINISIGN or install it");
        } catch (InterruptedException e) {
            if (process != null) {
                process.destroyForcibly();
            }
            Thread.currentThread().interrupt();
            throw new SigningException(what + " — interrupted");
        }
    }
}
