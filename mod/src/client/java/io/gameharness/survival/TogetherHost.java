package io.gameharness.survival;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.NetworkUtils;
import net.minecraft.world.GameMode;

/** Only the visible client started by Play together can publish its first selected local world. */
public final class TogetherHost {
    private static IntegratedServer opening;
    private final Path directory;
    private boolean selected;
    private volatile TogetherArrival arrival;

    TogetherHost(Path directory) { this.directory = directory; }

    public static boolean opening(IntegratedServer server) { return server == opening; }

    void register() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            var pending = arrival;
            if (pending != null) pending.join(handler.player);
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var pending = arrival;
            if (pending != null && server instanceof IntegratedServer local) pending.tick(local);
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            arrival = null;
            if (selected) publish("left");
        });
    }

    private void tick(MinecraftClient client) {
        if (selected || client.player == null || client.getNetworkHandler() == null) return;
        IntegratedServer server = client.getServer();
        if (server == null || !client.getNetworkHandler().getConnection().isLocal()) return;
        selected = true;
        if (!Files.isRegularFile(directory.resolve("waiting"))) return;
        if (!client.isMultiplayerEnabled() || server.isRemote()) {
            publish("unavailable");
            return;
        }
        try {
            opening = server;
            int port = NetworkUtils.findLocalPort();
            boolean opened = server.openToLan(GameMode.SURVIVAL, false, port);
            if (opened) arrival = new TogetherArrival(server, client.player.getUuid());
            publish(opened ? Integer.toString(port) : "failed");
        } catch (RuntimeException failure) {
            publish("failed");
        } finally {
            opening = null;
        }
    }

    private void publish(String status) {
        try {
            Path tmp = directory.resolve("publishing");
            Files.writeString(tmp, status);
            Files.move(tmp, directory.resolve("world"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // The desktop tears down its private rendezvous when the run is cancelled.
        }
    }
}
