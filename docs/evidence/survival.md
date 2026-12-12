# Ordinary Survival evidence and unresolved feedback

Retained declarations, outcomes, and clean server-drain receipts establish a
fresh-world diamond pickaxe on **26 November 2026** and shore-cast Nether entry
on **1 December 2026**, in separate Normal Survival worlds. No retained run
establishes both in one fresh campaign. These goal receipts do not establish
1× motion approval or reliable performance across worlds. Exact model
identities and complete attempt accounting stay in private evidence.

## Verified goals and later failures

These attempts used local execution with asynchronous model advice. Durations
include startup and shutdown; allocations are wall seconds / model requests.

| Attempt | Allocation and consumption | Verified outcome and limit |
| --- | --- | --- |
| Fresh diamond-pickaxe campaign, 26 November | 2,100 s / 60 requests; **1,709.978 s**, 21 requests and 21 applied plans | Three diamond ore mined; one diamond pickaxe crafted and carried. One death and respawn; goal reached on the second life. Fresh-world proof, not deathless proof. |
| Separate fresh Nether campaign, 1 December | 2,100 s / 40 requests; **726.953 s**, 9 requests and 6 applied plans, 3 provider errors | Bucket casting, new ignition, and first Nether entry corroborated by vanilla verification. No deaths. Does not establish diamonds in that world. |
| Ore-assisted diamond diagnostic, 26 November | 1,800 s / 60 requests; **923.545 s**, 11 requests and 8 applied plans, 3 provider errors | Diamond pickaxe verified with loaded ore-coordinate assistance; no ordinary campaign credit. |
| Fresh Nether attempt, 2 December | 3,600 s / 60 requests; **3,605.610 s**, 22 requests and 20 applied plans, 2 provider errors | Wall limit with one death/respawn, no frame blocks or ignition, and player still in the Overworld. Goal unverified. |

Both ordinary wins closed with all dimensions saved and no shutdown escalation.
The later wall-limited attempt shows that a successful portal run did not
eliminate progression failures. No footage was newly approved from these
receipts; the earlier visual feedback below remains in force.

## Jev and the 7 December Nether entry

The fresh Normal attempt on 7 December verified ten frame blocks, new ignition
and first entry after **24 deaths and respawns** in 24,764.347 s. The strategist
published 565 plans and Java acknowledged 532. Of 1,630 macro requests, 1,065
logged `plan_invalid` (1,043 with stop reason `error`, 22 with `toolUse`).
Jev returned 1,732 tactical assessments without a recorded transport error.
The win does not establish that Jev helped.

Invalid events lack a basis tick. Estimate dispatch as event time minus
latency and count the latest Jev reply within 20 s before dispatch (allow
1 ms for rounding): 1,015/1,043 `error`, 17/22 `toolUse` and 484/565 published
plans. All `error` stops clustered from 07:25 to 09:19 UTC. In that interval
56/61 published plans also had a recent reply. The median `error` latency
was 413 ms versus 9,915 ms for publications overall. The logs cannot identify
the provider failure or separate Jev exposure from changes in request rate.

The comparison includes retained fresh Normal Nether attempts started 5–7
December UTC with strategist events, a closed strategist, server drain and a
final outcome. One incomplete attempt was excluded. The earlier cohort had no
Jev events. Its wall limits were 3,600–5,400 s, with 60 or 120 macro requests
or no request cap. The Jev runs had neither cap. Worlds, builds and the macro
model varied; nine of ten Jev attempts were interrupted.

| Tactical layer | Attempts / wall hours | Macro requests / published / applied | Deaths | Verified entries |
| --- | ---: | ---: | ---: | ---: |
| No Jev recorded | 13 / 5.76 | 351 / 323 / 320 | 19 | 0 |
| Jev enabled | 10 / 11.34 | 2,212 / 1,116 / 1,041 | 45 | 1 |

Across the ten runs, the strategist awaited 2,533 tactical calls for a total
of 920.301 s (median 321 ms, nearest-rank p95 597 ms, maximum 4,944 ms).
Java kept playing. This measures time on the planner's path, not player idle
time. Of the 1,041 applications in final outcomes, 1,040 had a logged
`plan_applied` event. Join those to `plan_published` by plan ID within each
attempt. Take the last `system1_decision` before publication in event order.
The old prompt rule admitted ages of 0–400 ticks at the plan's `basisTick`:
889 applications qualified, 647 at age zero. Of those 889, 564 also met the
100-tick interruption rule (probability ≥0.72 or pivot confidence ≥0.65).
Other triggers could already have required the same request.

| Assessment | All answers | Among the 889 eligible applications |
| --- | ---: | --- |
| Combat | 1,595 | 423/576 matched the stance, including 222 `auto` matches. Excluding `auto` advice, 122/181 matched at confidence ≥0.65 and 79/142 below. |
| Descent | 1,400 | 99/344 matched the method. None of 14 clutch suggestions matched. Descent confidence was not logged. |
| Death recovery | 1,645 | Queues included `recover_items` after 4/16 immediate recovery, 59/122 gear-first and 1/350 abandon recommendations. |
| Progress | 1,476 | 595/680 called for a pivot, 382 at confidence ≥0.65. A different first task need not mean a new strategy. |

The old pivot instruction had **no age check**: 39 additional applications
followed a qualifying verdict older than 400 ticks, up to 4,875. Respawn
receipts place two eligible assessments in a previous life at request time.
Another failure arose during inference: 22 plans crossed a respawn between
basis and application, nine in the winning run. One asked the player to swim
up for air after the drowning near 32:06 had already cost that life.

In the winning run, 41 of 75 eligible flee suggestions matched the plan.
Before the next application or 100 ticks, whichever came first, the trace
reported retreat in 25 of those 41 cases and 13 of the other 34. Near 38:12
retreat preceded the matching plan; the local burrow also preceded the shelter
suggestion. Near 14:31 Jev favored a clutch, the plan chose a pour, and combat
interrupted the waterfall ride. Around 1:30:50 the planner explicitly rejected
a clutch, replaced a pig hunt with cliff stairs and the descent completed.

These are trace times adjusted by about ten seconds for recorder startup.
The historical logs establish agreement and occasional explicit disagreement,
not which prompts contained advice or what would have happened without it.
Measuring benefit requires comparable runs with and without advice under the
same budgets, build and macro model, including failures and interruptions.

On 11 December a fresh, uncapped Normal attempt stopped at the second death
(7,913.784 s, 174 requests). Life 2 crafted a diamond pickaxe and collected
three obsidian but died in lava before building a portal. Two of 162 applied
plans had a Jev hint in the prompt. This confirms exposure, not benefit.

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

Scored footage uses 1× speed with no internal cuts or overlays, startup
reported separately, and independent judgments for task verification and
purposeful rhythm. Remaining acceptance demands diamonds **and** Nether entry
in one fresh campaign, purposeful local play independent of advice, natural
off-center aim and continuous travel, combat/shelter reflexes, and reliable
food/healing within the [perception boundary](../survival/perception.md).
