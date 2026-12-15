package com.jujin.jeno.cli;

import com.jujin.jeno.store.ArtifactStore;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

/**
 * One lock per project, shared by the commands that write or delete
 * {@code target/}: {@code build}, {@code test} and {@code clean}.
 *
 * <p>They rewrite the same tree in place — a build fills {@code target/classes},
 * a test run deletes and refills {@code target/test-classes}, a clean removes
 * the whole directory. Without a lock, a second command pulls files out from
 * under a running fork (a lazily loaded class dies with
 * {@code NoClassDefFoundError}) or deletes output mid-build.
 *
 * <p>The lock file lives under {@code ~/.jeno/locks/}, never inside the project:
 * a lock inside {@code target/} is deleted by the very command that needs it,
 * and a new process would then lock a different inode — no one would be
 * waiting on anyone.
 */
final class ProjectLock {

    /**
     * One JVM-wide queue for project locks: a thread holding one project lock
     * may nest another project's lock, so per-stripe queues in opposite orders
     * could deadlock; serializing in-process acquisition makes nesting safe.
     */
    private static final ReentrantLock IN_PROCESS = new ReentrantLock();

    /** Lock paths this thread already holds, so a nested same-project call is reentrant. */
    private static final ThreadLocal<java.util.Set<Path>> HELD = new ThreadLocal<>();

    /**
     * Where lock files live. The default comes from {@link com.jujin.jeno.store.Paths};
     * tests point it at a scratch directory so a suite run does not litter the
     * real home with one file per fixture project.
     */
    private static volatile Path root = com.jujin.jeno.store.Paths.locks();

    private ProjectLock() {}

    /**
     * {@code ~/.jeno/locks/<sha256(real path)>.lock} — keyed by the canonical
     * path, so two symlinked routes into one project are one lock.
     */
    static Path lockFile(Path projectDir) {
        String key = canonical(projectDir).toString();
        return root.resolve(ArtifactStore.sha256(key.getBytes(StandardCharsets.UTF_8)) + ".lock");
    }

    /** Tests only: keep lock files in a scratch directory. */
    static void useRoot(Path lockRoot) {
        root = lockRoot.toAbsolutePath().normalize();
    }

    /** Back to the real locks root. */
    static void useUserRoot() {
        root = com.jujin.jeno.store.Paths.locks();
    }

    /** The project's real path, so aliases of one project share a lock. */
    static Path canonical(Path projectDir) {
        try {
            return projectDir.toRealPath();
        } catch (IOException e) {
            return projectDir.toAbsolutePath().normalize();
        }
    }

    /**
     * Runs {@code body} while holding the project's lock and returns its exit
     * code. The in-process queue comes first: two callers in one JVM cannot
     * wait on the same OS file lock (the JVM reports it as overlapping and
     * throws), while the file lock covers other processes.
     */
    static int with(Path projectDir, IntSupplier body) {
        Path lockPath = lockFile(projectDir);
        try {
            Files.createDirectories(lockPath.getParent());
        } catch (IOException e) {
            System.err.println(Ui.errPrefix() + "cannot create " + lockPath.getParent()
                    + " — " + e.getMessage());
            return 1;
        }
        java.util.Set<Path> held = HELD.get();
        if (held == null) {
            held = new java.util.HashSet<>();
            HELD.set(held);
        }
        IN_PROCESS.lock();
        boolean alreadyHeld = held.contains(lockPath);
        if (alreadyHeld) {
            try {
                return body.getAsInt();
            } finally {
                IN_PROCESS.unlock();
            }
        }
        held.add(lockPath);
        try {
            try (FileChannel channel = FileChannel.open(lockPath,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock lock = channel.lock()) {
                if (!lock.isValid()) {
                    throw new IOException("cannot acquire project lock " + lockPath);
                }
                // a sidecar, written once: `jeno cache prune` can then tell a dead
                // project's lock from a live one. Old empty files stay empty.
                if (channel.size() == 0) {
                    String project = "project=" + canonical(projectDir) + "\n";
                    channel.write(java.nio.ByteBuffer.wrap(
                            project.getBytes(StandardCharsets.UTF_8)));
                }
                return body.getAsInt();
            } catch (IOException e) {
                System.err.println(Ui.errPrefix() + "cannot lock " + lockPath + " — " + e.getMessage());
                return 1;
            } finally {
                held.remove(lockPath);
                if (held.isEmpty()) {
                    HELD.remove();
                }
            }
        } finally {
            IN_PROCESS.unlock();
        }
    }
}
