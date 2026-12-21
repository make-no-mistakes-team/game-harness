package io.gameharness.survival;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class JoinedPlayerIdentityTest {
    @TempDir Path root;

    @Test
    void confirmedIdentitySurvivesDeathWithoutSubstitutingAnUnobservedProfile() throws Exception {
        Path run = Files.createDirectory(root.resolve("test-run"));
        var identity = new JoinedPlayerIdentity(run);
        Path receipt = run.resolve("joined-player.json");
        identity.beginConnection();
        identity.observe(null);
        assertFalse(Files.exists(receipt));
        UUID joined = UUID.randomUUID();
        identity.observe(joined);
        String first = Files.readString(receipt);
        identity.observe(null); // Disconnect snapshot after the death screen removed the entity.
        assertEquals(first, Files.readString(receipt));
        var json = JsonParser.parseString(first).getAsJsonObject();
        assertEquals("test-run", json.get("run").getAsString());
        assertEquals(joined.toString(), json.get("id").getAsString());
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(receipt)));

        UUID another = UUID.randomUUID();
        assertThrows(java.io.IOException.class, () -> identity.observe(another));
        assertFalse(Files.exists(receipt));
        identity.beginConnection();
        identity.observe(another);
        assertEquals(another.toString(), JsonParser.parseString(Files.readString(receipt)).getAsJsonObject().get("id").getAsString());
    }
}
