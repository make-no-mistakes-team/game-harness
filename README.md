# GameHarness

GameHarness is a Minecraft Java Edition Survival player. The goal is to
beat Minecraft from a fresh world and let players set their own gameplay
tasks in plain language. **Today you choose one of six milestones**, from
crafting a wooden pickaxe to building a portal and entering the Nether.

Play with local rules alone or let a connected model plan what to do next.
The same Fabric mod sees the world, moves, uses tools and handles danger
while the model thinks. You can watch live or replay a recorded attempt.

## Prerequisites

Use a Linux x64 desktop, Bun **1.3.14+**, Node.js **24+**, JDK **21**, Python 3,
Xvfb with `xauth`, FFmpeg with `x11grab` and `libx264`, and Minecraft Java
**1.21.4**. To play in a GameHarness-managed world, sign in to the official
Launcher with Java Edition access and launch the game once. For a local
[LAN guest](docs/survival/play.md#join-a-lan-world), install the same
client files. See [setup](docs/setup.md) for system packages and checks.

## Install and launch

From the repository root, with `JAVA_HOME` pointing at JDK 21:

```sh
bun install --frozen-lockfile
node node_modules/electron/install.js
bun run build
export GAMEHARNESS_DATA_DIR="$PWD/local/runtime"
bun run start
```

In **Settings → Minecraft**, read the EULA and, if you agree, choose
**Accept and prepare**. Wait for preparation to finish. For a first run
without a model account, choose **Player only** in **New run**.

The export above lets the desktop and terminal share setup. In a new
terminal at the repository root, you can instead start a model-free run:

```sh
bun run play:agent wooden_pickaxe
```

Watch from another terminal with `bun run watch:agent`.
For model selection, live controls and a clean stop, see
[Play Survival](docs/survival/play.md).

## Documentation

- [Product goals and behavior](docs/survival/behavior.md) · [What runs have demonstrated](docs/evidence/survival.md)
- [How the pieces fit together](docs/reference/architecture.md) · [Contributor workflow](docs/development/workflow.md)
- [All guides](docs/index.md)
