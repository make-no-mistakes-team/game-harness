# GameHarness

GameHarness plays Minecraft Java Edition in Survival mode. Choose a milestone,
give the player a goal in plain language or ask it to beat the game. A connected
model plans the work. A Fabric mod moves, uses tools and handles danger while
the model thinks. You can watch live or replay an attempt. A full-game win
hasn't been demonstrated.

## Prerequisites

Use macOS or a Linux x64 desktop with Bun **1.4.4+**, Node.js **24+**,
JDK **21**, Python 3, GNU coreutils and FFmpeg. On macOS, install the
[Mac prerequisites](docs/setup.md#macos) and run directly on the host.
Linux needs Xvfb, `xauth`, `flock`, and FFmpeg with `x11grab` and
`libx264`. Sign in to the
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
**Accept and prepare**. Connect an account in **Settings → OpenAI**, choose
a model and a goal in **New run**, then select **Start run**. Model calls
send gameplay data and may incur charges. The export above also lets the
[terminal runner](docs/survival/play.md) use the same setup.

## Documentation

- [Product goals and behavior](docs/survival/behavior.md) · [What runs have demonstrated](docs/evidence/survival.md)
- [How the pieces fit together](docs/reference/architecture.md) · [Contributor workflow](docs/development/workflow.md)
- [All guides](docs/index.md)
