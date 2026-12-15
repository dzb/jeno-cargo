package com.jujin.jeno.cli;

/**
 * Line-level editing helpers for {@code jeno.toml}: section headers with
 * trailing comments, and escaping text written into TOML basic strings.
 */
final class TomlEdit {

    private TomlEdit() {}

    /** The table name of a header line, ignoring a trailing TOML comment. */
    static String sectionHeader(String line) {
        String stripped = stripComment(line).strip();
        return stripped.startsWith("[") && stripped.endsWith("]") ? stripped : null;
    }

    static String stripComment(String line) {
        boolean inBasic = false;
        boolean inLiteral = false;
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inBasic) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inBasic = false;
                }
            } else if (inLiteral) {
                if (c == '\'') {
                    inLiteral = false;
                }
            } else if (c == '"') {
                inBasic = true;
            } else if (c == '\'') {
                inLiteral = true;
            } else if (c == '#') {
                return line.substring(0, i);
            }
        }
        return line;
    }

    static boolean isDepsSection(String header) {
        return header.equals("[deps]") || header.equals("[deps-api]")
                || header.equals("[deps-dev]");
    }

    /** Escape a value for a TOML basic string (quotes, backslashes, controls). */
    static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\b' -> out.append("\\b");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\f' -> out.append("\\f");
                case '\r' -> out.append("\\r");
                default -> {
                    if (c < 0x20 || c == 0x7F) {
                        out.append(String.format("\\u%04X", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
