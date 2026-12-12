# Play with Co-Pilot

You control the keyboard. Your partner aims, chops wood, places the
crafting table and clicks through recipes. This prototype has one objective,
a wooden pickaxe. A local controller chooses actions from visible blocks
and your inventory. It uses preset Russian chat messages and makes no
model requests.

## Launch the client

Use JDK 21 and a graphical desktop. From the repository root, run

```sh
sh mod/gradlew -p copilot runClient
```

The first launch needs network access for Fabric and Minecraft 1.21.4
assets. The Gradle bootstrap uses `curl`, `unzip` and `sha256sum`.
On macOS, use Java 21 and put GNU coreutils on your path.

Choose **Singleplayer** and create a Survival world. The development
client keeps its worlds in `local/copilot/saves/`. Co-Pilot builds as
a separate Fabric mod and shares the Survival player's perception, aiming
and crafting code. The two mods have separate entry points and cannot
load together.

## Make the first pickaxe

1. Press **K** to turn on your partner. Walk close to a tree, face the trunk
   and stop. Pick up the dropped wood by walking over it.
2. When your partner asks in chat, open your inventory with **E**.
   Leave the crafting grid and cursor clear. Wait for the partner to
   finish crafting, then close the inventory with **E**.
3. Select the table using the hotbar key shown in chat. Stop with room
   on level ground in front of you. The partner places and opens the table,
   then crafts the pickaxe. Close the screen when prompted.

Chat messages appear only on your client. You can ignore them. Movement
and manual mouse input interrupt assistance. Press **K** to take back
control, including during crafting. The partner stops when you have a
wooden pickaxe. Check **Controls → Key Binds** if you changed the bindings.
