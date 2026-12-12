# Play ordinary Survival

Complete [setup](../setup.md) first. Use the same `GAMEHARNESS_DATA_DIR`
for desktop and terminal during setup and play. Their default directories
for EULA consent and model credentials differ.

## Start from a terminal

From the repository root, start a fresh Normal Survival world with a random
seed and no model calls:

```sh
bun run play:agent diamond
```

Keep this terminal open. The runner prints a directory under
`local/survival-agent/runs/`. Save the directory name (the **run basename**)
for [stopping](#stop-without-losing-the-save) or [continuing](recovery.md).

Choose a starting [milestone](../../src/shared/goals.ts):

- `wooden_pickaxe`, `stone_pickaxe`, `iron_pickaxe` or `diamond_pickaxe`:
  craft and retain that pickaxe. For a diamond pickaxe, saved totals must
  also show at least three diamond ore blocks mined and three diamonds collected.
- `diamond`: mine diamond ore, pick up a diamond and retain one.
- `nether_portal`: build a ten-block frame, light it and enter the Nether.
  The ordinary [verifier](../../src/agent/verify.ts) accepts bucket casting
  or placed obsidian. It doesn't require mining obsidian or obtaining diamonds.
  A lit frame alone can qualify for a [checkpoint](recovery.md), not a win.
  To verify a continued portal run, the save must also show a new ignition
  or the world's first recorded Nether entry during that attempt.

The runner checks live progress against the saved vanilla world after
shutdown. Only a verified win with a completed recording exits `0`. See
[behavior](behavior.md) for the broader goals and
[Survival evidence](../evidence/survival.md) for what runs have demonstrated.

## Add asynchronous model advice

Connect an account as described in [providers](../reference/providers.md).
Replace `PROVIDER/MODEL` with `openai-codex/` followed by the discovered
model ID. There's no default model.

```sh
bun run play:agent --strategy model --model PROVIDER/MODEL diamond
```

After `--strategy model`, put `--model` and optional `--task` before the
required goal. Put any [continuation or recovery option](recovery.md) and
its run basename **after** the goal. Don't pass a duration.

Usually omit `--task`. The [parser](../../src/agent/strategy-options.ts)
accepts only recognized ways to restate the selected goal, such as
`--task "Mine a diamond." diamond`. It rejects custom instructions,
extra constraints and mismatched goals.

Requests send game state, including inventory, vitals and observations, and
count toward account usage. The model suggests tasks. The local player can
defend itself, seek food or explore while waiting. If advice fails, it
doesn't switch to the model-free planner. Check `strategy.outcome` in
`outcome.json` for `strategy_applied` separately from the gameplay result.

## Desktop workspace

Run `bun run start` after building. **New run** defaults to **Diamond pickaxe**
and **With model**, then remembers your choices. Select a goal and either
**Player only** or **With model**. For model play, connect OpenAI in
**Settings** and choose a model. Select **Start run**. If it's disabled,
check the message below it and **Settings → Minecraft**. The desktop
manages one run and can't take over a terminal run.

Watch gameplay, milestones, health, food and deaths in the operator view.
If the video goes stale, use **Reconnect video** when offered. Select
**Inventory** or press **E** to inspect reported slots, including armor,
offhand and the 2×2 crafting grid when available. Press **E** again to
close this read-only view.

In model mode, **Model Thoughts** shows provider summaries or, if absent,
the model's rationale. These are model statements, not verified game facts.
Scroll up for older entries and select **Latest** to resume following them.
**Present** enlarges the live view and shows the latest thought when available.
Use **Exit (Esc)** or press **Esc** to return to the operator controls.

Wait for **Goal verified** on the result card before counting a win.
For eligible saves, select **Continue this world** and choose an available goal.

Choose **Watch replay** on the result card or in **History**, which includes
ordinary terminal runs and a goal filter. On synchronized recordings, use
**Play**, **Pause** and the timeline, or select a thought or marker to seek.
If **Replay timing unknown** appears, use the video's own controls. Replays
show only the footage, thoughts and progress samples recorded.

### Play in an existing save

Close the world in Minecraft and choose **World → Existing save**.
Enter the folder containing `level.dat`. Use a non-hardcore Survival world.
The saved difficulty is preserved. In a terminal, add `--world SAVE_DIRECTORY`.
GameHarness plays in a copy and saves it back after a clean stop, keeping a backup.
If the original changed during play, it keeps the working copy for recovery.

### Join a LAN world

Open a Survival world to LAN in Minecraft Java 1.21.4 on this computer.
In **New run → World**, choose **Join a LAN world**. Enter the port shown
in Minecraft chat and select **Join LAN world**. The default guest,
`HarnessAgent`, needs no second account or host mod. Keep the host in the
world while the guest plays. If you reopen the world, check the port again.
From the terminal, add `--lan-port PORT --lan-guest` after the goal.

For authenticated play, select **Official Launcher profile** and use a
different account from the host. To let the agent stay after the host leaves,
[prepare the server](../setup.md#prepare-the-server), enter the open world's
save folder and choose **When the host leaves**. After a clean save, you
can rejoin from **Multiplayer → Direct Connection** using the address
shown in GameHarness. **Save and close world** writes back the changes.

### Change the goal during play

Click the current goal in the operator view, choose the next one and click **Set goal**.
The heading updates when the agent accepts it. The agent keeps its
inventory. Elapsed time and model requests count from the start of the run.
In a managed world, if the agent still carries a target item it had at
the start, GameHarness declines the change and keeps the current goal.

### Talk to the agent in Minecraft

Open the regular in-game chat. When you and the agent are the only players,
you can write directly. In a larger group, start with the agent's profile
name, for example `HarnessAgent, what are you doing?`. Replies appear in
the same public chat.

Try `Chop 4 logs then return to diamonds`. The agent acknowledges the request,
cuts and collects the wood, and tells you when it resumes. A newer request
takes priority as soon as the current action can yield safely. Use `cancel request` to drop the current
request or `mine 2 stone then stop` to end the run after that job. Setting
a goal in the desktop panel clears outstanding requests.

Local chat understands common English and Russian greetings, status questions,
and requests for wood, building stone or any of the six Survival goals. With
model strategy, other addressed messages can go to the selected provider for
a conversational reply or task interpretation. These calls count toward the
session’s model usage. Player assignments and conversation context last for
the current connection.

## Watch and inspect runs

Run `bun run watch:agent` in a second terminal.

Open `http://127.0.0.1:4379/` locally. Keep it open across attempts or
close it without stopping play or recording. `bun run review:agent` serves
only separately exported MP4 clips on port `4381`.

Ordinary runs have no gameplay deadline, request count limit or per-run
recording or disk quota. If a particular trial calls for a time limit,
time it externally. The [runner](../../src/agent/run.ts) allows five
minutes for startup and ends play if reported ticks stop advancing for 20 seconds.
Three minutes without material change or five without a new goal milestone
trigger warnings in `history.jsonl`, not automatic stops.

Monitor free space. At launch, the default [storage check](../../src/agent/storage.ts)
counts managed files, reservations and 50 GiB of headroom against 300 GB.
The opt-in [development policy](../development/model-runs.md) instead warns
when new artifacts exceed 400 GB. Both require 1 GiB free beyond reservations.

Keep run files private. Review `screen.mp4` at 1× alongside `outcome.json`,
`events.jsonl` and `history.jsonl`. When present, `pauseEvidence` flags
pauses for review. Overlap with a pending model call doesn't establish cause.

## Stop without losing the save

On desktop, select **Stop run**, then **Stop? Confirm** within three seconds.
For a terminal run, use the printed **run basename**, not the full path:

```sh
RUN_BASENAME='replace-with-the-printed-run-basename'
bun run stop:agent "$RUN_BASENAME"
```

`stop:agent` only posts the request. Wait for the runner and its private
display to exit. Graceful server shutdown alone can take three minutes.

A clean operator stop normally gives **Stopped** on desktop or exit `1` from
`play:agent`. Before reusing a save, check `outcome.json` for
`status: "interrupted"` and `operatorStop.serverSaved: true`. In
`history.jsonl`, look for `operator_stop_accepted`, then `server_drained`
with `dimensionsSaved: true` and `escalation: null`, then `closed`. A stop
before the server starts has no save to confirm. See [recovery](recovery.md)
for clean continuations, portal checkpoints and interrupted saves.

## Two independent worlds

In another terminal, run `bun run play:agent --parallel-world nether_portal`.

Use `bun run watch:agent --parallel-world` in a separate terminal and open
`http://127.0.0.1:4383/`. Each run has its own display, world, recording and
basename. Use the matching basename with `stop:agent` for either run.

Put `--parallel-world` before any strategy options. This slot supports fresh
worlds and clean continuations, not crash recovery, orphan recovery or
incident replay. It shares storage accounting with the first run and capacity
with [single-run diagnostics](diagnostics.md).
