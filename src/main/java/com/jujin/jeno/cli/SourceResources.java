package com.jujin.jeno.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.stream.Stream;

/**
 * Copies a source-resources tree onto the compiled output: {@code
 * src/main/resources} lands in {@code target/classes}, {@code
 * src/test/resources} in {@code target/test-classes} — the Maven-shaped
 * contract every build tool honors. Without it, classpath resources
 * (properties, {@code META-INF/services/}) only exist when a previous
 * Maven build happened to leave them behind.
 */
final class SourceResources {

    private SourceResources() {
    }

    /** Copies every regular file under {@code source} to the same relative spot in {@code target}. */
    static void copy(Path source, Path target) {
        copyInto(source, target, Path.of(""));
    }

    /**
     * Copies every regular file under {@code source} into {@code target} under
     * an additional destination prefix (for {@code [build.resources]}, e.g.
     * frontend dist as {@code frontend/}).
     */
    static void copyInto(Path source, Path target, Path prefix) {
        if (!Files.isDirectory(source)) {
            return;
        }
        Path root = target.toAbsolutePath().normalize();
        Path base = prefix == null || prefix.toString().isEmpty()
                ? root : root.resolve(prefix).normalize();
        if (!base.startsWith(root)) {
            throw new IllegalStateException(
                    "resource destination escapes " + target + ": " + prefix);
        }
        try (Stream<Path> stream = Files.walk(source)) {
            java.util.Iterator<Path> files = stream.filter(Files::isRegularFile).iterator();
            while (files.hasNext()) {
                Path file = files.next();
                Path destination = base.resolve(source.relativize(file)).normalize();
                if (!destination.startsWith(root)) {
                    throw new IllegalStateException(
                            "resource file escapes " + target + ": " + file);
                }
                Files.createDirectories(destination.getParent());
                Files.copy(file, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException(
                    "cannot copy resources from " + source + " to " + target, e);
        }
    }
}
