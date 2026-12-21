# Survival diagnostics

To check one mechanic, start with a [Java test](#java-unit-tests). To see it
in Minecraft, complete [setup](../setup.md) and follow the
[run and evidence rules](../development/model-runs.md) first. Diagnostics
cannot establish [ordinary Survival progress](behavior.md) or supply a
continuation world.

## Single-lane diagnostics

The prepared pool and [incident replay](recovery.md#incident-replay-diagnostic)
share the second slot with `--parallel-world`. Run only one of the three at
a time. An ordinary primary attempt can continue alongside it. Pool and
replay reject `SURVIVAL_AGENT_ARTIFACT_CAMPAIGN` and model strategy flags.
They have no `stop:agent` channel. Start the viewer in another terminal and
open `http://127.0.0.1:4382/` locally:

```sh
bun run watch:agent --diagnostic
```

For the [pool trial](../../src/diagnostics/pool.ts), run:

```sh
bun run diagnose:pool
```

The player starts in flat Normal Survival beside a 7×6 pool one block deep
(42 lava sources, time set to tick 1000 before join). The player gets
a stone pickaxe, water bucket, flint and steel, 64 cobblestone and 8 cooked
beef. There is no starting obsidian, mold, frame or diamond supply.

The [verifier](../../src/agent/verify.ts) requires the compact shore cast
(two passive cells and eight pours), ignition and Nether entry. It checks
frame geometry and saved vanilla statistics. The trial allows at most ten
support blocks and no obsidian mining or placement, diamond pickaxe use,
crafting or breakage, or deaths. Inspect the video for flooding and water
recovery; a pass alone doesn't establish either.

### Ore assistance uses the ordinary slot

```sh
bun run play:agent --diagnostic-reveal-ores diamond
```

This exposes loaded coal, iron and diamond ore coordinates. The run uses
the primary slot and `bun run watch:agent` by default, **not** the diagnostic
viewer. If you select `--parallel-world`, use `bun run watch:agent --parallel-world`.
The [ordinary stop command](play.md#stop-without-losing-the-save) applies.
Even a verified result carries `claimScope: "ore-assisted-diagnostic"` and
`campaignProof: false`.

## Ender Dragon trials

To measure crystal clearing and dragon kills across fresh End islands,
run the [End trial guide](dragon.md). Each trial gives one player a random
kit and a single initial spawn. A death can still lead to a win if the
agent recovers its gear. The evaluator stops the trial after 45 minutes.

## Parallel multi-scenario harnesses

Use `--list` to inspect cases without launching Minecraft. **Don't use
`--help` here.** Both parsers ignore unknown flags, and an unfiltered
command starts the full batch. Each batch includes a model-required case
that fails without an explicit model.

```sh
bun run diagnose:combat --list
bun run diagnose:descent --list
```

These workers write `eula=true` without the ordinary runner's consent
check. Accept the EULA before running them. They use `GAMEHARNESS_DATA_DIR`
or `local/runtime` for the server JAR and model authentication. They bypass
shared slot locks and storage admission. Check free space and set a safe
`--concurrency` for the host; combat caps it at four, descent has no such cap.

Choose unique, comma-separated IDs from the list. Use `--scenarios` even
for one case. These examples each start one model-free scenario:

```sh
bun run diagnose:combat --scenarios zombie_uneven --concurrency 1
bun run diagnose:descent --scenarios lava_pit_refusal --concurrency 1
```

- [Combat](../../src/diagnostics/combat.ts) exercises shielding, kiting,
  retreat and shelter. Even the `survival_` cases on natural terrain use
  supplied kits and summoned mobs. Some also set hunger or inflict damage.
- [Descent](../../src/diagnostics/descent.ts) prepares cliffs and caverns
  for water, boat, stair and block descents. In `lava_pit_refusal`, the
  fixture requests a water clutch. Refusing the jump and staying safe is
  the expected result.

Only `model_combat_decision` and `model_descent_decision` start live advice.
For a model case, add `--model PROVIDER/MODEL` using a connected
model ID. These workers supply their own objectives. The other cases ignore
`--model`. Set `--seconds` to a positive number to change the observation
window after setup, not the total process lifetime. Descent enforces a
ten-second minimum.

The batch launcher gives each worker a separate Xvfb display, loopback
port, client directory and 30 fps recording. **Never invoke `--single`
on your desktop.** It's a worker entry point that takes `--run-dir` and
trusts the inherited display.

By default, private batches go under `local/survival-agent/` in
`combat-diagnostics/` or `descent-diagnostics/`. `COMBAT_DIAG_OUT_DIR` and
`DESCENT_DIAG_OUT_DIR` override those roots. If using `--out-dir`, supply a
private absolute path: combat adds a batch subdirectory, descent writes
the batch directly there. Never reuse a batch directory. A failed worker
could leave an old `result.json` looking current.

Read `summary.json` for the batch and `result.json` for each completed
scenario. A failed case makes the batch exit nonzero. Confirm all workers
have stopped before reviewing or removing any authorized artifacts.

## Java unit tests

Run a focused JUnit test without launching Minecraft, for example:

```sh
sh mod/gradlew -p mod test --tests 'io.gameharness.survival.PortalCasterTest'
```

Choose another class from the [Java tests](../../mod/src/test/java/io/gameharness/survival/)
or run `bun run test:mod` for the full mod suite.

## Reading stalls and claim limits

For runner-managed diagnostics, compare `outcome.json` and its `pauseEvidence`
when present with `screen.mp4` at 1× speed. For standalone batches, pair the
scenario result with its recording. Distinguish useful work and waits such
as smelting from obstructions and idle gaps. Camera motion alone proves
no progress. Report the starting kit, assistance, time allowance and failures
alongside each result. Keep recordings, worlds and raw reports private.
