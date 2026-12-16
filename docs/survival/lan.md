# Keep a LAN world running when you leave

You and `HarnessAgent` can play together with one Java Edition account
on the same Linux computer. Your Minecraft client needs no mods.
Use [Local guest on a trusted computer](../reference/security.md#minecraft-access)
because the continuation server identifies players by name.

## Before joining

1. [Prepare the server](../setup.md#prepare-the-server) in GameHarness.
2. Open your singleplayer Survival world in Minecraft Java 1.21.4. Choose
   **Open to LAN** and note the port in chat.
3. In **New run → World → Join a LAN world**, enter the port and keep
   **Local guest (HarnessAgent)** selected. Enter the save folder containing
   this world's `level.dat`. Leave it blank for a session that ends with you.
4. Choose **When the host leaves**, then click **Join LAN world**.

**Keep playing** lets the agent reconnect automatically. **Ask me** waits
for your choice on each departure. **Stop the agent** ends the run.
Saved choices apply to this folder and profile mode. The default is to ask.

## Leave and return

Use **Save and Quit to Title** in Minecraft. Keep GameHarness open. It
waits for the final save, locks the original folder and starts a vanilla
server on a copy. The agent reconnects with its own inventory and the
current goal. Expect a pause during each reconnect.

Open **Multiplayer → Direct Connection** and enter the new address from
GameHarness. Use the same player name, including capitalization. The
original LAN port closes when you leave singleplayer. For later returns,
use the displayed address again.

**Stop agent** leaves you in the shared world while you are connected.
**Save and close world** disconnects both players. After the server stops,
GameHarness writes the changes back and keeps the previous save as a
backup. Wait for confirmation before opening the world in singleplayer.

If a local player ID is already in use, GameHarness refuses the transfer.
If saving fails or the source changes, keep the working copy and original
save for recovery.
