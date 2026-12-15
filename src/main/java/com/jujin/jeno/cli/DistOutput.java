package com.jujin.jeno.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * One place that removes a command's previous output for this project and
 * version, so a rerun never leaves a stale artifact beside a fresh one.
 *
 * <p>{@code target/dist/} accumulates by design — it holds deliverables, not
 * intermediates — which means an old jar from a different command, or a
 * directory from a previous bundle of the same version, survives a rebuild
 * unless the writer clears it. A stale jar looks like a current one: same
 * name, different bytes.
 *
 * <p>Two callers, two intents. A writer clears only the paths its own run and
 * version own — a single artifact file ({@code package}, and the descriptor and
 * checksum of {@code publish}), or this version's bundle directory plus its
 * tar.gz ({@code bundle}). {@code jeno clean --dist} calls it on {@code target/dist/}
 * itself, because the user asked for the whole directory to go. Writers must
 * keep their own paths precise; removing the directory is a decision only a
 * human makes.
 */
final class DistOutput {

    private DistOutput() {}

    /** Deletes {@code target} recursively; a missing path is fine. */
    static void clear(Path target) throws IOException {
        // A symlink is removed itself — never followed into its target tree.
        if (Files.isSymbolicLink(target)) {
            Files.deleteIfExists(target);
            return;
        }
        if (!Files.exists(target)) {
            return;
        }
        if (Files.isRegularFile(target)) {
            Files.delete(target);
            return;
        }
        Files.walkFileTree(target, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(
                    Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                Files.deleteIfExists(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc)
                    throws IOException {
                if (Files.isSymbolicLink(file)) {
                    Files.deleteIfExists(file);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                throw exc;
            }

            @Override
            public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException exc)
                    throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * The deliverables directory: {@code target/dist/}, inside the build output
     * it is a product of. One place decides this — package, bundle and publish
     * follow.
     */
    static Path dist(Path projectDir) throws IOException {
        Path dist = projectDir.resolve("target/dist");
        if (Files.isSymbolicLink(dist)) {
            throw new IOException("target/dist must not be a symbolic link — remove the link"
                    + " and run again");
        }
        Files.createDirectories(dist);
        return dist;
    }

    /** The pre-A1 {@code dist/} at the project root, if anything is still there. */
    static boolean legacyPresent(Path projectDir) {
        Path legacy = projectDir.resolve("dist");
        try (Stream<Path> entries = Files.list(legacy)) {
            return entries.findAny().isPresent();
        } catch (IOException e) {
            return false;
        }
    }

    /** One line, non-blocking: the old directory is no longer read. */
    static void warnLegacy(Path projectDir) {
        if (legacyPresent(projectDir)) {
            System.err.println(Ui.errPrefix() + "the old dist/ at the project root is no longer read — "
                    + "deliverables go to target/dist; remove it when convenient");
        }
    }
}
