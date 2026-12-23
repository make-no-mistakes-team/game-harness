# GameHarness

GameHarness plays Minecraft Java Edition in Survival mode. Choose a milestone,
from crafting a wooden pickaxe to entering the Nether. With a connected
model you can also set a goal in plain language or ask the player to beat
the game. A full-game win hasn't been demonstrated.

Play with local rules alone or let a connected model plan what to do next.
The same Fabric mod sees the world, moves, uses tools and handles danger
while the model thinks. You can watch live or replay a recorded attempt.

[Project walkthrough, diagrams and checks](docs/defense.md)

## Prerequisites

Use macOS or a Linux x64 desktop with Bun **1.4.4+**, Node.js **24+**,
JDK **21**, Python 3, GNU coreutils and FFmpeg. On macOS, install the
[Mac prerequisites](docs/setup.md#macos) and run directly on the host.
Linux also needs Xvfb, `xauth` and `flock`. Sign in to the
official Minecraft Launcher with Java Edition access and run vanilla
**1.21.4** once. See [setup](docs/setup.md) for system packages and checks.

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
