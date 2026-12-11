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
`Motor` keeps bounded camera acceleration, gimbal-safe vertical aiming,
humanized discrete flick-and-hold entity aiming, and calm directional shield
gaze rather than tick-by-tick entity or arrow lock.

`SafeDescent` handles high drops, cliffs, and steep cave ledges through
multiple methods: water-bucket clutch or pour-and-descend, boat drops, carved
cliff stairs, and placed edge blocks, while refusing lava and unseen floors.
A waterfall descent aims the empty bucket at the poured source and checks
inventory for its return. Combat yields during the committed ride. Lava,
suffocation and critical air still take priority. After a fresh cut floods a
confined passage, the player tries to plug the inlet and redirects excavation.
A short observed swim to breathable air can take priority over sealing.

### Mining, caves, crafting, and inventory

`CaveExplorer` tracks observed caves, ravines, and descending frontiers without
hidden chunk reads, retiring exhausted shallow pockets, breaking into deep
levels, and auto-crafting torches when lighting dark tunnels. Ordinary observed
ore pursuit is limited to 64 blocks. Immediate ore mining skips submerged or
known flood-exposing cuts and retires stalled targets.

`TaskRunner`, `VanillaRecipeCatalog`, `GuiHands`, and `AgentGuiPointer` run
timber harvesting, stone and ore mining, dynamic vanilla 1.21.4 crafting and
smelting, and container interactions with organic cursor pacing. Harvesting
follows confirmed cuts across task changes. The player finishes reachable
connected ore and groups adjacent stone cuts before chasing drops. `dig_down`
carves a direct staircase. Craft admission accounts for stick batches and a missing
table; failed local crafts receive a cooldown. Multi-execution crafts clamp
batches to one matching ingredient stack. Broken picks can trigger a
replacement stone pick in model-free play and resume when materials permit.
Surface-seeking chores allow bounded extra climb time while making upward
progress.

Without coal or charcoal, smelting converts logs to fuel planks as needed.
Longer smelts overlap nearby chores while tying paid batches to their walked
route and actual pickup. Temporary workstation recovery also pursues the
dropped table or furnace; stray workstation screens close outside GUI work.

`InventoryTriage` preserves gear and supplies. The player equips better armor
when safe. The strategist sees worn pieces and an iron budget for upgrades.

### Sleep and camp

In the Overworld, use `sleep:portable` to recover a bed after dawn or
`sleep:anchor` to leave it for respawn. A temporary bed replaces an existing
spawn, so the player won't use one while keeping a camp bed.

`camp:establish` places a carried chest and stores spare supplies. Nearby
respawns try the cache first. `camp:smelt` leaves iron cooking while the
player explores. Return with `camp:return` to check the output or
`camp:resupply` to take supplies. Travel can unload the furnace, so elapsed
time alone never proves a batch finished. `camp:pack` empties containers
before dismantling them and removes the bed last. Camp memory lasts for the run.

### Combat, shelter, and food

`CombatPlanner` and `SurvivalReflexes` preempt ordinary tasks on hostile
sighting, actual damage, creeper fuse, lava/fire exposure, suffocation, or
embedded feet. Responses include backpack auto-equipping for shield and melee
weapons, shielding, active crowd kiting, creeper kiting or emergency block
placement, mid-combat eating (`RETREAT_EAT`), dry retreat, and fast burrow,
opposite-side exit, or `TUNNEL_ESCAPE` emergency shelters when cornered.
`handleLavaEscape` aims at an adjacent solid rim and immediately reclaims
poured water once safe. Shelters require a present threat or a chance to heal;
exits favor soft walls away from threats. Visible intruders interrupt shelter
building, and trapped players fight reachable non-swelling hostiles when
fleeing or sheltering is blocked. Unreachable melee targets are temporarily
ignored after prolonged lack of contact, but closing distance or renewed
damage restores the threat.

Hurt or hungry players suspend mining to eat carried safe food, hunt or forage
visible sources, cook raw meat, and recover health before returning underground.
Cookable raw meat is preserved except during starvation, or at critical health
when cooking is unavailable. Eating turns away from interactive
blocks so a held use action does not repeatedly open a workstation.

### Model advice, memory, and task continuity

`src/strategist/strategist.ts` uses a goal-agnostic `SYSTEM_PROMPT` with no
hardcoded goal step sequences or fixed material counts. In `--strategy model`
mode, Java `TaskRunner` does not inject hardcoded goal-specific fallback
recipes. Local reflexes, equipment and resupply continue while advice is
pending. Plans from another life or dimension are rejected. Optional
[Jev hints](../reference/providers.md#optional-system-1-tactical-layer)
neither schedule plans nor override local actions.

`ProgressMonitor` emits `stallAlert` and multi-minute `macroLoopAlert`
diagnostics with trajectory, and `DeathMemory` preserves high-value
unrecovered death records across empty corpse-run deaths. A replacement plan
whose first task matches the active kind, target, and position keeps that task
without also queuing a duplicate. GUI work, loaded smelts, active descent, and
portal casting protect their current execution. Each failed receipt supplies
urgency only once; sustained combat advice is rate-limited separately from a
new threat onset.

### Shore-cast Nether portal

`PortalCaster` builds and lights a ten-obsidian Nether portal directly beside a
surface or deep (`y = -54`) cave lava pool with water and nonflammable
supports, including curved pools and low ceilings. It keeps the compact
`<= 10`-support path for `diagnose:pool`. The lava survey aims for 350 blocks
of net overland progress before falling back to caves. Circling doesn't count.
The player can investigate an observed pool sooner or switch after repeated
blocked bearings at a physical barrier.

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
