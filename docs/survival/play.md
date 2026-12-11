# Play ordinary Survival

The Fabric 1.21.4 local player handles movement, mining, crafting, combat,
descent, and portal construction. A configured model can advise it
asynchronously. Neither the implementation nor retained
[Survival evidence](../evidence/survival.md) proves diamonds and Nether entry
in one fresh campaign yet; see [behavior](behavior.md) for the acceptance bar.

Complete [setup](../setup.md) first (Minecraft 1.21.4, official Launcher login,
explicit EULA consent, and server download).

```sh
bun run build:agent
bun run play:agent diamond
```

Available goals (owned by [`src/shared/goals.ts`](../../src/shared/goals.ts)):
`wooden_pickaxe`, `stone_pickaxe`, `iron_pickaxe`, `diamond`,
`diamond_pickaxe`, and `nether_portal`. Runs have no wall-time or per-run
recording/storage cap; `STARTUP_MS` is 5 minutes (`300,000 ms`), graceful
server shutdown (`SERVER_SHUTDOWN_LIMITS`) is bounded at 3 minutes
(`180,000 ms`), and global storage caps (`300 GB` / `400 GB` plus a `1 GB`
free-disk floor) still apply. Only a verified goal exits `0`; startup,
heartbeat, stall, process-exit, and verification failures report distinct exit
states.

## Add asynchronous model advice

After connecting a supported model account in the desktop launcher:

```sh
bun run play:agent --strategy model --model PROVIDER/MODEL diamond
```

Replace `PROVIDER/MODEL` with a connected provider-qualified model identifier.
Place strategy flags **before** the goal and continuation/recovery flags
**after** the goal. Runs have no per-run request cap.

Local execution starts immediately and keeps playing if the strategist is slow,
abstains, or loses connectivity. In `--strategy model` mode, Java `TaskRunner`
does not inject hardcoded goal-specific fallback recipes; while awaiting advice,
it only collects nearby drops or explores while local safety reflexes stay
active. Advice selects a macro task queue or target direction at safe
transitions via `StrategistBridge`; it cannot inject raw clicks, spend items
directly, or pause combat reflexes. Routine prompts send `state.json` (goal,
vitals, inventory, merged `environment`, `nearbyFluids`, `portal.lastScan`,
`spatial`, `caves`, `lastDeath`, `stallAlert`, `macroLoopAlert`, task queue,
receipts, and optional System 1 tactical advice). Requests count toward account
usage; see [providers](../reference/providers.md) for System 1 configuration.

## Desktop workspace

Run `bun run start` (or `bun run dev` / `bun run desktop`). In **New run**,
choose a goal and **Player only** or **With model**, select a connected model
when needed, then **Start run**. Settings holds OpenAI authentication, the
optional Jev key, Minecraft readiness, EULA consent, and licenses.
The GUI starts one run and cannot attach to a terminal-owned attempt.

The operator view shows real gameplay, progress, health, food, and deaths.
**Inventory** (or **E**) shows reported slot contents in Minecraft's inventory
layout, including armor, offhand, and the 2×2 crafting slots. The character
preview is omitted. Artwork comes from your installed client, not bundled game
assets. The inventory view is read-only and sends no gameplay input.

**Model thoughts** shows the provider's reasoning summary, or the model's
rationale if no summary was supplied. These are the model's statements, not
verified game facts. Scroll up to read older thoughts; **Latest** returns to
the newest entry. Player-only runs have no thoughts feed. **Present** switches
to the larger viewing layout; **Esc** returns to the operator view.

**Stop run** asks for confirmation before saving and closing the owned world.
Wait for the final outcome. **Goal verified** requires the runner's completed
vanilla verification; an inventory item alone is not a verified result.
**Continue this world** is available only for eligible cleanly closed runs.

**History** lists ordinary attempts, including terminal runs, with a goal
filter. Open **Watch replay** for the recording and recorded thoughts; selecting
a thought seeks to its time. Older runs without slot or thought recordings
cannot reconstruct that missing data.

## Watch and inspect runs

In a second terminal:

```sh
bun run watch:agent
```

Open `http://127.0.0.1:4379/` locally. Closing the browser tab never stops
recording; keep it open across attempts. To view exported review packages
locally, run `bun run review:agent`.

Each launch prints its private attempt directory under `local/survival-agent/`.
Inspect `screen.mp4` at 1× speed alongside `outcome.json`, `events.jsonl`, and
`history.jsonl`. Never commit or publish raw run paths or payloads.
`pauseEvidence` flags long stalls and clusters of short stops separately from
provider overlap (pause-timeline journal bounds are `163,840` rows / `10,240,000`
bytes).

## Stop without losing the save

Use the printed **run basename** (not a filesystem path):

```sh
RUN_BASENAME='replace-with-the-printed-run-basename'
bun run stop:agent "$RUN_BASENAME"
```

Wait for the launcher and its private display to exit cleanly. The script
([`src/agent/operator-stop.ts`](../../src/agent/operator-stop.ts)) posts a stop
request; the runner acknowledges it with `operator_stop_accepted`, exits `1`,
and records `closed` / `interrupted`. Confirm `operatorStop.serverSaved: true`
in `outcome.json` and `dimensionsSaved: true` with no escalation in
`server_drained`. Killing the launcher or display directly leaves save closure
unconfirmed.

To continue or recover a saved campaign, follow [recovery](recovery.md).
Reloading a save that already finished the requested goal never earns a new
win.

## Two independent worlds

Run a second fresh or cleanly continued Survival world in parallel:

```sh
bun run play:agent --parallel-world --strategy model --model PROVIDER/MODEL nether_portal
bun run watch:agent --parallel-world
```

The second slot streams on `http://127.0.0.1:4383/` with its own display,
world, inventory, recording, and run ID. It shares capacity with single-lane
diagnostics and cannot combine with crash/orphan recovery or incident replay.
Both slots share artifact accounting owned by
[`src/agent/storage.ts`](../../src/agent/storage.ts) and governed by
[model runs](../development/model-runs.md).

A diamond in one world and Nether entry in another do not satisfy the
same-campaign target. Report failed attempts alongside successes, and keep
[diagnostics](diagnostics.md) separate from campaign claims.
