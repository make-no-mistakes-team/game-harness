# Continue or recover a Survival campaign

**Preserve the interrupted run before launching another world.** A new run
can replace the live marker or make the source too old to recover. If still
running, [stop it normally](play.md#stop-without-losing-the-save).

Work from the same checkout with the same official Launcher profile. Set
`RUN_BASENAME` to the last component of the printed attempt directory:

```sh
RUN_BASENAME='replace-with-the-printed-run-basename'
```

The [runner](../../src/agent/run.ts) copies the vanilla world into a new
attempt with its own server and recording. It accepts no external path or seed.
Keep [run artifacts private](../reference/security.md). Never edit a save,
marker or ledger to pass an admission check.

## Clean continuation

Use `--continue-from` for an ordinary, unassisted run with a clean server
exit, matching declaration and outcome, a final `closed` history entry and a
nonempty `screen.mp4`. Operator stops also require `operatorStop.serverSaved`
to be true. Keep the directory intact: the runner rejects links in the world
tree. Diagnostic worlds cannot become parents.

Choose the same goal if unfinished, or a later goal in the
[CLI goal order](../../src/shared/goals.ts). A verified win rules out the
same goal. For example, after a `diamond` win:

```sh
bun run play:agent --strategy model --model PROVIDER/MODEL diamond_pickaxe --continue-from "$RUN_BASENAME"
```

Replace `PROVIDER/MODEL` with a connected model ID. For a [custom objective](play.md#choose-the-model-and-permissions),
put `--task "..." custom` before the source flag and basename. From a
custom run, choose another custom objective or practice `beat_game`.
A continuation cannot count as a fresh full-game win.

Check `world.fresh: false` and `world.parentRun` in the new declaration.
The inventory and saved statistics carry over; the pending plan does not.
The [verifier](../../src/agent/verify.ts) compares against the copied save.
For example, earlier diamonds can count toward a diamond pickaxe, but the
player must craft the pickaxe in this attempt. Report a continuation as such.

## Reuse a portal world

A portal checkpoint is the exception to goal order. After a clean shutdown
of an unassisted `nether_portal` attempt, look for `Portal checkpoint saved`.
The runner tries to preserve a verified entry or a confirmed operator stop
with the player alive and the ten-block frame lit. Stopping before entry
earns no win. If checkpointing fails, keep the original run intact.

For a **different** goal the runner looks for the checkpoint first. Use
**Continue this world** in History when offered, or pass the original
basename even if the run has since rotated out of History:

```sh
bun run play:agent --strategy model --model PROVIDER/MODEL diamond --continue-from "$RUN_BASENAME"
```

The checkpoint contains the vanilla save and private proof of closure,
without the client, recording or model transcripts. Reuse it for other goals.
To finish `nether_portal` after ignition, keep the original recorded run:
the same goal uses that run, never the checkpoint.

## Before recovering an autosave

Both recovery flags require an interrupted **primary** run with its active
`live.json` marker, no outcome or closing claim, evidence that the player
joined and reported progress without winning, a recording and an intact
vanilla autosave. Keep any parents. The [autosave checks](../../src/agent/crash-autosave.ts)
reject a continuation that went backwards in goal order via a portal checkpoint.

Use the same or a later goal. Neither recovery flag accepts `--parallel-world`.
Only state Minecraft wrote to disk survives; the video may show later progress.
The new attempt records `world.crashAutosave` and inherits no win or life
receipts. After a clean close, continue from the **new** basename.

## Host-reboot autosave recovery

The interrupted run must be the latest across both ordinary slots, with no
tie. Its files and active marker must predate this boot. For an unfinished
`diamond` attempt:

```sh
bun run play:agent --strategy model --model PROVIDER/MODEL diamond --recover-crash-autosave "$RUN_BASENAME"
```

## Same-boot orphan recovery

**Linux only, for runs with a nonzero storage reservation.** The current runner
requests zero bytes, so even a systemd scope can't satisfy the [reservation
check](../../src/agent/storage.ts). Preserve the files. Eligibility after a
reboot is separate and not guaranteed.

For an older eligible run, use the latest primary and its exact original
systemd user `.scope` unit. [Source checks](../../src/agent/orphan-source.ts)
require journal evidence of startup within 120 seconds of scope creation
and of exit, an empty scope, no old display, server listener or source
writer, and an exclusive vanilla world lock. A missing process name or a
new scope with the same name proves nothing. A separate parallel run can
remain active only if its ownership and reservation agree.

Use a private Xvfb display **above the old display number**. Automatic
selection in `play:agent` can reuse the old number and block recovery.
For example, if the old number was below 120:

```sh
SOURCE_SCOPE='replace-with-the-original-user-scope.scope'
SURVIVAL_AGENT_ORPHAN_SCOPE="$SOURCE_SCOPE" \
  xvfb-run -a -n 120 -s '-screen 0 1280x720x24 -nolisten tcp' \
  bun src/agent/run.ts --strategy model --model PROVIDER/MODEL diamond --recover-orphan-autosave "$RUN_BASENAME"
```

## Release a stranded reservation

Use [release-orphan](../../src/agent/release-orphan.ts) only to abandon
recovery of an attributed **nonzero** primary reservation. Current runs
have no charge to clear. Release changes accounting only: it doesn't delete
files, recover progress, verify a goal or enable `--continue-from`.

On the same boot, the full [orphan and autosave checks](#same-boot-orphan-recovery)
still apply. Supply the original stopped scope:

```sh
bun run release-orphan "$RUN_BASENAME" --scope "$SOURCE_SCOPE"
```

After a reboot, omit the scope and unset any inherited scope setting:

```sh
env -u SURVIVAL_AGENT_ORPHAN_SCOPE bun run release-orphan "$RUN_BASENAME"
```

This route does not need playable region files. It still requires the
unique latest ordinary run, its unchanged pre-boot active marker and
declaration, no outcome and a matching ledger charge. An active primary
owner, a second-slot reservation or newer ledger activity blocks release.

## Model connection loss

The dedicated server keeps running behind Minecraft's menu. After a network
retry fails, the runner requests a save and closes the client and server.
Wait for confirmation. **Reconnect video** only restores the viewer.

In the result card or **History**, choose **Reconnect**. GameHarness
checks the original profile, provider account, model, task and save before
resuming in a new run. If startup fails before joining, retry from the
original save. **Reconnect world only** means the world survived but
strategy context couldn't be recovered. An unconfirmed save has no retry.

On the CLI, repeat the original model, effort, task, slot and permission
options. Replace the source option after the goal with
`--reconnect-from "$RUN_BASENAME"`. This is a continuation. A successful
connection check uses a model request. No reconnect happens automatically.

## Saved observations

Use **Save observed locations** or `--remember-world` on both the original run
and the continuation. A matching save, slot and player can restore selected
places and approaches. Locations may have changed. The new player must see
the target again before acting. A fresh world inherits none of this history.

Network recovery also tries to save a short record of the model's intent,
recent decisions and interrupted jobs even when the option is off.
[Recovery data](../reference/security.md#model-requests-and-memory) stays
bound to the saved run. It gives the model context to decide again.
Old actions and permissions don't resume automatically.

## Incident replay (diagnostic)

Incident replay starts the current player on a copy, without fixture edits.
It tests one [explicit order](../../src/diagnostics/orders.ts) through the current skills. The `--continue-from`
source and goal checks apply. For an unfinished `nether_portal` run:

```sh
bun run play:agent nether_portal --replay-incident "$RUN_BASENAME" --diagnostic-order cast_portal:shore:1
```

The copy records `world.type: "vanilla-incident-replay"` and
`world.fresh: false`. Use the [diagnostic viewer](diagnostics.md#single-lane-diagnostics).
Omit model flags and `--parallel-world`.
