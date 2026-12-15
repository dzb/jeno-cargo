package com.jujin.jeno.cli;

import com.jujin.jeno.store.PosixPermissions;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Atomic file replacement shared by project/repository writers.
 *
 * <p>Writes a sibling temp file and renames it over the target so readers
 * never observe a half-written file. A replaced regular file keeps its POSIX
 * permissions; a new file gets the ordinary world-readable default instead of
 * the owner-only mode {@link Files#createTempFile} creates. Symlinks are
 * replaced themselves, never written through.
 */
final class AtomicFiles {

    private static final Set<PosixFilePermission> READABLE =
            PosixFilePermissions.fromString("rw-r--r--");

    private AtomicFiles() {}

    static void write(Path target, String text) throws IOException {
        write(target, text.getBytes(StandardCharsets.UTF_8));
    }

    static void write(Path target, byte[] bytes) throws IOException {
        write(target, bytes, null);
    }

    /**
     * Writes atomically, optionally validating the staged temp file before it
     * replaces the target. A validator failure leaves the target untouched and
     * removes the temp file.
     */
    static void write(Path target, byte[] bytes,
                      java.util.function.Consumer<Path> validate) throws IOException {
        Path destination = target.toAbsolutePath();
        Path parent = destination.getParent();
        if (parent == null) {
            throw new IOException("cannot write " + target + " — no parent directory");
        }
        Set<PosixFilePermission> existing = null;
        if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
            try {
                existing = Files.getPosixFilePermissions(destination);
            } catch (UnsupportedOperationException | IOException ignored) {
                // no POSIX permissions here; use the readable default below
            }
        }
        Path temp = Files.createTempFile(parent,
                "." + destination.getFileName() + ".", ".tmp");
        boolean moved = false;
        try {
            PosixPermissions.trySet(temp, existing != null ? existing : READABLE);
            Files.write(temp, bytes);
            if (validate != null) {
                validate.accept(temp);
            }
            try {
                Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // best-effort cleanup; preserve the primary write failure
                }
            }
        }
    }
}
