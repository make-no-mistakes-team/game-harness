# Survival perception and terrain hypotheses

In ordinary Survival, **observed** means the local Java player recorded a
block or entity. It does not mean a human could see it on screen. The mod
reads Minecraft client state directly, including cells outside the player's
view. It neither relies on pixels alone nor reproduces human perception.

Ordinary play must not use a world seed, server-only knowledge or a search
of loaded chunks for hidden resources. Keep local checks tied to a gameplay
decision. The [ore diagnostic](#diagnostic-exception) is an exception.

## What counts as observed

[`Perception`](../../mod/src/client/java/io/gameharness/survival/Perception.java) combines several inputs:

- **Body and crosshair.** The mod records full block states in a 3×3 column
  around the player's feet, from one block below to two above (36 cells).
  It also records the block under the crosshair and the cell against its hit
  face. The body check needs neither a clear view nor literal contact. Even
  an occluded neighboring ore can enter the ordinary resource index this way.
- **Block rays.** A fan from the player's eyes follows yaw and pitch. It
  samples block outlines and fluids, the cell next to a hit face, and some
  intervening open space. A sparser sweep can reach farther as client view
  distance increases. These rays do not test every screen pixel or apply
  a general minimum brightness. Light helps classify likely cave openings
  and glows; a glow alone does not identify lava or reveal the cave beyond.
- **Player and surroundings.** The controller reads position, movement,
  health, hunger, damage events, inventory and open menus. It can query
  local light, sky exposure, biome and time. For example, `TaskRunner`
  checks the column overhead for a roof without looking up.

When the first ray hits leaves, plain glass or a cell containing fluid,
[`AgentOpticalSight`](../../mod/src/client/java/io/gameharness/survival/AgentOpticalSight.java)
can trace a second ray using baked models and sprite alpha. It supports
glass, panes and leaves, attenuates sight through water and stops at lava.
Leaves stay opaque on Fast graphics. Unsupported models keep their ordinary
outline. Without viewport data from the tick loop, the conservative texture
mask can miss small gaps.

Sight does not grant reach. [`Motor`](../../mod/src/client/java/io/gameharness/survival/Motor.java)
can reuse an off-center face point while it remains reachable and unobstructed.
Mining checks the live crosshair. A leaf in front of a log may need clearing;
seeing ore through glass does not let the pickaxe pass through it.

## Entities and object tracking

The mod filters client entities by range, a broad forward angle and collision
rays rather than texture transparency. Hostiles within five blocks (seven
during combat flow) and incoming projectiles can qualify from behind the
player if a collision ray is clear.

After losing sight of a hostile, the player can estimate its position from
its last position and velocity for up to 90 ticks. It checks the entity ID
for disappearance or death and can forget a visibly empty spot sooner.
Disappearance can increment `mobs_killed`, so that counter alone cannot
prove the player killed a mob.
A short-lived prey sighting can guide a search after a delayed order.
The player must see the animal again before attacking it.

Ore recovery remembers a drop's last sighting and checks for an inventory
gain. Boat handling differs by task: `BoatCrossing` uses crosshair hits and
visible drops, but [`SafeDescent`](../../mod/src/client/java/io/gameharness/survival/SafeDescent.java)
can follow a boat by ID and search nearby client entities for boats and
boat drops without a sight check.

## Combat flow geometry

A visible hostile within 18 blocks, an incoming projectile or a damage event
classified as an attack can renew a 100-tick window. Ambient sounds and fall
damage alone do not open it. Short rays sweep in all directions, including
behind the player, to about four blocks or the first collider or fluid.

The combat planner classifies cells as solid, passable, hazardous, water
or unknown. The cache itself holds full block states. `getObserved` checks
it before ordinary memory, so other callers can read those states too.
Each tick clears the cache. The sweep does not write its hits directly to
the resource indexes.

## Water and lava sounds

The mod listens to Minecraft sound events, not recordings or subtitle text.
It recognizes ambient water, ambient or popping lava and selected mob calls.
It uses event coordinates to check range and compute a coarse horizontal
bearing and distance band. For fluids it saves the listener's position
rather than the source coordinates.

[`WaterSearch`](../../mod/src/client/java/io/gameharness/survival/WaterSearch.java)
can turn toward a cue or favor a known dry passage. The local water cue is
usable for up to 220 ticks within 12 blocks of the listening point.
[`LavaSearch`](../../mod/src/client/java/io/gameharness/survival/LavaSearch.java)
can use a cue for up to 360 ticks within 10 blocks and five vertical blocks
of that point. It can finish a short probe after the sound stops. A bearing
can also bias a staircase or branch.

A cue gives no source height, stillness, pool size or safe route. Silence
doesn't rule out fluid. A bucket still needs a reachable source.

## What counts as inferred

[`Pathfinder`](../../mod/src/client/java/io/gameharness/survival/Pathfinder.java)
can plan a tunnel or staircase as if soil or rock continues into unknown
cells, including beneath a proposed step. A portal survey can likewise
assume rock continues under a covered bank. Neither assumption identifies
an ore or establishes safe footing.

[`RouteExecutor`](../../mod/src/client/java/io/gameharness/survival/RouteExecutor.java)
reads live client blocks before executing the next step, including clearance,
corners and support. A failed check can record the destination's feet, head
and floor cells, or a blocked cut and the cell above it, without a camera
ray. These corrections feed the same memory as sight. Cobwebs block travel;
fences, walls and gates do not count as ordinary supporting steps.

## What survives respawn

Respawn clears the active route, unfinished portal jobs, current entity lists,
hostile estimates, combat geometry and sound cues. The block map, resource
indexes and cached cave sightings survive. `CaveExplorer` resets its search.
`WalkedStairs` keeps a limited set of routes in each dimension. To return to
a waypoint the player can rejoin a staircase, checking each section again.
Camp landmarks, last-seen supplies and death recovery records can also survive.
`lastDeath` and `earlierUnresolvedDeaths` estimate outstanding losses
from matching inventory gains near each site, not item provenance.

Recheck sites after a dimension change. Coordinates from the previous
dimension aren't observations of the new one. The player has to reopen
camp containers to check their contents.

## What the model receives

[`StrategistBridge`](../../mod/src/client/java/io/gameharness/survival/StrategistBridge.java)
writes `strategist/state.json` with position, health, inventory, jobs and local
assessments. The [observation reader](../../src/strategist/observation.ts)
also follows the actor journal through the sequence named in each snapshot.
That gives the model evidence of changes between snapshots. A gap means
unknown coverage. Missing critical records can stop the run.

While there is enough useful work, the model can call `inspect_world` for
one batch of [views](../../src/strategist/observation-schema.ts) and receive
a fresh state before deciding. It can also request recurring observations
or watches with a plan. An accepted watch can prompt a decision during
travel. It never authorizes an attack, move or purchase.

The model receives these observations as text along with the objective,
prior exchanges and updates. The optional [tactical advisor](../../src/strategist/system-one.ts)
gets a subset. Neither receives raw chunks, the block map, video or audio.

`environment.visibleLava` counts remembered cells. For wood, compare
`environment.rememberedLogs` with `logInReach` before assuming the player
can cut a trunk. A distant `logLead` may need a new approach.
`nearbyFluids` distinguishes still and flowing fluids. `environment.audioCues`
reports up to six recent sounds by kind, compass direction, proximity and
age. Ore targets and landmarks can include exact coordinates. `combat.threats`
marks estimates as `occluded`.

Three nearby sightings can belong to one vein. `environment.oreDeposits`
groups exposed blocks and reports how many uses remain on picks suitable
for that material. The player can report a nearby stance or a short walk
across observed dry ground. It must still check the face and the way back.
The count excludes buried extensions and can miss older exposures when
the player no longer remembers the adjacent cells.

A `portal.lavaLead` suggests a viewpoint. The estimates in `portal.casting`
and `portal.frame` name the worksite and supplies still needed as of
`portal.assessedAt`. Landmark lists separate `reserved_obsidian` in a frame
from exposed deposits the player could mine. `travelLeads.waterBanks` pairs
observed sources with places the player has stood. A return trip still
requires safe footing and a clear bucket ray.

`combat.foodCount` counts ready meals, separate from `combat.rawMeat`.
Emergency foods such as rotten flesh don't count as ready meals.
`resourceExpedition` reports terrain, direction, displacement and changes
of biome along the way. It doesn't reveal the biome beyond the player.
Travel leads come from observed blocks. Eye bearings estimate a direction
from visible flight, not a structure lookup. Losing sight of a target is
not proof that an attack killed it.

## Diagnostic exception

`--diagnostic-reveal-ores` scans nearby loaded chunks for coal, iron and
diamond ore coordinates, including buried blocks. These targets can reach
local selection and the model's ore list without revealing intervening
terrain. The [assisted run](diagnostics.md) cannot prove ordinary discovery
or serve as a continuation parent.

## Keep outcomes separate

A planned water clutch is not wet contact. See [behavior and acceptance](behavior.md)
for how to weigh intent, inventory changes, saved statistics and 1× video.
