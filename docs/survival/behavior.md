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
- Useful nearby work or a quiet wait while a furnace burns. A glance, a
  crouch or a change of view during a safe wait never counts as progress.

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

Sky at the bottom of a ravine does not make it an exit. The player can cut
steps, bridge to a visible landing, or swim to a bank with room to walk.
Detours must advance the requested journey. Returning to the same landing
doesn't count, even after a waypoint change. Boat travel requires a reachable
launch, boarding, rowing and a safe landing, not just placing a boat.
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

The player searches observed cave openings and retires failed approaches.
An exhausted pocket does not rule out a new depth. Lava sounds guide short
probes, not exact coordinates. A flow calls for a safe view of its upper
edge, not a plunge or a cut through the ceiling. `dig_down` keeps the
staircase heading past stale openings. Return trips can reuse known steps.

Ordinary ore pursuit is limited to 64 blocks. A coordinate names a witnessed
deposit, not permission to mine an unrelated shaft. Mining favors adjacent
blocks and skips submerged or flood-exposing cuts. Obsidian requires dry
footing. The player can craft a replacement pick and resume a cut.

The player crafts through the vanilla inventory or table, checks the grid and
reserves room for the result, intermediate products and cursor returns. A
right drag distributes ingredients across adjacent cells. A backpack exchange
can leave the remainder in the next ingredient’s slot.

For ore above a ledge, the player looks for footing within pickup range
and can build an approach. A confirmed cut starts a search for the drop.
Only a matching inventory gain counts as collection.

The player can make a furnace from gathered stone. Confirmed cooking starts
the wait. Consecutive jobs can share the furnace and remaining heat. After
an interruption the player checks the furnace rather than trusting a timer.

The strategist may suggest a `waitStyle`. Quiet waits and stationary gestures
are possible on a secure tread. Sidesteps require level space and full hunger.
Gestures never jump, sprint or use items. First-person control returns before
danger response or collection.

The player clears surplus rubble before it crowds out supplies. A cramped
stair may need a side pocket for discards. Automatic crafting waits for room
instead of repeating a failed transfer. Gear and requested stock are protected.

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

`CombatPlanner` and `SurvivalReflexes` distinguish an attack from a fall,
contact damage or a burn. The player tries to extinguish lingering fire
after leaving lava. Only a plausible attack prompts a look behind.
Against a lone skeleton, a healthy player can rush over clear ground.
An archer above melee reach calls for a step up, a flank, cover or retreat.
Losing sight of a trident thrower does not end a retreat between volleys.

The player aims emergency water at solid ground and reclaims it when safe.
Shelters require a present threat or a chance to heal;
exits favor soft walls away from threats. Visible intruders interrupt shelter
building, and trapped players fight reachable non-swelling hostiles when
fleeing or sheltering is blocked. Unreachable melee targets are temporarily
ignored after prolonged lack of contact, but closing distance or renewed
damage restores the threat.

An injured player without enough food to heal can interrupt ordinary work
to hunt, fish, gather ripe crops or berries, or cook a meal.
Cookable raw meat is preserved except during starvation, or at critical health
when cooking is unavailable. Eating turns away from interactive
blocks so a held use action does not repeatedly open a workstation.

### Model advice, memory, and task continuity

In model mode the strategist chooses the route and supplies. Local reflexes
and equipment management continue during inference. Optional
[Jev hints](../reference/providers.md#optional-system-1-tactical-layer)
neither schedule plans nor override local actions.

The strategist sees tool wear, recent events and a materials estimate for a
new staircase. Ordinary runs retain numerical costs of tool loss and return
trips separately for each lane. No locations or model notes cross worlds.
Diagnostic runs do not contribute. The estimate is advice, not a quota.

New plans skip work completed during inference and take over after committed
actions. Plans from another life or dimension are rejected. A waypoint change
doesn't reset physical progress. Death recovery tracks elapsed item lifetime
and progress toward the site, even when a trip starts empty-handed.

### Portal construction

The strategist chooses the route. `cast_portal:shore` can prepare a bank
at a witnessed pool or carry lava from separate sources to a dry mold.
The compact shore method forms two cells passively and pours eight. The
dry mold requires ten pours. A site must have safe footing, enough support
material and reachable sources. A failed approach can rule out a site.

`cast_portal:frame` uses ten carried obsidian blocks and flint and steel.
It needs a suitable building site but no lava pool. Both routes require
ignition and entry. The strategist decides whether and how far to scout
overland. It can revise a distance or heading, leave the distance open,
or switch to a cave without crossing a minimum distance. The survey
reports dry displacement separately from distance walked, time without
gains and recent visits to new terrain. A trip back to the same bank is
not progress, even when it takes a long route.

## Evidence boundary

The player relies on optical sight and local terrain hypotheses.
After a clean save, `resourcePickups` compares blocks mined with items
picked up during the attempt. These counts cannot identify individual
drops: other loot, enchantments and repeat pickups can change the totals.
Goal verification uses saved vanilla statistics:

- `diamond`: live inventory plus newly mined diamond ore and diamond pickup.
- `diamond_pickaxe`: crafted and carried pickaxe backed by diamond provenance
  (fresh or valid continuation chain).
- `nether_portal`: constructed, lit, and entered portal, not ten obsidian or a
  found ruined portal.

Clean continuations are not fresh-world wins. See [diagnostics](diagnostics.md)
and [Survival evidence](../evidence/survival.md) for prepared tests and outcomes.
