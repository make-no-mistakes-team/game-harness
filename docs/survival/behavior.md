# Survival behavior and acceptance

## What we're building

The goal is a player that can **beat Minecraft from scratch**. Start in a
fresh, random Normal Survival world with no supplied kit or hidden map. Find
resources, build and use a Nether portal, get what the player needs in the
Nether, locate and activate an End portal, defeat the Dragon and enter the exit portal.
The route is the player's decision. Mining diamonds, for example, isn't a
prerequisite for casting a Nether portal.

The same player should handle a gameplay request written in plain language.
“Gather enough iron for two picks” and “Find a dungeon” need different plans,
but both rely on exploration, tool use and evidence of completion. The aim
is a high chance of success across unfamiliar worlds without writing a new
walkthrough for each request. Designing attractive houses or engineering
redstone systems is outside that reliability target.

The [six milestones](play.md#start-from-a-terminal) test parts of Survival.
Model play also accepts a custom objective or a full-game attempt. Only the
latter has a Dragon and exit check. Selecting it doesn't mean the player has
beaten the game. See [recorded outcomes](../evidence/survival.md).

## Who decides what

The selected model decides priorities, budgets, routes
and when to change plans. It might choose a cave over a surface expedition,
reserve wood for a replacement pick, or abandon an unsafe lava bank. It
names the stages and branches of the plan and issues a short queue of
actions. It can update tactics without replacing work. Only the available
actions are fixed, not the route or the names of the subgoals.
We want those skills to work across models. The [available provider](../reference/providers.md)
limits which models can currently play.

The Java player owns perception and execution every tick. It can finish a
swing, settle a paid furnace batch, flee, eat or pursue a nearby lead while
inference is pending. A safe handoff should release obsolete work promptly.
A detour must serve the requested destination. A failed approach to a river
is a reason to try another crossing, not proof the entire region is exhausted.

New ordinary runs require a strategist. An explicit [diagnostic order](diagnostics.md)
can exercise a physical skill in isolation. [Architecture](../reference/architecture.md)
describes which decisions may run while the model thinks.

## What must be visible in play

Judge a sequence at normal speed, including the transition into and out of
the action. User-observed defects stand even when a test passes.

- Aim at reachable points with natural changes of speed and effort. A swing
  may start as soon as the crosshair hits the intended block safely. Avoid
  fixed tempo, snapping to centers, repeated camera resets and hotbar flicker.
  Keep the next placement in view across consecutive bridge or pillar steps.
- Move continuously when the route is clear. Leave a canopy or ledge for a
  witnessed landing instead of oscillating between approach and descent.
  Don't call the model for every step.
- Finish useful adjacent cuts and collect the drops. Don't spin between
  unrelated faces or cut stone to stay busy. Load a funded furnace batch
  before mining extra ore. Check where a drop will land before cutting its support.
- Respond to danger without waiting for a model reply. Stop ordinary chores
  when the player needs cover, food, healing or breathable air.
- Let genuine waits be quiet. A playful glance, crouch or change of view
  is fine when safe. It doesn't count as progress. Aim for at most three
  seconds on average without useful work. Inspect longer interruptions
  individually, including delays at spawn, after a death or after a crossing.

## Local execution contract

The following describes controller behavior to exercise in real play.
Failures worth testing include a delayed reply, lost sight of a target,
missing materials, a changed landing and death during a task.

### Movement, camera, and descent

Plan from observed or previously walked ground. The player can clear
headroom, cut steps, bridge to a visible landing or climb with blocks.
Move disposable material into the hotbar before planning placements. Prefer
an easy step down to a bridge and avoid open lava. On a narrow crossing,
suppress sprinting and protect the edge. Recheck support as the route changes.
Face along a staircase while correcting foot placement. Strafe or back
away without turning a full circle. Sprint only on a sustained, clear
approach. If a waypoint repeatedly leads back to the same few steps,
try another approach and report the remaining gap if it fails.

The strategist can start an expedition for any purpose, choose a bearing,
and set or revise a distance or leave it open. Count displacement, not
laps. A cave expedition follows passages or cuts short connecting tunnels
unless the strategist asks to return to the surface. Reaching a distance
doesn't establish a discovery. Use navigation to return to a landmark.

Sky at the bottom of a ravine doesn't mean the player has reached the rim.
For water, look for a breathable crossing and a bank with room to walk on.
A boat trip includes boarding, rowing and reaching land. Keep steering
through the first steps ashore rather than immediately returning to the water.

At a high drop the player can use a water clutch, a waterfall, a boat, cliff
stairs or placed blocks. Refuse an unseen or hazardous landing. A waterfall
ride keeps control through the descent and checks that the bucket reclaimed
the source. In a flooded tunnel, seal the inlet or swim to a nearby observed
air pocket. If a ceiling blocks ascent, try another observed passage or
cut a safe opening. Recover air before returning to the route and avoid
the failed dive. Fire, suffocation and critically low air take priority.

### Mining, caves, crafting, and inventory

An ore coordinate identifies a deposit, not permission to dig an unrelated
shaft. Ordinary local pursuit is limited to 64 blocks. For elevated ore,
find or build a stance within pickup range. Avoid submerged or flood-exposing
cuts. Prefer a dry stance for obsidian. A shallow flow needs firm footing,
air, a witnessed exit and protection for the drop. Check inventory gains
before counting a broken block as collected.

A fresh cave search needs a chance to investigate the requested area.
Old stairwell openings shouldn't pull an explicit excavation back uphill.
Lava sounds guide short probes; flowing lava calls for a safe view of the
upper bank. Neither identifies a usable pool. A bucket needs an actual
source and a clear use ray. Recheck nearby sources before walking back to an
old waypoint. Use `clear_block` to open a specific cell in reach. A
`gather_block` stock target can already be met while that cell is still solid.

Use the vanilla inventory or crafting table. A right drag can distribute
ingredients across adjacent cells. A backpack exchange can leave the remainder
in the next ingredient's slot. Reserve room for intermediate products, the
result and the cursor stack. Clear excess rubble before it crowds out useful
stock. In a confined stair the player can cut a side pocket for discards.
Repeating a failed transfer without freeing space isn't recovery.
Hold a placement target long enough to aim. Reissuing a recipe doesn't
reset a failed stance. Combine compatible tool orders and keep a nearby
table available briefly while working rather than waiting for advice.

In a dark tunnel, spare logs can supply charcoal for torches. Leave wood
for tools and the return. Compatible orders can share a furnace and heat.
Check that cooking has started. On return, inspect
the contents rather than assuming a timer proves completion. During a real
wait, stationary gestures require stable footing. Sidesteps also require
level space and full hunger. Restore first-person control before collection
or danger response.

### Sleep and camp

`sleep:portable` retrieves a temporary bed after dawn, losing that spawn.
`sleep:anchor` leaves the bed for respawn. Portable sleep should leave
an existing camp bed in place.

`camp:establish` sets up a sheltered supply cache. `camp:smelt` can leave a
batch cooking during nearby work. `camp:return` checks the furnace and
`camp:resupply` can reclaim cached items. `camp:pack` retrieves contents and
removes the player's equipment, including the bed last. Travel can unload
the furnace. Camp landmarks are remembered within the run.

### Combat, shelter, and food

Distinguish a fall or burn from an attack. Extinguish fire when safe.
A healthy player can rush a lone skeleton over clear ground. An archer above
reach calls for a step up, flank, cover or retreat. Blocking a shot doesn't
close the distance. A trident thrower can remain dangerous between volleys
even after losing sight of it. A distant bystander shouldn't prolong a
retreat. Don't return to the same cut while the threat still guards it.
Abandon exposed shelter work if an intruder can get in.

Hunt, fish, forage, cook and eat before a shortage becomes an emergency.
Count raw supplies before hunting again. If cooking is blocked at the
sprint threshold, eat safe raw meat before risking food that causes Hunger.
Turn away from interactive blocks to eat. Weigh the cost of leaving a deep
mine against food already carried. Reuse known stairs where possible. If no
pick or replacement materials remain, digging out by hand can take minutes.

## Memory and evidence

The model sees tool wear, recent events and a materials estimate for a new
staircase. Ordinary model runs keep numerical costs of tool loss and return
trips [separately for each lane](../reference/security.md#model-requests-and-memory).
These estimates inform decisions. They don't train the model or impose a fixed
wood quota. A new world gets no coordinates or model notes from another world.

A death starts a new life, not necessarily a new attempt. Compare the value
of recovery with distance, danger and estimated item lifetime. A few
pickups don't settle a scattered kit. Check what's missing and whether
another search is safe. A new plan must match the current life and dimension.
A continuation copies an eligible save into a new attempt; it isn't a fresh start.

### Portal construction

`cast_portal:shore` can cool two base blocks at a bank and pour the other
eight, or carry lava to a dry mold for ten pours. Check the return path
before filling the bucket. Keep the waterfall behind the frame to protect
the pool. Confirm each exchange in the inventory and at the target.

The model can switch to `cast_portal:frame`. A new frame takes ten carried
obsidian blocks. For a partial cast, recheck the same frame and place only
the missing blocks. Both methods include ignition and entry.

## Evidence boundary

Check the [goal criteria](play.md#start-from-a-terminal) and the final outcome.
After a clean save, `resourcePickups` compares blocks mined with items picked
up. Other loot, enchantments and repeat pickups can change the totals. Counts
can't identify individual drops. Separate [prepared trials](diagnostics.md)
from ordinary attempts, and use [1× review](../development/model-runs.md#manual-review)
to judge how the player moved.
