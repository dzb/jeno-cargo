package com.jujin.jeno.project;

import java.util.regex.Pattern;

/**
 * The logical coordinate of a native Jeno artifact.
 *
 * <p>Native coordinates are either a legacy unscoped name ({@code widget}) or
 * a group-scoped coordinate ({@code jujin8/freeway-commons}). The group is a
 * logical namespace, not necessarily a reverse-DNS id and not a physical
 * repository URL. Physical repositories use {@link #pathOf(String)}: dots in
 * the group are directory separators, so {@code com.jujin8} becomes
 * {@code com/jujin8}.
 */
public final class NativeCoordinate {

    public static final Pattern GROUP = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    public static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]*");

    private NativeCoordinate() {}

    public static String of(String group, String name) {
        return group == null || group.isBlank() ? name : group + "/" + name;
    }

    public static String of(JenoProject project) {
        return of(project.group(), project.name());
    }

    /** The namespace prefix, or null for a legacy unscoped coordinate. */
    public static String groupOf(String coordinate) {
        if (coordinate == null) {
            return null;
        }
        int slash = coordinate.lastIndexOf('/');
        return slash > 0 ? coordinate.substring(0, slash) : null;
    }

    /** The short artifact name after the last slash. */
    public static String nameOf(String coordinate) {
        if (coordinate == null) {
            return null;
        }
        int slash = coordinate.lastIndexOf('/');
        return slash >= 0 ? coordinate.substring(slash + 1) : coordinate;
    }

    /**
     * The repository-relative path of the artifact directory, before the
     * version segment. Dots in the group become path separators.
     */
    public static String pathOf(String coordinate) {
        String group = groupOf(coordinate);
        String name = nameOf(coordinate);
        return group == null ? name : group.replace('.', '/') + "/" + name;
    }

    public static String pathOf(String group, String name) {
        return pathOf(of(group, name));
    }

    public static boolean isValidCoordinate(String coordinate) {
        if (coordinate == null || coordinate.isBlank() || coordinate.startsWith("/")) {
            return false;
        }
        String group = groupOf(coordinate);
        String name = nameOf(coordinate);
        return (group == null || isValidGroup(group)) && NAME.matcher(name).matches();
    }

    public static boolean isValidGroup(String group) {
        return group != null && !group.isBlank()
                && !group.startsWith(".") && !group.endsWith(".")
                && !group.contains("..")
                && GROUP.matcher(group).matches();
    }
}
