# Test a prepared End fight

Build the mod on the Linux host and complete [setup](../setup.md),
including server preparation, EULA consent and a connected model.
The diagnostic launches a private loopback server and a local player
profile. The agent starts in the End with supplies, so this measures
the fight alone. A full campaign also requires reaching the island and
leaving through the exit portal.

```sh
bun run build:agent
bun run diagnose:dragon --model PROVIDER/MODEL --trial
```

Each invocation picks a fresh seed. The same seed controls terrain, the
arrival point on the natural island surface, the initial view and the kit.
Use `--seed NUMBER` to investigate a particular start. Model decisions and
combat timing can still vary.

The player gets iron or diamond equipment, cooked food, a water bucket
and building blocks. Most kits include a bow and 64–128 arrows. Some
have Infinity, a crossbow, just a few arrows or no ranged weapon. The
trial gives no potions, golden apples or enchanted armor.

## Score a series

Choose the sample size before starting. Keep the same build and model,
run at least five independent trials and keep the directories printed
by the runner, including losses. Use a separate sample to test a change
made after watching a failure.

```sh
bun src/diagnostics/dragon-score.ts RUN1 RUN2 RUN3 RUN4 RUN5
```

Three wins in five meet the 60% target for that sample. The score rejects
duplicate seeds, mixed builds and interrupted attempts. Report interruptions
separately. A selected melee-only start is useful for debugging, but it
doesn't belong in the random sample.

A win requires all ten crystals gone before the kill, a kill credited to
the agent in the saved vanilla statistics and a working model session.
The evaluator starts its 45-minute clock when the arena is ready. The
agent gets no deadline or server crystal count. It can respawn at the
initial position and collect its own drops. The server issues the kit
only once. Losing the equipment or exceeding the deadline fails the trial.

Check `declaration.json` for starting conditions and `result.json` for the
verdict. Compare `screen.mp4` against `behavior-trace.jsonl` for retreats,
repeat climbs and recoveries. The clocks in the recording and trace
start at different points. Keep [run evidence](../development/model-runs.md)
private. To interrupt a fight, create an empty `stop` file in its directory.

## Other diagnostics

For a fixed kit, omit `--trial` and specify `--mode full`. Add `--agents 2`
or `--agents 4` to record multiple players against one dragon. Practice
mode removes the crystals before combat. Portal mode starts in the
Overworld. These diagnostics have no deadline unless you set `--seconds N`.
