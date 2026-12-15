package com.jujin.jeno.cli;

import java.nio.file.Path;

/** Test-side escaping for values written into TOML basic strings. */
final class TestToml {

    private TestToml() {}

    /** Escapes a value so a Windows path's backslashes survive a TOML basic string. */
    static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    static String escape(Path path) {
        return escape(path.toString());
    }
}
