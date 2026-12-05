package com.jujin.jeno.cli;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Best-effort removal of a previous main jar after an installed jeno has
 * started. The Windows upgrade cannot delete the jar its old process is
 * running; install.ps1 warns, and this runs on the next invocation once the
 * old process is gone.
 */
final class OldJarCleanup {

    private static final Pattern MAIN_JAR = Pattern.compile("^(.*)-(\\d.*)\\.jar$");

    private OldJarCleanup() {}

    /** The installed lib jar that started this process, if any. */
    static void clean() {
        try {
            var location = Jeno.class.getProtectionDomain().getCodeSource().getLocation();
            if (location == null || !"file".equals(location.getProtocol())) {
                return;
            }
            clean(Path.of(location.toURI()));
        } catch (Exception e) {
            // Startup cleanup must never prevent jeno from starting.
        }
    }

    static void clean(Path currentJar) {
        try {
            if (currentJar == null || currentJar.getParent() == null) {
                return;
            }
            Path lib = currentJar.getParent();
            if (lib.getFileName() == null || !lib.getFileName().toString().equals("lib")) {
                return;
            }
            Matcher matcher = MAIN_JAR.matcher(currentJar.getFileName().toString());
            if (!matcher.matches()) {
                return;
            }
            String prefix = matcher.group(1) + "-";
            Path current = currentJar.toAbsolutePath().normalize();
            try (Stream<Path> files = Files.list(lib)) {
                files.filter(Files::isRegularFile)
                        .filter(path -> !path.toAbsolutePath().normalize().equals(current))
                        .filter(path -> {
                            String name = path.getFileName().toString();
                            return name.startsWith(prefix)
                                    && name.substring(prefix.length()).matches("\\d.*\\.jar");
                        })
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (Exception e) {
                                // Another process may still hold it; retry next start.
                            }
                        });
            }
        } catch (Exception e) {
            // Best effort only; a cleanup failure is not a startup failure.
        }
    }
}
