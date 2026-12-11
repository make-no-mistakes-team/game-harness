# Architecture and ownership

GameHarness pairs a local Java 21 Fabric 1.21.4 Survival player with an
asynchronous TypeScript strategist and host runner. Model selection is
provider-agnostic; local gameplay continues without waiting for model replies.
See [playing Survival](../survival/play.md) and
[behavior](../survival/behavior.md).

## Repository layout

| Path | Ownership |
| --- | --- |
| `mod/` | Fabric 1.21.4 client mod (`mod/gradlew`, `mod/build.gradle`, `mod/settings.gradle`), JUnit 5 suites under `mod/src/test/java/io/gameharness/survival/`, and launcher helpers in `mod/bootstrap/` (`Bootstrap.java`, `launcher-auth.py`). |
| `src/agent/` | CLI runner (`run.ts`), option parsing (`strategy-options.ts`), SQLite admission/storage (`storage.ts`, `storage-campaign.ts`, `paths.ts`), continuation and recovery (`crash-autosave.ts`, `orphan-source.ts`, `release-orphan.ts`, `operator-stop.ts`), life/pause tracking (`lives.ts`, `pause-evidence.ts`), verification (`verify.ts`), and local stream/review servers (`watch.ts`, `reviews.ts`). |
| `src/strategist/` | Goal-agnostic asynchronous macro strategist (`strategist.ts`) and optional System 1 tactical decider (`system-one.ts`) wired to `StrategistBridge`. |
| `src/minecraft/` | Managed Fabric client/server launch and artifact handling (`client.ts`, `fabric-profile.ts`, `server-artifact.ts`, `mod-artifact.ts`, `java-network.ts`, `launch-fault.ts`). |
| `src/auth/` | Provider authentication, credential store, session drain, and inference transport (`manager.ts`, `worker.ts`, `protocol.ts`, `network.ts`, `session.ts`, `inference.ts`). |
| `src/diagnostics/` | Prepared single-mechanism and parallel test runners (`pool.ts`, `combat.ts`, `descent.ts`). |
| `src/shared/` | Goal, auth, inventory, thoughts, and GUI history/readiness contracts. |
| `src/server/`, `web/`, `desktop/` | Authenticated local HTTP/video server, operator and Presentation views, inventory, history/replay, and Electron process ownership. |
| `scripts/`, `tests/` | Check and desktop launch scripts (`check.ts`, `dev.ts`, `start.ts`, `desktop.ts`) and Bun test suites. |

Private runtime state, credentials, worlds, and recordings stay gitignored
under `local/runtime/`, `local/survival-agent/`, and `local/survival-pilot/`.

## v2 Java Survival mod

All gameplay execution runs inside the Minecraft client under
`mod/src/client/java/io/gameharness/survival/`:

| Module | Responsibility |
| --- | --- |
| `AgentClient` | Client tick entry point, lifecycle hooks, telemetry snapshots, and bridge wiring. |
| `TaskRunner` | Top-level Survival progression loop: wood, stone, ores, crafting, smelting, food, and goal transitions (goal-agnostic drop/explore continuity when `--strategy model` awaits advice). |
| `VanillaRecipeCatalog` | Dynamic vanilla 1.21.4 crafting and smelting recipe resolution. |
| `Motor` | Bounded variable-speed camera aiming, humanized discrete flick-and-hold entity aim, calm directional shield gaze, gimbal-safe pitch/yaw handling, and movement keys. |
| `Perception`, `AgentOpticalSight` | Camera-projected block/entity observation, baked-model alpha ray checks, spatial summary, and local terrain memory. |
| `Pathfinder`, `RouteExecutor` | 3D A* path planning, headroom/staircase checks, pillar execution, and unreachable target blacklisting. |
| `GuiHands`, `AgentGuiPointer`, `AgentCraftClick`, `AgentFurnaceSync` | Organic cursor movement, inventory/crafting/furnace interactions, and mixed-stack batch clamping. |
| `SurvivalReflexes`, `CombatPlanner` | Hostile threat scoring, combat-flow escape checks, backpack auto-equip, shielding, active crowd kiting, `RETREAT_EAT`, `TUNNEL_ESCAPE` / burrow shelters, lava/water discipline, and gravel suffocation recovery. |
| `SafeDescent` | Multi-method high-drop and cliff descent (water clutch/pour with sole-bucket protection, boat drop, stairs, edge blocks) with lava/unseen-floor refusal and tall-aquifer breathing pockets. |
| `CaveExplorer` | Perception-honest cave, ravine, and descending frontier tracking plus tunnel lighting. |
| `PortalCaster` | Single-bucket shore-cast Nether portal builder for curved, deep-lava (`y = -54`), and low-ceiling natural shorelines plus compact `diagnose:pool` casting, ignition, and entry. |
| `DeathMemory`, `ProgressMonitor` | Death-site tracking (preserving high-value unrecovered records across empty corpse-run deaths) plus `stallAlert` and multi-minute `macroLoopAlert` trajectory diagnostics. |
| `InventoryTriage` | Automated clutter disposal while protecting tools, fuel, food, torches, buckets, and ore. |
| `StrategistBridge`, `AgentPauseEpisodes` | Non-blocking `state.json` publishing (`environment`, `nearbyFluids`, `portal.lastScan`, `spatial`, `caves`, `lastDeath`, `stallAlert`, `macroLoopAlert`), advice intake, and pause-window telemetry. |

## Host and UI process boundaries

`src/agent/run.ts` supervises one attempt at a time per lane: it validates
admission and artifact budgets via `src/agent/storage.ts`, launches an isolated
`Xvfb` display, managed 1.21.4 server, FFmpeg recorder, and Fabric client, and
optionally runs `src/strategist/strategist.ts` alongside play. Clean shutdown
drains the server and writes `outcome.json` before `src/agent/verify.ts` reads
saved vanilla statistics.

The desktop app (`desktop/` + `web/` + `src/server/`) starts one owned run and
provides read-only live viewing, inventory slots, model summaries, replay, and
clean continuation. It never injects raw gameplay input or hijacks a
terminal-owned run. The server reads game artwork from the user's installed
Minecraft jar; the application does not redistribute those textures.
Provider summaries are captured separately from the player's activity and
verified result. Replay exposes recorded operator data without expanding the
model's observation rights.
See [providers](providers.md) and [security](security.md) for auth and
isolation boundaries.
