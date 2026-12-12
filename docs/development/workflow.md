# Changing GameHarness

Start with the [behavior contract](../survival/behavior.md). A portal attempt
can fail because the model chose the wrong bank, Java kept walking back to an
old waypoint, or the host lacked proof of entry. Locate the first point where
intent and observed behavior diverge before changing a prompt or a controller.

## Trace a decision

Use the private attempt directory printed by the runner. Keep identifiers,
recordings and raw contents local. For a live failure, follow the
[run and evidence rules](model-runs.md) before starting a replacement.

1. Check the goal, strategy and starting conditions in `declaration.json`.
   Use `history.jsonl` for readiness and shutdown. A continuation, ore reveal
   or prepared kit changes the claim you can make.
2. For model play, match `plan_published` to `plan_applied` by `planId` in
   `strategist/events.jsonl`. Compare the plan's `basisTick` and life with
   the situation at application. Check `replaceQueue` before assuming a new
   order should run first. Acknowledgment doesn't mean execution.
3. In `behavior-trace.jsonl`, follow task changes, local reflexes and action
   results over that interval. Compare a detour with progress toward the
   **requested** destination. A `task_finish` can report a partial result;
   a pickup can settle later. `strategist/state.json` is the latest snapshot,
   not a historical record.
4. Check `lives.jsonl` for death and respawn boundaries. Compare live claims
   with the final `outcome.json` and the [goal criteria](../survival/play.md#start-from-a-terminal).
   Review the matching footage for motion. Recording time, gameplay ticks
   and request timestamps have different origins.

If evidence is missing, say which conclusion it prevents. A full inventory
followed by repeated transfer failures calls for a capacity and recovery
check. Changing the model's material target alone cannot free a cursor slot.

## Pick the change boundary

Use the [ownership map](../reference/architecture.md) and follow both sides
of any interface you change.

- **New local skill:** define what the player can observe, what may interrupt
  the action, when to retry and how to confirm the result. Exercise recovery
  after interrupted work and a blocked approach. Don't teach one seed or route.
- **New model action:** align the plan tool, parser, Java task kind, dispatch,
  preconditions and receipts. Check delayed replies, active work and life or
  dimension changes. A task in a plan needn't be a user-selectable milestone.
- **New verified milestone:** check the [shared goal type](../../src/shared/goals.ts),
  CLI parser, desktop choices and progress path, continuation ordering, client
  claim, host retention and [saved-world proof](../../src/agent/verify.ts).
  Cover failure as well as success, including inherited progress. Keep the
  evaluator's evidence out of the player's observations.
- **Desktop:** use [DESIGN.md](../../DESIGN.md). Check real focus, keyboard
  navigation, narrow layouts and unavailable telemetry. Distinguish a live
  frame, a replay and an interface fixture. Don't start gameplay just to
  check a static layout.

## Choose checks

From the repository root after [setup](../setup.md), select the narrowest
checks covering the change and its callers. These examples don't start a
Minecraft world or use a live model:

```sh
bun run check:types
bun run check:unit tests/survival-agent-verify.test.ts
sh mod/gradlew -p mod test --tests 'io.gameharness.survival.SurfaceCourseTest'
bun run build:ui
```

[CI](../../.github/workflows/ci.yml) runs the mod tests, TypeScript check,
Bun tests and UI build. Rebuild the actor with `bun run build:agent` after
Java or mod resource changes. The model path checks the built JAR against
[the manifest](../../mod/src/main/resources/fabric.mod.json); update the
compatibility value when older actors can't honor the changed contract.

For a gameplay claim, follow [model runs](model-runs.md). Report observed
results and remaining gaps. Update [the relevant guide](documentation.md)
when behavior changes and follow [publication rules](publication.md) before
committing, integrating or pushing.
