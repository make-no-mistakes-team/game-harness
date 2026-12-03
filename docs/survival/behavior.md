# Survival behavior and acceptance

The acceptance target is **diamonds and Nether entry in the same fresh Normal
Survival campaign**, with purposeful local play independent of model latency.
User-reported defects — slow camera movement, multi-second stalls, and erratic
target switching — are ground truth, never overridden by passing unit tests or
prepared fixtures. No retained run establishes this combined target yet.

The local Java mod owns movement, mining, crafting, combat, descent, cave
exploration, inventory management, and portal casting. A configured model
advises asynchronously on macro goals; ordinary play continues when advice is
delayed, absent, or exhausted.

## What must be visible in play

- Smooth turns with natural variation in speed and effort, not one identical
  camera trajectory for every gesture.
- Off-center reachable aim points. Mining may start before the camera fully
  settles when the live crosshair already hits the intended block safely.
- Continuous travel across visible or walked treads on arbitrary bearings,
  without stopping, re-zeroing aim, or calling a model at every waypoint.
- Stable target commitment rather than oscillating left and right across
  nearby blocks.
- Decisive canopy and ledge exits: leave elevated foliage for a witnessed dry
  landing (even with modest survivable fall damage) rather than wandering a
  treetop indefinitely.
- Excavation and descent under explicit local terrain hypotheses, updating
  immediately from real falls, lava exposure, collisions, or damage.
- Reflexive threat response that preempts chores: shield, fight, retreat, or
  seal an emergency shelter without waiting on a model reply.
- Food seeking, cooking, eating, and healing before resuming deep mining at low
  health.
- Useful local work while advice is pending or furnaces smelt. Legitimate waits
  need no fake fidgeting.

Judge full recordings at **1× speed** alongside movement, contact, look, pause,
and provider receipts.

## Local v2 execution contract

The local rules are implemented by the v2 mod in
[`mod/src/client/java/io/gameharness/survival/`](../../mod/src/client/java/io/gameharness/survival/)
and the [asynchronous strategist](../../src/strategist/strategist.ts).
See [perception](perception.md) for observation and hypothesis limits;
implemented behavior does not establish campaign completion.

### Movement, camera, and descent

`Pathfinder` and `RouteExecutor` plan 3D routes over witnessed or previously
walked treads and clear headroom before lower cuts. Tool-required rock normally
requires a pickaxe; a trapped underground player without one can attempt a
costly bare-handed escape. Placement plans count usable hotbar scaffolds only.
They step down onto safe one- or two-block dry drops instead of bridging,
penalize deep unsupported bridges, and reject bridges over observed open lava.
Bridge and lava-ledge approaches suppress sprinting and use sneak protection.

Surface exploration favors unvisited dry ground and downhill exits from high
peaks. Pit and riverbank escape routes survive task handoffs, then allow time
to walk inland before another climb. Route, target, and descent watchdogs bound
stalled retries; repeated invalidations give way to a different approach.
`Motor` keeps bounded camera acceleration, gimbal-safe vertical aiming, and
lagged off-center entity tracking with a deadzone rather than constant centering.

`SafeDescent` handles high drops, cliffs, and steep cave ledges through
multiple methods: water-bucket clutch or pour-and-descend, boat drops, carved
cliff stairs, and placed edge blocks, while refusing lava and unseen floors.
Submerged cliff-stair carving aborts. Water escape favors walkable banks;
underground drowning escape searches observed 3D air/water passages, then can
carve a dry overhead breathing pocket without jumping during the break.
Flooded mining detours rise and move laterally rather than immediately
descending into the same aquifer.

### Mining, caves, crafting, and inventory

`CaveExplorer` tracks observed caves, ravines, and descending frontiers without
hidden chunk reads, retiring exhausted shallow pockets, breaking into deep
levels, and auto-crafting torches when lighting dark tunnels. Ordinary observed
ore pursuit is limited to 64 blocks. Immediate ore mining skips submerged or
known flood-exposing cuts and retires stalled targets.

`TaskRunner`, `GuiHands`, and `AgentGuiPointer` run timber harvesting, stone
and ore mining, tool crafting (wooden, stone, iron, and diamond picks plus
shovels and axes), and smelting with organic cursor pacing. Harvesting favors
the current reachable trunk and nearby stone columns. Craft admission accounts
for stick batches and a missing table; failed local crafts receive a cooldown.
Multi-execution crafts clamp batches to one matching ingredient stack.
Broken picks can trigger a replacement stone pick and resume the interrupted
task when materials permit. Surface-seeking chores allow bounded extra climb
time while making upward progress.

Without coal or charcoal, smelting converts logs to fuel planks as needed.
Longer smelts overlap nearby chores while tying paid batches to their walked
route and actual pickup. Temporary workstation recovery also pursues the
dropped table or furnace; stray workstation screens close outside GUI work.

`InventoryTriage` discards low-value clutter while preserving tools, fuel,
food, torches, buckets, and ore during long caving runs.

### Combat, shelter, and food

`CombatPlanner` and `SurvivalReflexes` preempt ordinary tasks on hostile
sighting, actual damage, creeper fuse, suffocation, or embedded feet. Responses
include shielding, creeper kiting or emergency block placement, dry retreat,
and building or burrowing into a sealed shelter when cornered. Shelters require
a present threat or a chance to heal; exits favor soft walls away from threats.
Visible intruders interrupt shelter building, and trapped players fight
reachable non-swelling hostiles when fleeing or sheltering is blocked.
Unreachable melee targets are temporarily ignored after prolonged lack of
contact, but closing distance or renewed damage restores the threat.

Hurt or hungry players suspend mining to eat carried safe food, hunt or forage
visible sources, cook raw meat, and recover health before returning underground.
Cookable raw meat is preserved except during starvation, or at critical health
when cooking is unavailable. Eating turns away from interactive
blocks so a held use action does not repeatedly open a workstation.

### Model advice and task continuity

A replacement plan whose first task matches the active kind, target, and
position keeps that task without also queuing a duplicate. GUI work, loaded
smelts, active descent, and portal casting protect their current execution.
Each failed receipt supplies urgency only once; sustained combat advice is
rate-limited separately from a new threat onset. Local reflexes keep running.

### Shore-cast Nether portal

`PortalCaster` builds and lights a ten-obsidian Nether portal directly beside a
surface or deep (`y = -54`) cave lava pool using a water bucket and cobblestone
supports — clearing raised rims and avoiding lava flooding — then enters the
ignited portal. Local preparation retains spare wood, crafts torches when coal
is available, and adds a spare stone pick when feasible; model advice also
calls for an early sword, food, and a shield when iron permits. With a casting
kit ready, lava search skips opportunistic ore detours and surveys unvisited
rim viewpoints for a shore site.

## Evidence boundary

The player relies on optical sight, [combat-flow geometry](perception.md#combat-flow-geometry),
and local hypotheses; world seeds and server cheats are excluded. Goal
verification reads saved vanilla statistics after clean server closure:

- `diamond`: live inventory plus newly mined diamond ore and diamond pickup.
- `diamond_pickaxe`: crafted and carried pickaxe backed by diamond provenance
  (fresh or valid continuation chain).
- `nether_portal`: constructed, lit, and entered portal, not ten obsidian or a
  found ruined portal.

Clean continuations are not fresh-world wins. See [diagnostics](diagnostics.md)
and [Survival evidence](../evidence/survival.md) for prepared tests and outcomes.
