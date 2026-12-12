# Play with Co-Pilot

You control the keyboard. Your partner aims, mines, places workstations
and clicks through recipes. The default goal is an iron pickaxe. You
choose the route. Your partner checks what you can see and what you
carry each time it chooses a task.

## Launch the client

Use JDK 21 and a graphical desktop. From the repository root, run

```sh
sh mod/gradlew -p copilot runClient
```

The first launch needs network access for Fabric and Minecraft 1.21.4
assets. The Gradle bootstrap uses `curl`, `unzip` and `sha256sum`.
On macOS, use Java 21 and put GNU coreutils on your path.

Choose **Singleplayer** and open a Survival world. Add `-PcopilotFresh`
to the command to create a random Normal Survival world with cheats and
the bonus chest off. It opens paused at spawn. Each fresh launch reserves
a new folder under `local/copilot/saves/`. Press **Esc** to play.

For a shorter goal, add `-PcopilotGoal=wooden_pickaxe` or
`-PcopilotGoal=stone_pickaxe`. Co-Pilot has its own Fabric entry point
and reuses the Survival player's perception, aiming and crafting code.
Load the two mods separately.

## Play together

- Press **K** to give your partner the mouse. Walk with **WASD** and use
  the arrow keys to turn. Stop near a tree or exposed stone to let your
  partner mine. Walk over the drops to collect them.
- When prompted, open your inventory with **E**. Leave the crafting grid
  and cursor clear. Wait for the message to close the screen with **E**.
  Select a table or furnace with the hotbar key shown in chat and stop
  where there is room to place it.
- Lead the way to iron ore. Hold the sneak key while standing still to
  dig a step ahead. Release it to resume gathering. Stay near the furnace
  while the iron smelts. Your partner collects the ingots and uses the
  table to craft the pickaxe.

The prompts appear only on your client. You can play without typing.

## Enable model advice

The default controller runs locally. For model advice, install the project
dependencies with Bun, [connect an account](../setup.md) and add
`-PcopilotModel=MODEL_ID` using an available OpenAI Codex model ID.
After you press **K**, the model can select a task and suggest a short tip.
Requests may incur charges. If the provider is temporarily unavailable,
the local controller keeps playing while the client waits to retry.

Requests include the goal, inventory, held item, health, hunger, elevation,
heading, movement, distances to visible resources and available tasks.
The model sees the previous and current observations. Chat, player names,
world seed and raw keystrokes stay out of these requests.

## Take back the mouse

Press **K** again to take control, including in the inventory, at the
crafting table, at the furnace or in the pause menu. Close text chat first if it's open.
If you remap Co-Pilot in **Controls → Key Binds**, use a keyboard key.

While your partner owns the mouse, Minecraft ignores physical mouse motion,
buttons and scrolling. You can still walk, jump and select hotbar slots
with the keyboard. Moving pauses the partner's work. The gold cross in
menus shows where the partner is pointing. After crafting the pickaxe the
partner waits for you to take back the mouse. Leaving the world ends
the session.
