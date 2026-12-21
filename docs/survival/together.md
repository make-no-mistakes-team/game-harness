# Play with an agent in your LAN world

Open a Minecraft Java 1.21.4 Survival world on the same computer as
GameHarness. Choose **Open to LAN** and note the port printed in chat.
In GameHarness, open **New run**, select **Join a LAN world**, and enter
that port. Choose a goal and a connected model, then start the run.
The agent joins as a separate player with its own inventory.

**Use a local guest** selects the stable name `HarnessAgent`. This needs a
host that accepts local guest profiles. A host enforcing online
Minecraft authentication requires an authenticated profile different
from the human player's. The guest option cannot change the host's
requirements. The human client needs no additional mod.

From the Linux command line, the equivalent is

```sh
bun run play:agent --strategy model --model PROVIDER/MODEL diamond --lan-port PORT --lan-guest
```

The [setup guide](../setup.md) covers the client, Java, recorder and model
connection. Replace `PORT` with the number from Minecraft chat.

## Talk in Minecraft chat

With just you and the agent connected, write normally in Minecraft chat.
With more players, address the agent by its full profile name, for example
`@HarnessAgent, bring me thirteen logs`. The connected model interprets the
message and writes a public reply. A failed model request produces an
availability notice and schedules no new work.

The agent can combine its Survival skills with following, approaching,
handing over carried items and dropping them. A request can temporarily
interrupt the base goal. On completion it resumes the previous request,
or the base goal if none remain. Say explicitly when it should finish
a request and stop, or return directly to the base goal. Cancellation
applies to the current request from its author.

For example, ask it to bring logs, make and hand over a tool, or follow
you through a cave. Ask “Where are you?” for the agent’s coordinates
and dimension. The local player checks the route and immediate
danger. Completion replies wait for an observed result. A handoff needs
a matching pickup by the requesting player, so leave room to collect it.

Nearby rendered name tags help the agent search after losing sight of
you. The route still needs observed footing. A remembered tag does not
let it walk through walls or know an unseen tunnel.

## Leave and return

To let the agent continue after you leave, prepare the server in Settings
and enter the current world's save folder in the LAN form. The folder
must contain `level.dat`. Choose **When the host leaves**. You can ask on
each departure, continue automatically, or stop the agent. Leaving the
folder blank limits the session to the running LAN host.

Use **Save and Quit to Title** in Minecraft and keep GameHarness open.
After the host finishes saving, GameHarness can start a vanilla server
on a copy and reconnect the agent. Expect a pause during the transfer.
The host and agent retain their separate inventories.

To return, open **Multiplayer → Direct Connection** and use the address
shown in GameHarness. Keep the same player name, including capitalization.
The original LAN port closes when the singleplayer host leaves.

**Stop agent** disconnects the agent while leaving a managed world open
for a connected human. **Save and close world** disconnects both players,
saves the managed copy and writes it back, keeping the previous save as
a backup. Wait for save confirmation before opening the original world.

A changed source folder, an active save lock or conflicting player IDs
can prevent the transfer. Keep both the original and the working copy
if saving fails.
