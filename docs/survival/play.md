# Play ordinary Survival

Complete [setup](../setup.md) first. Use the same `GAMEHARNESS_DATA_DIR`
for desktop and terminal during setup and play. Their default directories
for EULA consent and model credentials differ.

## Start from a terminal

Choose a model discovered for your [connected account](../reference/providers.md).
Replace `PROVIDER/MODEL` with `openai-codex/` followed by its model ID. This
command starts a fresh random Normal world. Model calls can incur charges.

```sh
bun run play:agent --strategy model --model PROVIDER/MODEL diamond
```

Keep this terminal open. The runner prints a directory under
`local/survival-agent/runs/`. Save the directory name (the **run basename**)
for [stopping](#stop-without-losing-the-save) or [continuing](recovery.md).

Choose one [goal](../../src/shared/goals.ts) per attempt:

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
- `beat_game`: defeat the Ender Dragon and enter the
  exit portal in a single fresh, unassisted run. The host checks a live
  End visit followed by credits against the player's saved advancements
  and Dragon kill. Continuing a world counts as practice.
- `custom`: give the player an objective in your own words.
  A model report ends the attempt as **unverified**, never a benchmark win.

The runner checks live progress against the saved vanilla world after
shutdown. Only a verified win with a completed recording exits `0`. See
[behavior](behavior.md) for the broader goals and
[Survival evidence](../evidence/survival.md) for what runs have demonstrated.

## Choose the model and permissions

Ordinary runs require an explicit model. Old commands without `--strategy model`
stop before inference. You can still watch Player only recordings and use
eligible saves for a new run.

Put `--model` and any `--reasoning` or `--task` option before the goal.
For example, add `--reasoning high` if the chosen model offers High.
Omit it or use `--reasoning auto` for the provider default. The CLI
doesn't inherit the desktop preference. Put [continuation and recovery
options](recovery.md) **after** the goal. Don't pass a duration.

For **Custom goal**, put a single line of up to 500 characters before `custom`:

```sh
bun run play:agent --strategy model --model PROVIDER/MODEL --task "Build a shelter beside a river and sleep there" custom
```

Keep secrets out of the objective. The model receives it and local history
retains it. For a built-in goal, omit `--task` or use a
[recognized restatement](../../src/agent/strategy-options.ts) of that goal.

Requests send the objective and observations to the model. The player
can keep working, defend itself and eat while a decision is pending.
See [request accounting](../reference/providers.md#request-accounting)
for plan acceptance and [recovery](recovery.md#model-connection-loss)
if play stops after network retries.

Two optional settings precede `--strategy`. Both start off.

- `--wiki` allows background [Minecraft Wiki lookups](../reference/security.md#minecraft-wiki).
  The run records this choice even if the model never asks a question.
- `--remember-world` saves observed locations for [later use in the same world](recovery.md#saved-observations).

## Desktop workspace

Run `bun run start` after building. Connect OpenAI in **Settings**. In
**New run**, select a goal and a model. After upgrading from Player only,
select a model explicitly. **Reasoning** offers**Reasoning** offers **Auto** and the
levels available for that model. The launcher remembers each model's
choice separately. If a level becomes unavailable, choose another or Auto.

Select **Start run**. If it's disabled, check the message below it and
**Settings → Minecraft**. The desktop manages one run and can't take over
a terminal run.

Watch gameplay, health, food and deaths in the operator view. **Plan** shows the current branches and action results. Select
**Expand** for a larger view or **Milestones** for separate benchmark
observations. Local reflexes can briefly take over from a planned action.
If the video goes stale, use **Reconnect video** when offered. Select
**Inventory** or press **E** to inspect reported slots, including armor,
offhand and the 2×2 crafting grid when available. Press **E** again to
close this read-only view.

**Model Thoughts** shows provider summaries or, if absent,
the model's rationale. Check those statements against actual progress.
Scroll up for older entries and select **Latest** to resume following them.
**Present** enlarges the live view and shows the latest thought when available.
Use **Exit (Esc)** or press **Esc** to return to the operator controls.

Wait for **Goal verified** on the result card before counting a win.
For eligible saves, select **Continue this world** and choose an available goal.

Choose **Watch replay** on the result card or in **History**, which includes
ordinary terminal runs and a goal filter. On synchronized recordings, use
**Play**, **Pause** and the timeline, or select a thought or marker to seek.
If **Replay timing unknown** appears, use the video's own controls. Replays
show recorded data only. With known timing, the plan follows the scrubber.
Older runs may have no plan history.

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

Before launch the [memory check](../../src/agent/memory-pressure.ts) requires
5 GiB for the run plus a desktop reserve of one eighth of physical RAM
(between 2 and 4 GiB). It uses Linux `MemAvailable` and checks recent
[memory pressure](https://docs.kernel.org/accounting/psi.html) where available.

During play the runner samples once per second. It requests a clean stop
after two readings below the reserve, immediately below three quarters of
the reserve, or on heavy memory pressure. A sudden spike can still outrun
shutdown. Wait for save confirmation, free memory and [continue the world](recovery.md)
if it's eligible. GameHarness won't restart it automatically.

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

In another terminal, run `bun run play:agent --parallel-world --strategy model --model PROVIDER/MODEL nether_portal`.

Use `bun run watch:agent --parallel-world` in a separate terminal and open
`http://127.0.0.1:4383/`. Each run has its own display, world, recording and
basename. Use the matching basename with `stop:agent` for either run.

Put `--parallel-world` before any strategy options. This slot supports fresh
worlds and clean continuations, not crash recovery, orphan recovery or
incident replay. It shares storage accounting with the first run and capacity
with [single-run diagnostics](diagnostics.md).
