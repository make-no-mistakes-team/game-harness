# Play ordinary Survival

The Fabric 1.21.4 local player handles movement, mining, crafting, combat,
descent, and portal construction. A configured model can advise it
asynchronously. Neither the implementation nor retained
[Survival evidence](../evidence/survival.md) proves diamonds and Nether entry
in one fresh campaign yet; see [behavior](behavior.md) for the acceptance bar.

For a new world, complete [setup](../setup.md) and prepare the server first.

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

## Minimal desktop launcher and viewer

Run `bun run start` (or `bun run dev` / `bun run desktop`) to open the minimal
desktop launcher. It handles provider login, Minecraft EULA consent, server
preparation, goal/strategy selection, start/stop controls, and a read-only live
view of the active client. It will not take over an already running CLI
attempt.

### Join the world you are playing

In Minecraft Java 1.21.4, open your Survival world to LAN and note the port in
chat. In GameHarness Settings choose **Join a LAN world**, leave **Local LAN
guest** selected, enter that port and click **Join LAN world**. The agent joins
as `HarnessAgent`. The host needs no additional mod or second account. To rejoin,
open the world to LAN again if necessary and enter its current port. Keep the
host in the world while the guest plays.

The guest uses Minecraft's LAN listing on the computer running GameHarness.
A server that requires online authentication needs an official agent profile.
**Official Launcher profile** also offers save-folder linking for continuing
after a local host leaves. The guest only needs the port.

If Minecraft runs on macOS and your Linux backend runs in a local Docker
Desktop container, start the LAN forwarder in a Mac terminal. Supply the
container name from `docker ps` and the port Minecraft announced.

```sh
python3 scripts/forward-mac-lan.py CONTAINER LAN_PORT
```

When it prints **World found**, use that port in GameHarness. Leave the command
running while you play. It forwards the local world's LAN announcement and
game connection into that container. You can reuse it when reopening the world
on the same port. Ctrl+C closes the forwarder.

### Change the goal during play

Under **Current goal**, choose **Change goal**, select the new objective and
press **Set goal**. The heading updates when the running player accepts it.
Inventory, elapsed time and the model request budget carry over. With model
strategy, **Model decision** shows the latest proposed action and its reason.
**Applied by agent** appears when the player accepts the plan.

The player can respawn repeatedly during ordinary play. Death-based stop rules
apply to diagnostic runs.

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
