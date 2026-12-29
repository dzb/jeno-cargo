package com.jujin.jeno.cli;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.jeno.pom.PomSource;
import com.jujin.jeno.project.DescriptorSource;
import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.ProjectReader;
import com.jujin.jeno.project.Repository;
import com.jujin.jeno.project.Species;
import com.jujin.jeno.resolve.ArtifactLocations;
import com.jujin.jeno.resolve.LockFile;
import com.jujin.jeno.resolve.Resolver;
import com.jujin.jeno.resolve.ResolvedGraph;
import com.jujin.jeno.store.ArtifactStore;
import com.jujin.jeno.store.StoreException;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * The lock flow shared by {@code jeno lock} and {@code jeno add}: resolve the
 * graph, download every remote byte into the store, pin remote digests into
 * jeno.lock, and record local-repository rows as live path sources without
 * digests (SPEC.md §4). One owner of the "lock" fact — the command is the
 * shell around it.
 */
public final class LockService {

    private final ArtifactStore store;
    private final PomSource pomSource;
    private final DescriptorSource descriptorSource;

    @Inject
    public LockService(ArtifactStore store, PomSource pomSource,
                       DescriptorSource descriptorSource) {
        this.store = store;
        this.pomSource = pomSource;
        this.descriptorSource = descriptorSource;
    }

    /**
     * A resolution that is ready to be written: the graph, the manifest text it
     * came from, and the lock text. Producing it touches only the store, never
     * the project, so a caller can decide afterwards whether to commit.
     */
    public record Prepared(ResolvedGraph graph, String jenoToml, String lockText) {}

    /**
     * Parses {@code jenoTomlText}, resolves it and puts every byte in the store,
     * but writes nothing into the project. {@code add}/{@code remove} call this
     * with the edited manifest so a failure leaves the disk untouched.
     */
    /**
     * The project-scoped spelling: relative local repositories in the manifest
     * resolve against {@code projectDir} for the duration of preparation.
     */
    public Prepared prepare(Path projectDir, String jenoTomlText) {
        return com.jujin.jeno.resolve.ArtifactLocations.withProjectRoot(projectDir,
                () -> prepare(jenoTomlText));
    }

    public Prepared prepare(String jenoTomlText) {
        JenoProject project = ProjectReader.parse(jenoTomlText);
        ResolvedGraph graph = Resolver.resolve(project, pomSource, descriptorSource);
        for (ResolvedGraph.ResolvedArtifact artifact : graph.artifacts()) {
            boolean local = Repository.isLocalSource(artifact.source())
                    || artifact.jarUrl().startsWith("file:");
            if (local) {
                // Local repositories are live path sources: v5 rows carry no
                // digest, so repackaging a vendored jar never rewrites a
                // consumer's lockfile (and the old bytes are not kept in the
                // content-addressed store). Still fail early if the jar is gone.
                requireLocalJar(artifact.jarUrl());
                continue;
            }
            store.ensure(artifact.jarUrl(), ArtifactStore.Kind.JAR);
            if (artifact.metadataUrl() != null) {
                store.ensure(artifact.metadataUrl(), metadataKind(artifact));
            }
        }
        return new Prepared(graph, jenoTomlText, LockFile.serialize(graph, store::digestOf));
    }

    /**
     * Writes the manifest, then the lock. If the lock cannot be written the old
     * manifest bytes go back, so the project never keeps a declaration whose
     * lock was never produced.
     */
    public void commit(Path projectDir, Prepared prepared) {
        Path manifest = projectDir.resolve("jeno.toml");
        boolean existed = Files.exists(manifest);
        String previous = null;
        try {
            if (existed) {
                previous = Files.readString(manifest);
            }
        } catch (IOException ignored) {
            // unreadable manifest: nothing safe to restore if the write fails
        }
        try {
            writeAtomically(manifest, prepared.jenoToml());
        } catch (RuntimeException e) {
            restore(manifest, existed, previous);
            throw e;
        }
        try {
            writeAtomically(projectDir.resolve("jeno.lock"), prepared.lockText());
        } catch (RuntimeException e) {
            restore(manifest, existed, previous);
            throw e;
        }
    }

    /** The lock command's flow: read the manifest, prepare, commit. */
    public ResolvedGraph refresh(Path projectDir) {
        String text;
        try {
            text = Files.readString(projectDir.resolve("jeno.toml"));
        } catch (IOException e) {
            throw new IllegalStateException("no jeno.toml in " + projectDir
                    + " — run jeno init to create one", e);
        }
        Prepared prepared = prepare(projectDir, text);
        commit(projectDir, prepared);
        return prepared.graph();
    }

    /**
     * Writes beside the target and renames over it, so a reader sees the old
     * file or the new one and never a half-written manifest. Falls back to a
     * plain replace where atomic moves are unsupported (the same shape
     * {@code ArtifactStore} uses for its store files).
     *
     * <p>The temp file carries the target's own permissions: {@code
     * createTempFile} makes it owner-only (0600), and a manifest that quietly
     * loses group and world read access is a change nobody asked for — it
     * breaks a checkout shared with a build user and surprises every tool that
     * looks at the file. A target that does not exist yet gets the usual
     * world-readable default instead.
     */
    private static void writeAtomically(Path target, String text) {
        Path temp = null;
        try {
            boolean existed = Files.exists(target);
            temp = Files.createTempFile(target.getParent(),
                    target.getFileName().toString() + ".", ".tmp");
            carryPermissions(temp, target, existed);
            Files.writeString(temp, text);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } catch (IOException e) {
            throw new IllegalStateException("cannot write " + target
                    + " — check the directory is writable", e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // the temp file is already useless; a leftover is noise, not a fault
                }
            }
        }
    }

    /**
     * Gives the temp file the target's own permissions — or, for a file that
     * does not exist yet, the world-readable default a plain write would have
     * produced. Silently does nothing where the platform has no POSIX
     * attributes to set.
     */
    private static void carryPermissions(Path temp, Path target, boolean existed) {
        try {
            Files.setPosixFilePermissions(temp, existed
                    ? Files.getPosixFilePermissions(target)
                    : PosixFilePermissions.fromString("rw-r--r--"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // no POSIX attributes here: the move still carries the bytes,
            // which is what the command promised
        }
    }

    private static void restore(Path manifest, boolean existed, String previous) {
        if (!existed) {
            try {
                Files.deleteIfExists(manifest);
            } catch (IOException e) {
                throw new IllegalStateException("cannot restore " + manifest
                        + " after a failed write — remove it by hand", e);
            }
            return;
        }
        if (previous == null) {
            return;
        }
        try {
            writeAtomically(manifest, previous);
        } catch (RuntimeException e) {
            throw new IllegalStateException("cannot restore " + manifest
                    + " after a failed write — the declaration may be unbacked; "
                    + "restore it by hand", e);
        }
    }

    private static void requireLocalJar(String url) {
        if (!url.startsWith("file:")) {
            throw new StoreException("local artifact has a non-file URL: " + url);
        }
        Path file = ArtifactLocations.localPath(url, ArtifactLocations.projectRoot());
        if (!Files.isRegularFile(file)) {
            throw new StoreException("cannot read " + url + " — local artifact " + file
                    + " is missing");
        }
    }

    private static ArtifactStore.Kind metadataKind(ResolvedGraph.ResolvedArtifact artifact) {
        return artifact.species() == Species.CENTRAL
                ? ArtifactStore.Kind.POM
                : ArtifactStore.Kind.DESCRIPTOR;
    }
}
