# Play with Co-Pilot

You and a model share one character in singleplayer Survival. You use the
keyboard. Your partner looks around, aims, uses the mouse buttons, scrolls
the hotbar and clicks in menus. Press **K** to hand over the mouse or take
it back. You can play without typing in chat.

## Start a world

Use a graphical desktop, JDK 21, Bun and the project dependencies. Follow
[Setup](../setup.md) to connect a GameHarness account. Choose an available
OpenAI Codex model ID and replace `MODEL_ID` in this command. Run it from
the repository root.

```sh
sh mod/gradlew -p copilot runClient -PcopilotFresh -PcopilotModel=MODEL_ID
```

The first build downloads Fabric and Minecraft 1.21.4 assets. The Gradle
wrapper needs `curl`, `unzip` and `sha256sum`. On macOS, put Java 21 and
GNU coreutils on your path.

Each fresh launch creates a random Normal Survival world under
`local/copilot/saves/` with cheats and the bonus chest off. Press **Esc**
to leave the pause menu at spawn, then **K** to start playing together.
To return to a save, omit `-PcopilotFresh` and choose **Singleplayer**.

The default objective is Survival. Add `-PcopilotGoal=iron_pickaxe` for a
specific milestone or pass a short objective in quotes. The model can
continue after the milestone. Press **K** to stop its work.

## Share the controls

- Walk, jump, sneak and select hotbar slots normally. The camera can turn
  further while you stand still. Watch your footing when you start moving.
  The partner can point out a drop, but only you can stop walking.
- Follow the view to approach a landmark or take another path. The partner
  checks what you can reach and can change plans as you move. Walk over
  dropped items to pick them up.
- Open your inventory with **E** when needed. Leave the cursor and crafting
  grid empty. The partner can open a nearby workbench or furnace by clicking
  on it. It can make several items in the same window. You close the window.
- Watch the camera and local chat for guidance. Messages are generated in
  Russian and also appear in supported menus. They stay on your client.
  There are no required replies or special movement signals.

While Co-Pilot owns the mouse, Minecraft ignores physical mouse motion,
clicks and scrolling. A gold cross shows the pointer in menus. Press **K**
to take over even in a menu. Close text chat first. If you rebind the
toggle under **Controls → Key Binds**, choose a keyboard key.

Pausing, losing focus or opening an unsupported screen suspends work.
The partner checks the current state when play resumes. Leaving the world
ends the session. Co-Pilot and the autonomous Survival player have separate
Fabric entry points. Load only one of them.

## Model use and limits

Model requests start after handoff and may incur charges. They include
your objective, position, movement, inventory, health, nearby landmarks,
terrain, approximate sound cues, open screen, inventory key binding and
recent actions. See [Survival perception](perception.md) for what the
client can observe. The planner receives no chat history from the player,
player names, raw keystrokes, world seed or video.

Without `-PcopilotModel`, the client can observe, look around and react
to immediate threats or hunger. It has no planner or partner dialogue.
If the model goes offline, the client can continue a previously accepted
plan while it waits to retry. Take the mouse back to play manually.

Inventory, crafting table and furnace are the supported workspaces.
A visible resource may be out of reach, and the partner can miss a route
or suggest an unsafe one. Check the terrain yourself before stepping off
a ledge.
