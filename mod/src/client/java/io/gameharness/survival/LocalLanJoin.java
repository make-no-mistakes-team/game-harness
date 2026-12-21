package io.gameharness.survival;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.screen.multiplayer.ConnectScreen;
import net.minecraft.client.network.LanServerInfo;
import net.minecraft.client.network.LanServerQueryManager;
import net.minecraft.client.network.ServerAddress;
import net.minecraft.client.network.ServerInfo;

/** Select the host's real LAN listing, like the multiplayer screen. Direct connections keep vanilla's normal login rules. */
final class LocalLanJoin {
    private final int port;
    private final LanServerQueryManager.LanServerEntryList entries = new LanServerQueryManager.LanServerEntryList();
    private LanServerQueryManager.LanServerDetector detector;
    private long started;
    private boolean complete;

    LocalLanJoin(int port) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid LAN port");
        this.port = port;
    }

    void tick(MinecraftClient client) {
        if (complete || !(client.currentScreen instanceof TitleScreen) || client.getOverlay() != null) return;
        if (started == 0) {
            String listing = System.getProperty("gh.together.listing");
            if (listing != null) {
                try {
                    if (Integer.toString(port).equals(java.nio.file.Files.readString(java.nio.file.Path.of(listing)))) {
                        connect(client, ServerInfo.ServerType.LAN);
                        return;
                    }
                } catch (IOException ignored) { /* The host left before this client finished loading. */ }
                close();
                client.scheduleStop();
                return;
            }
            started = System.nanoTime();
            try {
                detector = new LanServerQueryManager.LanServerDetector(entries);
                detector.start();
            } catch (IOException ignored) { /* A local offline server can also accept a direct connection. */ }
        }
        List<LanServerInfo> found = entries.getEntriesIfUpdated();
        if (found != null) {
            for (LanServerInfo entry : found) {
                String address = entry.getAddressPort();
                int colon = address.lastIndexOf(':');
                if (colon <= 0 || !Integer.toString(port).equals(address.substring(colon + 1))) continue;
                try {
                    // The detector obtains the numeric host from the UDP sender, not from the advertised MOTD.
                    InetAddress sender = InetAddress.getByName(address.substring(0, colon));
                    if (!sender.isLoopbackAddress() && NetworkInterface.getByInetAddress(sender) == null) continue;
                } catch (IOException ignored) { continue; }
                connect(client, ServerInfo.ServerType.LAN);
                return;
            }
        }
        if (detector == null || System.nanoTime() - started >= 4_000_000_000L) connect(client, ServerInfo.ServerType.OTHER);
    }

    private void connect(MinecraftClient client, ServerInfo.ServerType type) {
        close();
        String address = "127.0.0.1:" + port;
        ConnectScreen.connect(client.currentScreen, client, ServerAddress.parse(address),
            new ServerInfo("Local Survival world", address, type), false, null);
    }

    void close() {
        complete = true;
        if (detector != null) detector.interrupt();
    }
}
