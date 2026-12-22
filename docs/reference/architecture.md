# Architecture and ownership

A model might ask the player to fill a bucket at a remembered spring. The
Java client can find the bank unsafe, try another angle, or report that the
source is no longer reachable. The host can record that the plan arrived
without claiming the bucket filled. Those are three distinct decisions.

Read [the behavior contract](../survival/behavior.md) for what good play
looks like. Use [the contributor workflow](../development/workflow.md)
to trace an actual attempt.

## One attempt, several clocks

[The CLI runner](../../src/agent/run.ts) owns the attempt. The desktop starts
the same runner through [its manager](../../src/server/survival-agent.ts).
Each launch uses a managed vanilla 1.21.4 server, a Fabric client and an
FFmpeg recorder. The server owns the world. The player lives in the client.
The recorder reads the [isolated game output](security.md#local-transport-and-desktop-shell).

- **World:** a fresh save or a copy of an [eligible parent](../survival/recovery.md).
  A checkpoint can outlive the recording it came from.
- **Attempt:** one launch, one goal, one recording and one final outcome.
  Storage admission and run ownership are separate from provider sessions.
- **Life:** ordinary Survival can respawn within the attempt. The [life ledger](../../src/agent/lives.ts)
  reconciles client receipts with saved death counts. Each respawn or
  dimension change starts a new visit. Returning through a portal doesn't
  make a delayed order from the last visit valid again.

The host uses wall time for supervision. The player acts on game ticks.
Recording starts before `agent_ready`; video timestamps, plan latency and
simulation ticks need alignment before comparing events.

## Decision loop

```mermaid
flowchart LR
  World[Vanilla world] -->|Client state| Player[Fabric player]
  Player -->|Game inputs| World
  Player -->|Observed state and receipts| Strategy[Optional strategist]
  Strategy -->|Task queue and preferences| Player
  Player -->|Progress and life events| Host[Runner]
  World -->|Saved statistics after shutdown| Host
  Host -->|Outcome| History[History and replay]
```

The two modes share the same local skills. In **Player only**, `TaskRunner`
chooses work with its own progression rules. In **With model**, the
[TypeScript strategist](../../src/strategist/strategist.ts) asks the selected
model for structured tasks. It can request a target, a quantity, an observed
coordinate, or a movement or combat preference. It cannot issue raw input.
The [provider reference](providers.md) covers supported accounts, optional
Jev hints, failures and call accounting.

[StrategistBridge](../../mod/src/client/java/io/gameharness/survival/StrategistBridge.java)
exchanges snapshots and plans through the attempt's private `strategist/`
directory. `state.json` is the latest state, not a stream of every tick.
The host writes one revision to `plan.json` and waits for Java's decision
before publishing another. Java checks the run, life, dimension, visit and
the work visible when the model decided. A late reply can't discard an
order it never saw. Only an accepted revision updates the model's notebook.
`plan_applied` records acceptance. The player can still refuse an unsafe cut
or discover that a task is already complete.

The [plan timeline](../../src/strategist/plan-timeline.ts) joins the model's
public branch labels to actor task IDs. Only the active task, queue or
receipts can put an action on the diagram. A paused order still in the queue
hasn't been cancelled. The desktop and replay read the same timestamped
revisions from `plan-events.jsonl`.

Two orders can share a furnace batch. `OrderLedger` keeps each order's
identity and quota, so four ingots may satisfy one order while another
still needs two. When the model changes plans, the player can recover what
it already put in the furnace. Starting another load needs permission.

The [planning window](../../src/strategist/work-buffer.ts) estimates how
soon the player may need another decision. It uses recent reply times and
checks what the queue can still accomplish. Two orders for the same stock
can both finish on one pickup. During a descent the host can ask for more
work for the landing without changing the controls midair.

The player can hold up to three one-shot permissions in `fieldWork` during
a visit. A nearby deposit can interrupt travel at a safe step. An idle
order can start once the queue empties. For an idle smelt, the player
checks the furnace, inputs and usable fuel in the main inventory and hotbar
before spending the permission. With `if_partial`, the host binds a
bounded alternative to the last search's ID. Only a partial result on that
search can activate it. In the Nether the strategist can ask the player to
retrace a blind probe to the last opening within 48 blocks. A remembered
view records where the player stood and how far they saw, not a walkable
path. Pausing to replace a pick preserves the search.
A replacement plan clears omitted permissions. An append can preserve them.
While waiting, the player can inspect a nearby lead or eat. The Player only
planner stays off throughout a model attempt.

## Client ownership

[AgentClient](../../mod/src/client/java/io/gameharness/survival/AgentClient.java)
updates perception and progress, polls for advice, and gives immediate safety
reflexes priority over foreground work. It applies the resulting input and
publishes telemetry. Frame callbacks steer camera and cursor motion between
ticks. The [client package](../../mod/src/client/java/io/gameharness/survival/)
contains the following starting points:

| Question | Start here |
| --- | --- |
| Why could it see or remember that? | `Perception`, `AgentOpticalSight`, [observation limits](../survival/perception.md) |
| Why did it start, interrupt or repeat a task? | `TaskRunner`, `OrderLedger`, `FieldWork`, `ProgressMonitor`, `RouteRecovery`, `BehaviorTracer` |
| Why that path, landing or crossing? | `Pathfinder`, `RouteExecutor`, `WalkedStairs`, `TerrainPassage`, `LedgeExit`, `SurfaceCourse`, `ChannelSwim`, `BoatCrossing`, `ShoreExit` |
| Why did the camera or movement change? | `Motor`, `CameraMotion`, `ViewStroke`, `FootingGuard`, `SafeDescent`, `SurvivalReflexes` |
| What directed a search or a cut? | `SurfaceSurvey`, `CaveExplorer`, `LavaSurvey`, `WaterSearch`, `MiningFace`, `HeldMining`, `OreRecovery` |
| Why was an item used, kept or dropped? | `GuiHands`, `CraftCapacity`, `CraftGestures`, `InventoryTriage`, `FurnaceBatch`, `FurnacePastime` |
| What happened during danger or recovery? | `CombatPlanner`, `CombatPursuit`, `RetreatCourse`, `FloodResponse`, `FoodRecovery`, `DeathMemory` |
| How did it use a site? | `Camp`, `BedRest`, `PortalSurvey`, `PortalSupply`, `PortalProjects`, `ShoreWaterfall`, `CarriedFrame`, `PortalCaster` |

When checking a movement in `behavior-trace.jsonl`, compare the keys with
the next change in pose. A key records the motor's request for the next
input tick. Position and velocity describe the player at the current tick.
During construction, compare `portal_walk` with `portal_landing` and the
next confirmed placement. A planned path alone cannot show where the
player stood.

## What survives a transition

A replacement plan doesn't erase failed terrain approaches. Respawn resets
local actions but can retain [observations and landmarks](../survival/perception.md#what-survives-respawn).
A clean continuation copies the save, not the live controller, the model's
notebook or the pending queue. [Expedition experience](../../src/strategist/experience.ts)
can carry numerical costs between ordinary runs in the same lane. See
[data boundaries](security.md#data-boundaries) before moving application data.

## Verification and viewing

A client goal claim begins shutdown. The runner checks that the claim
survived on the current life, confirms the server save and calls the
[verifier](../../src/agent/verify.ts). For continuations, the host takes a
baseline before play. Saved statistics are evidence for the host, never input
to the player. A completed recording is also required for a win. The runner
then writes `outcome.json`, records `closed`, and can attempt a separate
[portal checkpoint](../survival/recovery.md#reuse-a-portal-world).

[Electron](../../desktop/main.cjs) owns the window and local backend.
[The backend](../../src/server/index.ts) serves the operator workspace,
[video](../../src/server/video.ts) and [history](../../src/server/history.ts).
The [renderer](../../web/src/main.ts) doesn't control the player's keys or
camera. [Milestone frames](../../web/src/milestones.ts) reflect observed items;
they don't impose a crafting order. The last frame depends on verification.
Provider summaries, observed actions and the final result can disagree.
