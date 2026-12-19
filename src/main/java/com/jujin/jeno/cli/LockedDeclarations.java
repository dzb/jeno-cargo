package com.jujin.jeno.cli;

import com.jujin.jeno.project.JenoProject;
import com.jujin.jeno.project.Repository;
import com.jujin.jeno.project.Requirement;
import com.jujin.jeno.project.Species;
import com.jujin.jeno.resolve.Scope;
import com.jujin.jeno.resolve.Versions;
import com.jujin.jeno.store.LockedArtifact;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Direct-declaration consistency checks shared by every command that consumes
 * {@code jeno.lock}. The lock is only meaningful when the declarations that
 * produced it still agree with it: a changed version, source, scope, API
 * marker, processor flag or URL must send the user back to {@code jeno lock},
 * not silently build a graph nobody declared.
 *
 * <p>Version checks follow MVS: a locked version may be higher than the direct
 * declaration (another path selected it) as long as it stays in the same major
 * and satisfies the declared constraint. URL leaves carry no version concept.
 */
final class LockedDeclarations {

    private static final int MAX_DIFFERENCES = 10;

    static final class StaleException extends RuntimeException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        StaleException(String message) {
            super(message);
        }
    }

    private LockedDeclarations() {}

    static void require(JenoProject project, List<LockedArtifact> locked) {
        List<String> differences = differences(project, locked);
        if (differences.isEmpty()) {
            return;
        }
        StringBuilder message = new StringBuilder("jeno.lock is stale — run jeno lock");
        for (String difference : differences.subList(0,
                Math.min(MAX_DIFFERENCES, differences.size()))) {
            message.append('\n').append(difference);
        }
        throw new StaleException(message.toString());
    }

    static List<String> differences(JenoProject project, List<LockedArtifact> locked) {
        Map<String, LockedArtifact> byId = new LinkedHashMap<>();
        for (LockedArtifact artifact : locked) {
            byId.put(artifact.id(), artifact);
        }
        List<String> differences = new ArrayList<>();
        for (Requirement requirement : project.requirements()) {
            check(project, byId, requirement, Group.MAIN, differences);
        }
        for (Requirement requirement : project.devRequirements()) {
            check(project, byId, requirement, Group.DEV, differences);
        }
        for (Requirement requirement : project.processorRequirements()) {
            check(project, byId, requirement, Group.PROCESSOR, differences);
        }
        return List.copyOf(differences);
    }

    private enum Group { MAIN, DEV, PROCESSOR }

    private static void check(JenoProject project, Map<String, LockedArtifact> byId,
                              Requirement requirement, Group group,
                              List<String> differences) {
        String groupName = switch (group) {
            case MAIN -> "[deps]";
            case DEV -> "[deps-dev]";
            case PROCESSOR -> "[build].processors";
        };
        Requirement effective = project.effective(requirement);
        LockedArtifact row = byId.get(effective.id());
        if (row == null) {
            differences.add("declared '" + requirement.id() + "' in " + groupName
                    + (effective.id().equals(requirement.id()) ? ""
                            : " (replaced by '" + effective.id() + "')")
                    + " is not in jeno.lock — run jeno lock");
            return;
        }
        if (!versionMatches(project, requirement, row)) {
            differences.add(effective.id() + ": jeno.toml "
                    + displayVersion(effective) + ", jeno.lock " + row.version()
                    + " — run jeno lock");
        }
        String source = expectedSource(project, requirement);
        if (!sourceMatches(row, source)) {
            differences.add(effective.id() + ": jeno.toml source "
                    + Repository.displaySource(source) + ", jeno.lock source "
                    + Repository.displaySource(row.source()) + " — run jeno lock");
        }
        if (effective.species() == Species.URL && !row.url().equals(effective.url())) {
            differences.add(effective.id() + ": jeno.toml url " + effective.url()
                    + ", jeno.lock url " + row.url() + " — run jeno lock");
        }
        switch (group) {
            case MAIN -> {
                if (row.scope() != Scope.MAIN) {
                    differences.add(requirement.id() + ": [deps] is MAIN but the lock row is "
                            + scopeName(row.scope()) + " — run jeno lock");
                }
                boolean api = project.apiRequirements().contains(requirement.id());
                if (row.api() != api) {
                    differences.add(requirement.id() + ": [deps-api] marker is " + api
                            + " but the lock row has api = " + row.api()
                            + " — run jeno lock");
                }
            }
            case DEV -> {
                if (row.scope() != Scope.MAIN && row.scope() != Scope.DEV) {
                    differences.add(requirement.id() + ": [deps-dev] expects dev scope but "
                            + "the lock row is " + scopeName(row.scope())
                            + " — run jeno lock");
                }
            }
            case PROCESSOR -> {
                if (!row.processor()) {
                    differences.add("processor '" + requirement.id()
                            + "' is declared in [build].processors but jeno.lock has no "
                            + "processor closure for it — run jeno lock");
                }
            }
        }
    }

    static String expectedSource(JenoProject project, Requirement requirement) {
        Requirement effective = project.effective(requirement);
        if (effective.species() == Species.GH) {
            return effective.origin();
        }
        if (effective.species() == Species.URL) {
            return "url";
        }
        if (effective.species() == Species.NAMED) {
            if (effective.repositoryUrl() != null) {
                return effective.repositoryUrl();
            }
            Repository declared = project.repos().get(effective.repository());
            return declared == null ? null : declared.declaration();
        }
        if (effective.species() == Species.CENTRAL) {
            if (effective.repositoryUrl() != null) {
                return effective.repositoryUrl();
            }
            if (effective.repository() == null) {
                return "central";
            }
            Repository declared = project.repos().get(effective.repository());
            if (declared == null) {
                return null;
            }
            return declared.layout() == Repository.Layout.MAVEN
                    ? Repository.lockSource(declared) : declared.declaration();
        }
        return null;
    }

    static boolean versionMatches(JenoProject project, Requirement requirement,
                                  LockedArtifact row) {
        if (project.replacementFor(requirement.id()) != null) {
            // A replacement pins one exact coordinate and version, like an
            // override: the lock must carry precisely that version.
            return row.version().equals(project.effective(requirement).version());
        }
        if (requirement.species() == Species.URL || requirement.version() == null) {
            return true;
        }
        String pinned = project.overrides().get(requirement.id());
        if (pinned != null) {
            return pinned.equals(requirement.version()) && row.version().equals(pinned);
        }
        boolean nativeVersion = requirement.species() == Species.GH
                || requirement.species() == Species.NAMED;
        int compared = nativeVersion
                ? Versions.compareNative(row.version(), requirement.version())
                : Versions.compare(row.version(), requirement.version());
        if (compared < 0) {
            return false;
        }
        Integer requiredMajor = Versions.majorOf(requirement.version());
        Integer lockedMajor = Versions.majorOf(row.version());
        return requiredMajor == null || lockedMajor == null
                || requiredMajor.equals(lockedMajor);
    }

    /**
     * Compare canonical source spellings: a network base may carry or omit its
     * trailing slash, and internal Jeno sources are prefixed for in-process
     * identity while locks store the readable v4 spelling.
     */
    static boolean sourceMatches(LockedArtifact row, String expectedSource) {
        return expectedSource == null || Repository.displaySource(row.source())
                .equals(Repository.displaySource(expectedSource));
    }

    private static String displayVersion(Requirement requirement) {
        return requirement.version() == null ? "(none)" : requirement.version();
    }

    private static String scopeName(Scope scope) {
        return scope.name().toLowerCase(java.util.Locale.ROOT);
    }
}
