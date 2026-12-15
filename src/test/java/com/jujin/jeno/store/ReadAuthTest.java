package com.jujin.jeno.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadAuthTest {

    @TempDir
    Path dir;

    @AfterEach
    void reset() {
        System.clearProperty("jeno.credentials");
        ReadAuth.reloadForTesting();
    }

    @Test
    void credentialsAreSelectedByHostAndNeverSentOverPublicCleartext() throws Exception {
        Path credentials = dir.resolve("credentials.toml");
        Files.writeString(credentials, """
            [hosts."nexus.example"]
            token = "secret-token"

            [hosts."127.0.0.1:1234"]
            token = "loopback-token"

            [hosts."basic.example"]
            username = "alice"
            password = "secret"
            """);
        System.setProperty("jeno.credentials", credentials.toString());
        ReadAuth.reloadForTesting();

        assertEquals("secret-token",
                ReadAuth.tokenFor("https://nexus.example/repository/lib/1.0.0/lib-1.0.0.jar"));
        assertEquals("secret-token",
                ReadAuth.bearerFor("https://nexus.example/repository/lib/1.0.0/lib-1.0.0.jar"));
        assertEquals("loopback-token",
                ReadAuth.bearerFor("http://127.0.0.1:1234/repository/lib/1.0.0/lib-1.0.0.jar"));
        assertNull(ReadAuth.bearerFor("http://127.0.0.1:5678/repository/lib/1.0.0/lib-1.0.0.jar"),
                "a port-specific credential must not leak to another port");
        assertNull(ReadAuth.bearerFor("http://nexus.example/repository/lib/1.0.0/lib-1.0.0.jar"),
                "a read token must not cross public cleartext without explicit opt-in");
        assertNull(ReadAuth.bearerFor(
                        "HTTP://nexus.example/repository/lib/1.0.0/lib-1.0.0.jar"),
                "scheme casing must not bypass the cleartext guard");
        assertEquals("loopback-token", ReadAuth.bearerFor(
                        "HTTP://127.0.0.1:1234/repository/lib/1.0.0/lib-1.0.0.jar"),
                "uppercase loopback HTTP is still loopback");
        assertNull(ReadAuth.bearerFor("https://other.example/lib/1.0.0/lib-1.0.0.jar"),
                "credentials are bound to the configured host");
        assertEquals("Basic YWxpY2U6c2VjcmV0",
                ReadAuth.authorizationFor("https://basic.example/lib/1.0.0/lib-1.0.0.jar"));
    }

    @Test
    void malformedCredentialsConfigIsRejectedWithAUsefulMessage() throws Exception {
        Path credentials = dir.resolve("credentials.toml");
        Files.writeString(credentials, "[other]\nx = 1\n");
        System.setProperty("jeno.credentials", credentials.toString());
        ReadAuth.reloadForTesting();
        IllegalArgumentException section = assertThrows(IllegalArgumentException.class,
                () -> ReadAuth.tokenFor("https://nexus.example/lib.jar"));
        assertTrue(section.getMessage().contains("unknown section [other]"),
                section.getMessage());

        Files.writeString(credentials, """
            [hosts."nexus.example"]
            token = 123
            """);
        ReadAuth.reloadForTesting();
        IllegalArgumentException type = assertThrows(IllegalArgumentException.class,
                () -> ReadAuth.tokenFor("https://nexus.example/lib.jar"));
        assertTrue(type.getMessage().contains("must be a string"), type.getMessage());

        Files.writeString(credentials, """
            [hosts."bad host"]
            token = "secret"
            """);
        ReadAuth.reloadForTesting();
        IllegalArgumentException host = assertThrows(IllegalArgumentException.class,
                () -> ReadAuth.tokenFor("https://nexus.example/lib.jar"));
        assertTrue(host.getMessage().contains("host[:port]"), host.getMessage());

        Files.writeString(credentials, """
            [hosts."nexus.example"]
            typo = "secret"
            """);
        ReadAuth.reloadForTesting();
        IllegalArgumentException key = assertThrows(IllegalArgumentException.class,
                () -> ReadAuth.tokenFor("https://nexus.example/lib.jar"));
        assertTrue(key.getMessage().contains("is not a key"), key.getMessage());

        Files.writeString(credentials, """
            [hosts."Example.example"]
            token = "one"
            [hosts."example.example"]
            token = "two"
            """);
        ReadAuth.reloadForTesting();
        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class,
                () -> ReadAuth.tokenFor("https://example.example/lib.jar"));
        assertTrue(duplicate.getMessage().contains("declared more than once"),
                duplicate.getMessage());
    }
}
