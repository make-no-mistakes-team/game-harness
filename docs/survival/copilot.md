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

1. Face a nearby tree and press **K** to give your partner the mouse.
   Walk up to the trunk and stop. Pick up the dropped wood by walking over it.
2. When your partner asks in chat, open your inventory with **E**.
   Leave the crafting grid and cursor clear. Wait for the partner to
   finish crafting, then close the inventory with **E**.
3. Select the table using the hotbar key shown in chat. Stop with room
   on level ground in front of you. The partner places and opens the table,
   then crafts the pickaxe. Close the screen when prompted.

Chat messages appear only on your client. You can ignore them.

## Take back the mouse

Press **K** again to take control, including in the inventory, at the
crafting table or in the pause menu. Close text chat first if it's open.
If you remap Co-Pilot in **Controls → Key Binds**, use a keyboard key.

While your partner owns the mouse, Minecraft ignores physical mouse motion,
buttons and scrolling. You can still walk, jump and select hotbar slots
with the keyboard. Moving pauses the partner's work. The gold cross in
menus shows where the partner is pointing. After crafting the pickaxe the
partner waits for you to take back the mouse. Leaving the world ends
the session.
