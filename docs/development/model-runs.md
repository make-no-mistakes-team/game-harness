# Model runs and evidence

Use this guide before starting, continuing or reviewing a run, and before
removing artifacts. For launch and stop commands see [Play Survival](../survival/play.md).

## Authorization

Ordinary gameplay development does **not** require a separate approval for
one run, another attempt or continued play. This applies on every branch.
There is no project-imposed default deadline, request budget or attempt count.
Do not ask for a limit just to start. Follow the user's current instructions:
if they say stop, don't launch, use one model or run once, that takes precedence.
Never silently substitute another model.

Use the operator's configured accounts and respect [Minecraft consent and
data boundaries](../reference/security.md#data-boundaries). Record the model
actually selected and whether the optional [Jev service](../reference/providers.md#optional-system-1-tactical-layer)
was enabled. Model use can incur charges. Startup, heartbeat, transport,
shutdown and disk checks still apply. The [operating guide](../survival/play.md#watch-and-inspect-runs)
explains the difference between warnings and stop conditions.

A **90-minute portal trial** is one example of a requested benchmark. It asks
whether the player can build, light and enter a portal in a fresh Normal
world within that time. For that trial, start the external clock at
`agent_ready`, keep it running across deaths and request a clean stop at the
deadline if the attempt hasn't ended. Report startup and shutdown separately.
This is neither a launch option nor the definition of beating Minecraft.

## Attempts and outcomes

Choose the evidence that answers the question. For a gameplay change, exercise
the ordinary player with the selected model and normal prompt early enough to
inspect the result. If the user asks for offline work only, stop after the
checks and say which transitions remain untested. A fixed diagnostic order
can isolate execution without exercising the planning handoff.

- Record the build, selected goal, strategy, fresh or continued world, any
  assistance, and any requested budget privately. Keep model identity and raw
  artifacts out of public reports.
- Check physical progress regularly. Follow the user's requested cadence.
  Compare inventory, position, health and actual work with the intended
  destination. Movement can be a loop and a stationary wait can be useful.
- If a run fails, preserve the evidence and confirm shutdown before repair.
  For an operator stop, check the [save receipts](../survival/play.md#stop-without-losing-the-save).
  For an interrupted process, start with [recovery](../survival/recovery.md).
- Report the outcome, elapsed time, request counts, deaths, failures and
  unfinished work. Distinguish an early operator stop from an expired budget.
  Neither establishes what would have happened with more time. The runner
  reports [available usage counters](../reference/providers.md#request-accounting).
  It can't determine monetary cost.

For comparisons, keep the same objective, assistance, control path and
measurement window. Include failed and interrupted attempts. Report changes
in build, model, world or setup. Never combine milestones from different
worlds as one playthrough. See [historical evidence](../evidence/survival.md).

## Manual review

Inspect representative footage at **original 1× speed** before presenting
it. Include the approach, action and aftermath. For scored footage, use no
internal cuts or added overlays. Compare with the trace, and judge task success
separately from natural aim and purposeful movement. Screenshots, counters
and automated playback cannot establish how the action looked. Report any
review limitation and treat user-observed defects as real.

When a noticeable gameplay change achieves its declared goal, share the
representative recording privately and ask for feedback before further
changes to that behavior. Group related changes for review. A failed trial
belongs in the failure analysis, not a request for visual approval.

## Checking pauses

The raw clock lives in `native-pause-timeline.tsv`. In `outcome.json`,
`pauseEvidence.allGameplay.over3000.witnesses` lists every candidate longer
than three seconds in version `survival-pause/v2`. Version 1 sampled only the
first twelve. New reports also encode every pair in a rolling window. A
`pairRanges` entry `[left, right]` pairs the onset at index `right` with each
earlier entry from `left` through `right - 1` in `qualifyingOnsetsMs`.

Check the ticks against the recording. A stationary player can be pouring
lava or waiting for water to drain. A player walking in circles can waste
a whole minute without triggering a pause. Overlap with a model request
doesn't establish the cause.

The behavior, camera and pause traces continue until shutdown. Look for
`trace_end` in the behavior trace, `#end` in the camera file and `end` in the
timeline. A missing footer leaves coverage uncertain. Check the camera's
dropped counts, including the last one on the footer, and any unsampled
intervals on the timeline before assessing motion.

## Artifact ownership

Ordinary attempts record compressed 30 fps video. The strategist sees
[structured observations](../survival/perception.md#what-the-model-receives),
not the recording. Keep worlds, footage, credentials, raw traces and review
links private. Preserve outcomes and usage when rotating development artifacts.
Running an experiment never authorizes deleting a user's world or publishing
its recording.

The optional `SURVIVAL_AGENT_ARTIFACT_CAMPAIGN=recovery-development` policy
changes [storage accounting](../../src/agent/storage.ts), not gameplay.
First activation requires drained lanes. It records a [baseline](../../src/agent/storage-campaign.ts)
for the managed roots. The 400 GB threshold counts new allocations above that
baseline and prompts review, not automatic deletion. Keep the same roots on
subsequent admissions. Pool and incident-replay lanes reject this setting.

[Standalone diagnostic batches](../survival/diagnostics.md#parallel-multi-scenario-harnesses)
bypass shared admission. Check their disk use separately. Before cleanup,
identify the owner and confirm all writers have stopped. Preserve user saves,
portal checkpoints, review pins, credentials, governance records and the
official Minecraft installation. Leave unattributed artifacts alone.
