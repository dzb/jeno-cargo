package com.jujin.jeno.store;

import com.jujin.jeno.resolve.ResolvedGraph;
import com.jujin.jeno.project.Species;
import com.jujin.jeno.resolve.LockFile;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * jeno.lock's round trip: what the resolver serializes, the reader returns —
 * and anything a hand slipped in is rejected.
 */
class LockFileReaderTest {

    private static ResolvedGraph.ResolvedArtifact artifact(String id, String version) {
        return new ResolvedGraph.ResolvedArtifact(id, version, Species.CENTRAL, "central",
                "https://repo.maven.apache.org/maven2/" + id.replace('.', '/') + "/" + version
                        + "/" + id.substring(id.indexOf(':') + 1) + "-" + version + ".jar",
                "https://repo.maven.apache.org/maven2/" + id.replace('.', '/') + "/" + version
                        + "/" + id.substring(id.indexOf(':') + 1) + "-" + version + ".pom",
                1, true);
    }

    @Test
    void whatTheResolverWritesTheReaderReturns() {
        ResolvedGraph graph = new ResolvedGraph(
                List.of(artifact("com.example:lib-a", "1.0.0"),
                        artifact("org.example:lib-b", "2.0.0")),
                List.of(artifact("com.example:lib-a", "1.0.0")),
                java.util.Map.of());
        String sha = "a".repeat(64);
        String metaSha = "b".repeat(64);
        String lock = LockFile.serialize(graph, url -> url.contains("lib-b") ? sha : metaSha);

        List<LockedArtifact> rows = LockFileReader.read(lock);

        assertEquals(2, rows.size());
        assertEquals("com.example:lib-a", rows.get(0).id());
        assertEquals(metaSha, rows.get(0).metaSha256(), "each digest lands on its own row");
        assertEquals(sha, rows.get(1).metaSha256());
        assertEquals(1, rows.get(0).depth());
    }

    @Test
    void aUrlLeafReadsBackWithoutMetaSha() {
        ResolvedGraph graph = new ResolvedGraph(
                List.of(new ResolvedGraph.ResolvedArtifact("vendored", "0.9", Species.URL, "url",
                        "https://cdn.example.com/vendored-0.9.jar", null, 1, true)),
                List.of(), java.util.Map.of());
        String lock = LockFile.serialize(graph, url -> "c".repeat(64));

        List<LockedArtifact> rows = LockFileReader.read(lock);
        assertEquals(1, rows.size());
        assertNull(rows.getFirst().metaSha256(), "a leaf has no metadata to pin");
    }

    @Test
    void unknownFieldsAndBadDigestsAreRejected() {
        String lock = """
            [[artifacts]]
            id = "com.example:lib-a"
            version = "1.0.0"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/com/example/lib-a/1.0.0/lib-a-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            extra = "surprise"
            """.formatted("a".repeat(64));

        StoreException ex = assertThrows(StoreException.class, () -> LockFileReader.read(lock));
        assertTrue(ex.getMessage().contains("unknown field 'extra'"), "got: " + ex.getMessage());
    }

    @Test
    void localRowsMayOmitDigestsInV5ButRemoteRowsMustKeepThem() {
        String local = """
            # jeno-lockfile-version: 5
            [[artifacts]]
            id = "com.example:local-lib"
            version = "1.0.0"
            source = "maven:local:vendor"
            url = "file:vendor/com/example/local-lib/1.0.0/local-lib-1.0.0.jar"
            depth = 1
            """;
        LockedArtifact row = LockFileReader.read(local).getFirst();
        assertNull(row.sha256());
        assertNull(row.metaSha256());
        assertTrue(row.isLocal());

        String remoteMissing = local
                .replace("source = \"maven:local:vendor\"", "source = \"central\"")
                .replace("file:vendor/com/example/local-lib/1.0.0/local-lib-1.0.0.jar",
                        "https://repo.maven.apache.org/maven2/com/example/local-lib/1.0.0/local-lib-1.0.0.jar");
        StoreException remote = assertThrows(StoreException.class,
                () -> LockFileReader.read(remoteMissing));
        assertTrue(remote.getMessage().contains("sha256") && remote.getMessage().contains("missing"),
                remote.getMessage());

        String oldLocal = local.replace("# jeno-lockfile-version: 5",
                "# jeno-lockfile-version: 4");
        StoreException old = assertThrows(StoreException.class,
                () -> LockFileReader.read(oldLocal));
        assertTrue(old.getMessage().contains("required in lockfile version 4"),
                old.getMessage());

        String v5LocalDigest = local.replace("depth = 1",
                "sha256 = \"" + "a".repeat(64) + "\"\ndepth = 1");
        StoreException digestOnLocal = assertThrows(StoreException.class,
                () -> LockFileReader.read(v5LocalDigest));
        assertTrue(digestOnLocal.getMessage().contains("must omit sha256/meta-sha256"),
                digestOnLocal.getMessage());

        String v5LocalRemoteUrl = local.replace(
                "file:vendor/com/example/local-lib/1.0.0/local-lib-1.0.0.jar",
                "https://repo.example/com/example/local-lib/1.0.0/local-lib-1.0.0.jar");
        StoreException mismatch = assertThrows(StoreException.class,
                () -> LockFileReader.read(v5LocalRemoteUrl));
        assertTrue(mismatch.getMessage().contains("non-file URL"), mismatch.getMessage());

        String v5FileUrlWithDigest = v5LocalDigest.replace(
                "source = \"maven:local:vendor\"", "source = \"central\"");
        StoreException fileDigest = assertThrows(StoreException.class,
                () -> LockFileReader.read(v5FileUrlWithDigest));
        assertTrue(fileDigest.getMessage().contains("must omit sha256/meta-sha256"),
                fileDigest.getMessage());
    }

