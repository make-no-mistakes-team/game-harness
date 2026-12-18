# Survival evidence

The player has crafted a diamond pickaxe and entered the Nether in
**separate fresh Normal Survival worlds**. These results don't establish
both in one campaign, reliable performance across seeds, or a full game
through the Ender Dragon. A server-verified result also says nothing about
how natural the player looked. See the [product contract](../survival/behavior.md)
and [review criteria](../development/model-runs.md#manual-review).

## Portal trial with a continuation, 18 December 2026

The player died three times and placed **zero frame blocks** in 90 minutes.
By minute 14 it had a shield, a water bucket and flint and steel. It later
crafted a diamond pickaxe but never recorded more than three nearby lava
sources at once. The player kept cutting a passage as lava spread overhead.
The escape reflex kicked in at first damage, two seconds before death.
After two more deaths, it spent the last seven minutes on a spruce canopy.

The fresh Normal world and its continuation used the same build, model
strategy and Jev, without ore reveal or a supplied kit. The clock included
provider waits and excluded the gap between sessions. Both saves closed
cleanly. Across the two sessions, 274 strategy requests produced 232 plans.
Java acknowledged 225. The trial ended without ignition or Nether entry.

## Interrupted portal trials, 12 December 2026

Three fresh Normal worlds used model strategy with Jev enabled and no ore
reveal. Each had an external 90-minute window from player readiness, with
no request cap. **All three were stopped early by the operator.** Each
saved cleanly with zero frame blocks reported at closure and no verified
entry. None reached its deadline.

| Trial in start order | Ready to stop request accepted | Macro requests / published / applied | Deaths | Iron mined / raw iron picked up |
| --- | ---: | ---: | ---: | ---: |
| First | 49 min 51 s | 82 / 80 / 76 | 1 | 15 / 10 |
| Second | 12 min 29 s | 24 / 24 / 24 | 0 | 11 / 3 |
| Third | 79 min 57 s | 122 / 114 / 107 | 1 | 40 / 40 |

These are elapsed times rounded to the nearest second, excluding startup
and shutdown. The builds and worlds differed. The third trial's saved
totals match even though some task reports preceded the final pickup.
Matching totals alone don't identify individual drops.

In the third trial the player assembled a casting kit but kept returning
to the same bank. Short cave searches, repeated inventory failures and
the cost of escaping without a pickaxe also consumed time. A Drowned
killed the player before construction. The recovery task timed out before
reaching the equipment. Subsequent controller changes have offline
regression coverage; these attempts predate those changes. They cannot
show that the new build resolves the failures.

## Verified goals and later failures

These earlier trials also used local execution with model advice.
Unlike the table above, durations include startup and shutdown. Allocations
are wall seconds / model requests. Dates are in 2026.

| Attempt | Allocation and consumption | Verified outcome and limit |
| --- | --- | --- |
| Fresh diamond-pickaxe campaign, 26 November | 2,100 s / 60 requests; **1,709.978 s**, 21 requests and 21 applied plans | Three diamond ore mined; one diamond pickaxe crafted and carried. One death and respawn; goal reached on the second life. Fresh-world proof, not deathless proof. |
| Separate fresh Nether campaign, 1 December | 2,100 s / 40 requests; **726.953 s**, 9 requests and 6 applied plans, 3 provider errors | Bucket casting, new ignition, and first Nether entry corroborated by vanilla verification. No deaths. Does not establish diamonds in that world. |
| Ore-assisted diamond diagnostic, 26 November | 1,800 s / 60 requests; **923.545 s**, 11 requests and 8 applied plans, 3 provider errors | Diamond pickaxe verified with loaded ore-coordinate assistance; no ordinary campaign credit. |
| Fresh Nether attempt, 2 December | 3,600 s / 60 requests; **3,605.610 s**, 22 requests and 20 applied plans, 2 provider errors | Wall limit with one death/respawn, no frame blocks or ignition, and player still in the Overworld. Goal unverified. |

Both ordinary wins closed with all dimensions saved and no shutdown escalation.
The [Jev analysis](jev.md) covers a slower verified entry after repeated
deaths and a later attempt that obtained diamonds but never completed the
portal. Neither the presence of tactical advice nor agreement with a plan
establishes that the advice helped.

## Recovery checkpoint, 24 November 2026

The initial recovery attempt stopped after **217.180 seconds** with full
health, no inventory or broken rock, and **zero model requests**. The user
observed canopy refusal and repeated quarter-turn motion. Source inspection
traced this to cardinal route edges driving camera heading — a local-player
defect, not a test of model reasoning.

Later continuation footage showed nonfatal descents costing one and two health
points. All three fatal encounters in that attempt were explicitly attributed
to zombies.

The ordinary path then collected wood and crafted a wooden pickaxe about
**16 seconds after player readiness**, followed by a wooden shovel. The client
crashed at the first-stone transition while the world and tools survived. After
that crash fix, another continuation dug **36 dirt and no cobblestone**,
repeatedly descending three blocks and climbing back up.

The user reviewed a **33.2-second, 1× excerpt** of the wood/tools attempt:
movement was broadly acceptable, but **00:18–00:30** still showed standing with
slow, interrupted cursor motion. That interval remains rejected.

A temporary, explicitly assisted ore-coordinate sequence reached three raw
iron, smelted three ingots, and crafted an iron pickaxe through ordinary
actions. A continuation escaped a flooded mine after restart and descended to
`y = 39`, later lost its paid-charcoal worksite during stall recovery, and
stopped without diamonds. A subsequent eight-block fall killed the 0.4-health
player; the next life died in surface combat without recovering gear. Ore
assistance precludes any unassisted campaign claim.

Prepared 16-block bucket trials verified pre-landing water placement, undamaged
landing, and safe source reclaim: drop trial (placement tick 130, wet contact
132, reclaim 142, settled footing 155, min health 20) and run-up trial (takeoff
tick 124, wet contact 153, settled 166, min health 20, 1 jump, 82 cm sprint).
A prepared berry trial verified harvesting, pickup, eating, and natural healing
(two berries eaten, health 4 → ~5.8, hunger 19, zero deaths, clean shutdown).
None of these prepared trials establishes ordinary campaign competence or 1×
motion approval.

## Progression cohorts

| Historical cohort | Verified / intermediate evidence | Unresolved outcome |
| --- | --- | --- |
| Fresh diamond attempt, 23 November (local + model advice) | Logs → planks/sticks → wooden pick/table → stone pick at **214.433 s**; later coal, four torches, descending mine. Three requests settled, one advice applied. | ~18 min; health **5.19/20**, hunger 17, blocked food route, **no diamond**, goal unverified. |
| Separate Nether continuation, 23 November (local + model advice) | One death/respawn; two logs acquired late. One request, no applied advice. | Two logs, **zero frame blocks**, unignited, Overworld; no Nether entry. |
| Ordinary diamond continuation, 22 November | Final **four raw iron**, two stone picks, nine torches, ten coal. | Ceiling/step clearance stall; health 15, hunger 16; no smelted iron or diamond. |
| Older Nether-labelled continuation, 21 November | Iron pick and deepslate prospecting. | Last break held for ore prevented cover cut; no verified reversible passage or goal. |
| Historical pilot, 19 November | Iron pick, one ingot, one raw iron, seven torches. | Interrupted without stable dry recovery footing; no diamond. |

Narrow early-tool timings — fresh stone pick **166.518 s**, continuation stone
pick **93.102 s**, wooden-pick continuation **45.985 s** — do not prove
fresh-world diamond or Nether competence.

## Pacing evidence

| Cohort | Gameplay observed | Witnessed useful work | Longest no-useful-work interval | Provider pending |
| --- | ---: | ---: | ---: | ---: |
| Fresh 23 November diamond | 1,043.484 s | 174.961 s | **303.542 s** | 11.587 s total, 2.989 s overlap |
| Separate 23 November Nether | 544.634 s | 27.846 s | **167.654 s** | 3.368 s, no useful overlap |
| 22 November diamond continuation | 1,205.377 s | 238.773 s | **104.962 s** | Not extracted |

These classifications count unsupported aim/input as non-useful and do not
support continuous purposeful play; provider latency alone does not explain
the multi-minute gaps.

User-reported camera and pacing defects remain ground truth: forest cadence
failed with **1.84/1.89 s** stillness and **~3.15 s** onset spacing; an earlier
pick run had **7.54 s** opening and **9.01/8.16 s** gaps; portal-motion review
rejected identical gesture tempo, endpoint snaps, re-zeroing, random shake, and
fabricated overshoot.

The documented approved clip was narrow: **one unblinded 34-second, 1× wood/pick
continuation** with a **2.44 s** longest no-useful-work gap. It did not
establish cave, combat, or fresh-world generalization.

## Review and acceptance

The rejected motion examples remain open until representative footage shows
otherwise. Judge new work against the [play criteria](../survival/behavior.md#what-must-be-visible-in-play),
not a threshold inferred from these old measurements.
