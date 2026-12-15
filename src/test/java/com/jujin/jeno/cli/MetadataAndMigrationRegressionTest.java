package com.jujin.jeno.cli;

import com.jujin.jeno.pom.PomException;
import com.jujin.jeno.pom.PomMigration;
import com.jujin.jeno.project.NativeCoordinate;
import com.jujin.jeno.resolve.Versions;
import com.jujin.jeno.test.Xml;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class MetadataAndMigrationRegressionTest {
    private static String project(String body) {
        return "<project><artifactId>demo</artifactId>" + body + "</project>";
    }

    private static String dependency(String attributes) {
        return "<dependencies><dependency><groupId>g</groupId><artifactId>lib</artifactId>"
                + "<version>1.0.0</version>" + attributes + "</dependency></dependencies>";
    }

    @Test void absentVersionComponentIsZero() {
        assertTrue(Versions.compare("1.2", "1.2.1") < 0);
        assertTrue(Versions.compare("1.2.1", "1.2") > 0);
        assertEquals(0, Versions.compare("1.2.0", "1.2"));
    }

    @Test void qualifiersAreIndependentOfTheMachineLocale() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertEquals(0, Versions.compare("1-FINAL", "1"));
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test void reportsNormalMavenOptionalFlag() {
        assertTrue(PomMigration.translate(project(dependency("<optional>true</optional>")))
                .notes().stream().anyMatch(note -> note.contains("is optional")));
    }

    @Test void resolvesCIFriendlyProjectRevision() {
        String pom = project("<version>${revision}</version><properties><revision>2.0.0</revision></properties>");
        assertTrue(PomMigration.translate(pom).mjToml().contains("version = \"2.0.0\""));
    }

    @Test void resolvesDependencyScopeProperty() {
        String pom = project("<properties><s>test</s></properties>" + dependency("<scope>${s}</scope>"));
        assertTrue(PomMigration.translate(pom).mjToml().contains("[deps-dev]"));
    }

    @Test void acceptsBarePomFilenameWithDeclaredParent() throws Exception {
        Path file = Files.createTempFile(Path.of("."), "pom-migration-", ".xml");
        try {
            Files.writeString(file, project("<parent><groupId>g</groupId><artifactId>p</artifactId>"
                    + "<version>1</version><relativePath>missing-audit-parent.xml</relativePath></parent>"));
            assertDoesNotThrow(() -> PomMigration.translate(file.getFileName()));
        } finally {
            Files.delete(file);
        }
    }

    @Test void resolvesDirectoryParentRelativePath(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project><groupId>g</groupId><artifactId>base</artifactId>"
                + "<version>1</version><properties><java.version>17</java.version></properties></project>");
        Path child = Files.createDirectory(dir.resolve("child")).resolve("pom.xml");
        Files.writeString(child, project("<parent><groupId>g</groupId><artifactId>base</artifactId>"
                + "<version>1</version><relativePath>..</relativePath></parent>"));
        assertTrue(PomMigration.translate(child).mjToml().contains("[java]\nversion = 17"));
    }

    @Test void rejectsTrailingSecondPomRoot() {
        assertThrows(PomException.class, () -> PomMigration.translate(project("") + "<project/>"));
    }

    @Test void readsOneVersionAcrossXmlTextBoundaries() {
        assertEquals(List.of("1.2.3"), MetadataVersions.parse(
                "<metadata><versioning><versions><version>1.<![CDATA[2]]>.3</version></versions></versioning></metadata>", "fixture"));
    }

    @Test void ignoresVersionOutsideThePublishedReleaseList() {
        assertEquals(List.of("1.0"), MetadataVersions.parse("<metadata><version>9-SNAPSHOT</version>"
                + "<versioning><versions><version>1.0</version></versions></versioning></metadata>", "fixture"));
    }

    @Test void acceptsLocalFileUriWithSingleSlash(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("meta data.xml"), "fixture");
        assertEquals("fixture", MetadataVersions.text(file.toUri().toASCIIString().replace("file:///", "file:/")));
    }

    @Test void excludesNonXmlCharactersButKeepsSupplementaryText() {
        String s = "a\uFFFF\uD800b🌿";
        assertEquals("ab🌿", Xml.text(s));
        assertEquals("ab🌿", Xml.attribute(s));
    }

    @Test void rejectsCoordinateWithAnEmptyGroupPrefix() {
        assertFalse(NativeCoordinate.isValidCoordinate("/widget"));
        assertTrue(NativeCoordinate.isValidCoordinate("widget"));
    }

    @Test void rejectsMetadataWithADtdAndOversizedDocuments() {
        assertThrows(IllegalStateException.class, () -> MetadataVersions.parse(
                "<!DOCTYPE metadata [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
                        + "<metadata><versioning><versions><version>1.0.0</version>"
                        + "</versions></versioning></metadata>", "fixture"));
        assertThrows(IllegalStateException.class, () -> MetadataVersions.parse(
                "<metadata>" + " ".repeat(2 * 1024 * 1024) + "</metadata>", "fixture"));
    }

    @Test void metadataCoordinatesCannotTraverseOrInjectIntoTheUrl() {
        assertThrows(IllegalArgumentException.class,
                () -> MetadataVersions.from("https://repo.example/", "..", "lib"));
        assertThrows(IllegalArgumentException.class,
                () -> MetadataVersions.from("https://repo.example/", "com.example", "../lib"));
        assertThrows(IllegalArgumentException.class,
                () -> MetadataVersions.central("com.example:lib?x=1"));
        assertThrows(IllegalArgumentException.class,
                () -> MetadataVersions.central("com.example:lib#frag"));
    }
}
