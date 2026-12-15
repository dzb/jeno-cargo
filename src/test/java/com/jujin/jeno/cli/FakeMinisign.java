package com.jujin.jeno.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A JVM-backed stand-in for the minisign CLI, used on Windows where a
 * {@code .sh} script cannot be executed by {@code CreateProcess}. Mirrors the
 * shell fake: logs its arguments, accepts {@code -V}, writes a fake signature
 * for {@code -S -x}, and derives a fake public key for {@code -R -p}.
 */
public final class FakeMinisign {

    private FakeMinisign() {}

    public static void main(String[] args) throws IOException {
        String joined = String.join(" ", args);
        String log = System.getProperty("jeno.fake.log");
        if (log != null && !log.isBlank()) {
            Files.writeString(Path.of(log), joined + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        if (joined.contains("-S ")) {
            for (int i = 1; i < args.length; i++) {
                if (args[i - 1].equals("-x")) {
                    Files.writeString(Path.of(args[i]), "fake-signature\n",
                            StandardCharsets.UTF_8);
                }
            }
        } else if (joined.contains("-R ")) {
            for (int i = 1; i < args.length; i++) {
                if (args[i - 1].equals("-p")) {
                    Path target = Path.of(args[i]);
                    if (Files.exists(target)) {
                        System.err.println("Key generation aborted: " + target
                                + " already exists.");
                        System.exit(1);
                    }
                    Files.writeString(target,
                            "untrusted comment: fake key\nRWTfakePUBLICkeyLINE\n",
                            StandardCharsets.UTF_8);
                }
            }
        }
    }
}
