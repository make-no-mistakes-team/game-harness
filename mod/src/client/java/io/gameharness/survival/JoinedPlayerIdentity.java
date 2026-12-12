package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

/** Private per-connection receipt. Entity removal at death cannot erase the observed identity. */
final class JoinedPlayerIdentity {
    private final Path directory;
    private UUID player;
    private boolean written;

    JoinedPlayerIdentity(Path directory) { this.directory = directory; }

    void beginConnection() throws IOException {
        player = null;
        written = false;
        Files.deleteIfExists(directory.resolve("joined-player.json"));
    }

    void observe(UUID current) throws IOException {
        if (current == null) return;
        if (player != null && !player.equals(current)) {
            Files.deleteIfExists(directory.resolve("joined-player.json"));
            throw new IOException("The connected player's identity changed without a new connection");
        }
        player = current;
        if (written) return;
        JsonObject receipt = new JsonObject();
        receipt.addProperty("run", directory.getFileName().toString());
        receipt.addProperty("id", player.toString());
        Path temporary = Files.createTempFile(directory, ".joined-player-", ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.writeString(temporary, receipt + "\n", StandardCharsets.UTF_8);
            Files.move(temporary, directory.resolve("joined-player.json"),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            written = true;
        } finally { Files.deleteIfExists(temporary); }
    }
}