    @Test
    void aShortDigestIsRejected() {
        String lock = """
            [[artifacts]]
            id = "com.example:lib-a"
            version = "1.0.0"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/com/example/lib-a/1.0.0/lib-a-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("a".repeat(31));

        StoreException bad = assertThrows(StoreException.class, () -> LockFileReader.read(lock));
        assertTrue(bad.getMessage().contains("64 hex characters"), "got: " + bad.getMessage());
    }

    @Test
    void aDuplicateIdIsRejected() {
        String row = """
            [[artifacts]]
            id = "com.example:lib-a"
            version = "1.0.0"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/com/example/lib-a/1.0.0/lib-a-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("a".repeat(64));
        StoreException ex = assertThrows(StoreException.class,
                () -> LockFileReader.read(row + row));
        assertTrue(ex.getMessage().contains("appears twice"), "got: " + ex.getMessage());
    }

    @Test
    void twoIdsCannotPointAtTheSameSourceUrl() {
        String row = """
            [[artifacts]]
            id = "%s"
            version = "1.0.0"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/com/example/lib-a/1.0.0/lib-a-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            """;
        String lock = row.formatted("com.example:lib-a", "a".repeat(64))
                + row.formatted("com.example:alias", "b".repeat(64));

        StoreException ex = assertThrows(StoreException.class,
                () -> LockFileReader.read(lock));

        assertTrue(ex.getMessage().contains("one source, one id"), ex.getMessage());
    }

    @Test
    void unknownSectionsAreRejected() {
        StoreException ex = assertThrows(StoreException.class,
                () -> LockFileReader.read("[java]\nversion = 21\n"));
        assertTrue(ex.getMessage().contains("unknown section [java]"), "got: " + ex.getMessage());
    }

    @Test
    void aLockUrlCannotEmbedCredentials() {
        String row = """
            [[artifacts]]
            id = "vendored"
            version = "1.0.0"
            source = "url"
            url = "https://user:secret@cdn.example.com/lib-1.0.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("a".repeat(64));
        StoreException ex = assertThrows(StoreException.class, () -> LockFileReader.read(row));
        assertTrue(ex.getMessage().contains("credentials"), ex.getMessage());
    }

    @Test
    void aDepthBeyondIntRangeIsRejectedInsteadOfOverflowing() {
        String row = """
            [[artifacts]]
            id = "com.example:lib"
            version = "1.0.0"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/com/example/lib/1.0.0/lib-1.0.0.jar"
            sha256 = "%s"
            depth = 2147483648
            """.formatted("a".repeat(64));
        StoreException ex = assertThrows(StoreException.class, () -> LockFileReader.read(row));
        assertTrue(ex.getMessage().contains("depth"), ex.getMessage());
    }

    @Test
    void lockPathsCannotTraverseThroughIdOrVersion() {
        String row = """
            [[artifacts]]
            id = "com.example:lib"
            version = "../escape"
            source = "central"
            url = "https://repo.maven.apache.org/maven2/com/example/lib/1.0.0/lib-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("a".repeat(64));
        StoreException ex = assertThrows(StoreException.class,
                () -> LockFileReader.read(row));
        assertTrue(ex.getMessage().contains("path separators"), ex.getMessage());

        String id = row.replace("version = \"../escape\"", "version = \"1.0.0\"")
                .replace("com.example:lib", "com.example:bad\\\\id");
        StoreException idEx = assertThrows(StoreException.class,
                () -> LockFileReader.read(id));
        assertTrue(idEx.getMessage().contains("path separators"), idEx.getMessage());
    }

    @Test
    void aLockedUrlMustUseHttpsFileOrPrivateHttp() {
        String row = """
            [[artifacts]]
            id = "com.example:lib"
            version = "1.0.0"
            source = "central"
            url = "http://repo.example.com/lib-1.0.0.jar"
            sha256 = "%s"
            depth = 1
            """.formatted("a".repeat(64));
        StoreException ex = assertThrows(StoreException.class,
                () -> LockFileReader.read(row));
        assertTrue(ex.getMessage().contains("must be https://"), ex.getMessage());

        String loopback = row.replace("http://repo.example.com/", "http://127.0.0.1:8080/");
        assertEquals(1, LockFileReader.read(loopback).size());
    }
}
