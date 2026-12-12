# Jev and the 7 December Nether entry

This comparison concerns an older, blocking tactical integration. For what
the current strategist sends and how it attributes a hint, see
[Optional System 1](../reference/providers.md#optional-system-1-tactical-layer).

## Historical cohort

The fresh Normal attempt on 7 December verified ten frame blocks, new ignition
and first entry after **24 deaths and respawns** in 24,764.347 s. The strategist
published 565 plans and Java acknowledged 532. Of 1,630 macro requests, 1,065
logged `plan_invalid` (1,043 with stop reason `error`, 22 with `toolUse`).
Jev returned 1,732 tactical assessments without a recorded transport error.
The win does not establish that Jev helped.

Invalid events in this cohort lack a basis tick. Estimate dispatch as event time minus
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

## Did a reply reach a decision?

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

## Direct prompt attribution

On 11 December a fresh, uncapped Normal attempt stopped at the second death
(7,913.784 s, 174 requests). Life 2 crafted a diamond pickaxe and collected
three obsidian but died in lava before building a portal. Two of 162 applied
plans had a Jev hint in the prompt. This confirms exposure, not benefit.

In the [last of three interrupted portal trials](survival.md#interrupted-portal-trials-12-december-2026)
on 12 December, Jev returned five decisions. Of 114 published plans, 111
recorded no hint and three recorded a changed context. None recorded
`included`. This makes those plans poor evidence for judging the value of
tactical advice: enabling a service does not mean a given prompt used it.
