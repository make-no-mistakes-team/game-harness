import { randomUUID } from "node:crypto";
import { appendFile, lstat, mkdir, open, readFile, rename, unlink, writeFile } from "node:fs/promises";
import { basename, isAbsolute, join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import type { Tool } from "@oh-my-pi/pi-ai";
import { conversationLimits, inferConversation } from "../auth/conversation.ts";
import { Conversation, UsageTotals, type Exchange } from "./conversation.ts";
import { ContextMaintenance } from "./maintenance.ts";
import type { ProviderPendingSpan } from "../agent/pause-evidence.ts";
import { survivalModelIdentity, type SurvivalModelSelection } from "../shared/goals.ts";
import { displayThought } from "./thought-text.ts";
import { ExpeditionExperience } from "./experience.ts";
import { JourneyReview, type TravelSightings } from "./journey-review.ts";
import { fieldWorkParameter, parseFieldWork, type FieldRule } from "./field-work.ts";
import { continuityPrompt, itinerary, PlanningWindow, surveyHandoff, type Expedition, type Order, type WorkBuffer } from "./work-buffer.ts";
import { PlanTimeline, unseenWork, type OrderDisposition } from "./plan-timeline.ts";
import { osMonotonicNs } from "../agent/paths.ts";
import {
  createSystemOneDecider,
  resolveSystemOneConfig,
  type SystemOneDecider,
  createSystemOneAdvisor,
} from "./system-one.ts";

const REQUEST_TIMEOUT_MS = 40_000;
const POLL_MS = 350;
const MIN_COOLDOWN_MS = 3_500;
const DISCOVERY_TIMEOUT_MS = 30_000;

const SYSTEM_PROMPT = `You are the autonomous strategic commander for a Minecraft 1.21.4 Survival player.
Each turn continues the same game. Tool results report whether the player admitted a plan, not whether the work succeeded. Trust the newest live state and task receipts over earlier observations.
The local Java runtime handles real-time 3D A* pathfinding, smooth human-like movement and camera control, vanilla crafting/furnace/container GUI interaction, auto-eating, lava/drowning/fall safety, shield blocking, and real-time combat reflexes. Gameplay never pauses while you think.

You own strategy, budgets, routes and priorities. Read the goal, live observations, current work, receipts, stall alerts and your notes. Call submit_survival_plan exactly once. Submit 1–5 tasks when starting, appending or revising work. To preserve active orders while adding useful follow-on work, send only the new tasks with replaceQueue=false. Use tasks=[] and replaceQueue=false when existing work is enough or the next choice needs fresh evidence. Never leave an idle player without a task.
Invent the stages, subgoals and route. No preset ladder is required. Each order has a short public label and path (1–4 nested stage titles, broadest first). Reuse titles for related work, branch for side trips, and revise the remaining plan when conditions change. Labels describe intentions, not reasoning, secrets, or claims of success. Keep retained tasks out of the reply. A receipt records an attempt, not necessarily a success. Disregard older idle or failure receipts when the current active task is new and making progress. A missing input also invalidates dependent orders unless you can obtain it first.
Set dependsOnPrevious=true only if this step needs the preceding order in this same submission. A hard failure cancels that dependent chain but leaves independent work queued. Partial results may still fund the next step. The first step always has dependsOnPrevious=false.

You may also authorize fieldWork. Up to three one-shot alternatives apply in order during this visit. A nearby rule interrupts only a free travel or excavation step and resumes the itinerary after the detour. An idle rule can start as soon as the queue ends, even on a successful discovery. Set null to leave permissions alone on append, [] to clear. A replacement clears omitted permissions. Unless instructed to add a single fallback or prepare a landing, a list replaces ALL remaining permissions, even on append. Keep any still-useful nearby rules ahead of unrelated idle trips. An active field order has source "field". Check fieldWork to see what remains.
- nearby requires a local lead or a funded site. Choose mine_ore (iron, coal, diamond), gather_wood (logs), mine_stone (stone), gather_flint (flint), fill_water (water), explore_cave (lava, inspect a local sound or bank) or cast_portal (shore, frame, either). A cast permission authorizes construction, ignition and entry. A survey alone never does.
- A nearby hunt_entity with target=enderman, count=1 is a one-shot permission to pursue a new pearl on sight during travel. Grant it before surveying good hunting ground so you can take a fleeting opportunity. The player checks health, weapon, danger, footing and range before interrupting. Use a direct hunt for sustained work or to build a free-standing roof. Recheck the actual pearl count before renewing.
- idle also allows gather_food (food), explore (surface, lava, seek:<purpose>) and explore_cave (iron, coal, diamond, lava). Use total stock 1–64, count 1 for water or portal, target Y for cave, or 0–512 for explore.
- idle smelt takes raw_iron, raw_gold, raw_copper, raw_meat or sand and a total output count of 1–64. It starts only with a furnace in the pack and enough actual input and fuel for the shortfall. For example, alongside a search you can grant nearby mining and an idle smelt in one decision. Only authorize spending that will still make sense if the search ends elsewhere.
- if_partial adds one alternative when only one model search (explore or explore_cave) remains. With replaceQueue=false and tasks=[], send just this rule. Choose kind=explore with a different seek:<purpose> and a bounded distance of 1–512, or in the Nether kind=navigate, target=last_opening, count=2 to retrace a blind probe to the most recent open view within 48 blocks. The player keeps existing permissions. It can start the alternative only after this exact search reports partial and no work remains. Success, interruption and replacement do not trigger it.

- For a fieldWork explore with a seek: purpose, set bearing in whole degrees when direction matters (0 east, 90 south, 180 west, 270 north). It applies from the actual point of departure. A name alone never sets a heading. Null leaves direction to terrain or current gaze, which may face back along a tunnel. Use null for all other fieldWork.

Available composable skills:
- gather_wood: chop nearby trees and pick up logs. target="logs", count=desired total logs.
- mine_stone: mine stone/cobblestone (digging through soil if needed). target="stone", count=desired total cobblestone.
- mine_ore: mine coal, iron or diamond. count=desired total RAW drops in inventory. Supply x,y,z to prioritize a witnessed deposit. With null coordinates the player can choose locally and can prospect if no site is known. A targeted vein can run out early. Plan what to do with a partial yield. Recheck a distant target after travel or a new find.
  environment.ores lists individual sightings. Compare environment.oreDeposits by material. pickUses estimates suitable tool life when tools.stable. Each site gives a candidate pos, straight-line dist, signed dy and seen count of exposed blocks in that group. Access here or walk means nearby pickup footing or a short observed dry approach. Unknown access may cost many cuts. Check the return too. Neither yield nor a safe hit is guaranteed. Missing sites can reflect incomplete evidence.
- gather_block: collect a total stock of an observed resource (e.g. obsidian, gold_ore, netherrack, sand). Optional x,y,z suggest a deposit. Existing stock can satisfy this immediately.
- clear_block: open one specific, observed, reachable cell. Supply its exact current block id as target, count=1 and x,y,z. The player checks for air at that cell and refuses unsafe cuts. Use this for headroom or access.
- craft: dynamically craft ANY vanilla Minecraft 1.21.4 item (automatically resolves intermediate planks/sticks/crafting_table and places/uses a crafting table for 3x3 recipes). Count planks for a missing crafting table (4) plus sticks and recipe planks when budgeting logs (4 planks per log). target=vanilla item id, count=desired total count. For iron recipes a funded craft can also build a missing furnace and smelt the missing ingots from raw iron. Reserve fuel and eight stone blocks for a missing furnace. You can order the final recipe directly once funded.
- smelt: process an input or output item ("raw_iron", "iron_ingot", "mutton", "cooked_chicken", "sand", "charcoal"). count=desired total of that output. Account for fuel, stone for a missing furnace, and the time to finish. state.activeFurnace indicates confirmed cooking: materials there are not lost. Don't queue speculative recovery clicks or replace a working batch.
- gather_food: look for edible drops, ripe forage, fish or food animals. target="food", count=desired food stock. Check combat.foodCount (ready meals), combat.rawMeat and environment.observedForage. Don't queue a particular cooked meat unless its raw input is available.
- hunt_entity: pursue a nearby reachable mob by type. For blaze, enderman, spider/cave_spider and skeleton/stray/bogged, count means NEW rods, pearls, string or arrows respectively. A sighting or kill alone does not pay. For food animals use the raw meat target, for other mobs count observed defeats after melee. Give a recent sighting's x,y,z if useful. A calm Enderman is reported in environment.calmEnderman and requires an explicit hunt, preferably with low cover. If a target is out of sight you may need to seek new ground first. Do not chase across drops, near lava or while hurt.
  An Enderman hunt can challenge a sighted target from low cover, cut a two-high pocket in a nearby wall or build a roof on flat ground. Avoid casual staring. A Blaze hunt can shield through a volley and use a bow within pickup distance. Prefer a reachable landing for loot. Allow repeat sightings around a productive location. A partial hunt may still add supplies.
- engage: attack one visible target type from state.targets using a bow or close melee. Use a clear angle and check arrows, height and blast exposure. Never assume a target disappeared because it died.
- eye: target="locate" to throw and observe one Eye of Ender from a clear position, or "insert" for one observed empty frame. Check state.eyes. A bearing is not a destination; observations from different lateral positions improve an estimate. Use state.travelLeads and the current dimension for landmarks. Distances and coordinates do not carry across dimensions.
- gather_flint: mine observed gravel (or re-place and re-mine carried gravel) until obtaining flint. target="flint", count=desired count.
- fill_water: fill an empty bucket. Underground, follow a witnessed source, flow or water sound before spending time climbing out. Optional x,y,z for a known water lead. Check nearbyFluids, inventory and the next destination.
- place_block: place a carried block (target=item id) at x,y,z (or nearby if null).
- interact_block: approach and use an observed block or container (e.g. chest, barrel). For "nether_portal" or "end_portal" walk into a witnessed active field and wait for transfer. End the queue there: inspect the new dimension before making new orders. Optional x,y,z.
- use_item: use a carried item (e.g. "ender_pearl", "water_bucket", "flint_and_steel"). Optional x,y,z.
- recover_items: return to state.lastDeath (or x,y,z) and collect dropped items. target="last_death", count=1.
- sleep: request sleep only when environment.canSleepNow and a safe Overworld site and bed are available. "portable" retrieves the bed after dawn (loses that spawn); "anchor" keeps it for respawn. Craft a matching color bed from three same-color wool and planks first.
- camp: "establish" sets up a recovery stop on dry sheltered ground with a carried chest and spare supplies. "smelt" loads a camp furnace with raw iron (count=batch) and frees you to explore nearby. "return" revisits the camp to collect the batch; "resupply" also retrieves cached items; "pack" retrieves contents and dismantles your own equipment including bed (loses respawn). Use sleep:anchor there for a spawn. Check state.camp before moving or replacing a base.
- clear_inventory: discard low-value clutter to free inventory slots. target="clutter", count=desired free slots.
- dig_down: excavate a staircase down to target Y (count=targetY). Compare the cost with reachable natural caves. An entrance you cannot reach or an exhausted pocket is not a useful alternative.
- descend_drop: safely descend an observed high drop/ravine/cavern overlook. target="auto"|"water_pour"|"water_clutch"|"boat_drop"|"cliff_stair"|"edge_blocks"|"avoid", count=targetFloorY (or 0).
- explore_cave: explore cave/ravine passages near the requested depth (count=targetY) looking for ores or underground lava lakes. target="iron"|"diamond"|"coal"|"lava".
- cast_portal: build, ignite and enter a portal. target="shore" for a bank or dry mold, "frame" for carried obsidian. count=1. Compare portal.casting and portal.frame at their anchors. Only the main quote for each method applies here. An alternative prices a different site. Return to a distant partial frame and recheck access before resuming it. ready covers the remaining work. canPrepare permits a short inspection or cut. hasKit alone says nothing about the site.
  Protect paid work. A lost stance calls for a better approach to the same anchor. If lava runs short, compare another trip with finishing by hand. At an inProgress frame, needObsidian counts only the shortage. With a diamond pick you can gather safe obsidian outside the frame, return and choose "frame" to finish it. Check bucket and support needs before switching. portal.lavaLead and distant lava_sighting are investigation leads. Their actual yield is unknown.
- explore: choose "seek:<purpose>" for a sustained journey toward new terrain for ANY reason, e.g. "seek:sheltered campsite" or "seek:open grassland". Decide when, why, which way and how far. Prefer an expedition to circling familiar ground when new terrain would help. Count is desired NET displacement in blocks from this search's origin (0 = open-ended). A point x,y,z sets a heading, not a known location; nulls let local terrain guide the initial bearing or preserve the current one. Keep the same purpose label to extend, shorten or redirect with replaceQueue. Passing the point does not reverse travel. Choose a new label to start from here.
  Check resourceExpedition (need, bearingDegrees: 0 east/90 south/-1 blocked, netBlocks, bestNetBlocks, targetBlocks, biomeChanges, reason), environment.biome and sightings. A distance is not proof of finding anything. Change tasks as soon as the opportunity appears, or redirect for evidence of a dead end. Allow detours and don't turn back just because spawn is far away. Never assume a distant biome or resource is known.
  A search started in a cave stays underground. Use "seek:surface:<purpose>" to come out first, or "seek:underground:<purpose>" to stay below ground and follow passages at the supplied Y. A short approach failure is not proof that the whole deposit is inaccessible. Prefer a new stance, bank or support sequence to abandoning a workable site. Count mined materials only after pickup.
  "surface" is a timed scout, "explore" a local look. "lava" surveys for castable lava using its own net land target (0 = open-ended) and optional heading. When actually collecting logs, gather_wood can sustain its own search with an optional heading.
- navigate: travel to a known x,y,z landmark, near or distant, within count blocks. Nearby permissions apply en route and on arrival, before queued follow-up work. Use seek for a bearing into unknown terrain. If onward crafting or relocation depends on what you find, authorize relevant nearby work and wait for evidence before ordering that expense. Queued work is unconditional even when described as a fallback.
- collect_drops: target an exact dropped item id and count newly acquired units, or use drops for any one nearby valuable pickup. Check environment.nearbyDrops, reach and inventory first. A visible stack may be inaccessible.
- barter: offer gold to one nearby calm adult piglin. target="piglin", count=maximum ingots to offer (1–64). Check environment.nearbyPiglins, carry gold armor to wear, allow space for returns, and check inventory again before any further spending. Optional x,y,z select a recent sighting. No particular return is guaranteed. Gathering nether_gold_ore counts nuggets. Consider nearby piglins before mining gold.
- build_shelter: last-resort emergency shelter for a real threat when cornered. target="emergency", count=seconds. Check spatial.onFire and spatial.lastDamageCause. A burn, fall or drowning is not a hidden attacker.

Combat stance options (combatStance):
- "auto": local reflexes dynamically choose calm outdoor avoidance, shield, kite, fight, flee, or last-resort shelter.
- "aggressive": press offense when healthy and armed.
- "defensive": prioritize shield blocking and cautious spacing.
- "flee": disengage and sprint away along open terrain.
- "shelter": last-resort barricade ONLY when cornered/trapped or critically hurt with food to heal.

Plan around the requested outcome
- Choose a route, the evidence that would make you leave it and a useful fallback. Protect progress toward the objective when a new observation interrupts the plan. A change of bearing, a new biome or more gear alone may do little for the objective.
- Provision for the actual objective. For a single crafted item, work backward from its ingredients, handles, fuel, table and tools. Save those supplies for the requested item. When ordering the final harvest for a craft goal, queue the dependent craft (dependsOnPrevious=true) in the same submission so execution transitions smoothly without waiting. A shield, armor, bucket, bed or stock of meals may be useful for an expedition. Skip preparations that don't help the job at hand. A stone axe doubles as a weapon. A shovel helps with repeated soil cuts. Check tools, tools.soilBroken, inventory and nearby workstations. Group compatible recipes at one table.
- When a small mineral order lacks a good exposed lead, compare a dry staircase with traveling to a distant opening. Include a nearby mine_ore permission for the wanted material in the SAME plan as the search or dig. This lets the player collect a seam on the way. Set count to the raw stock actually needed after accounting for ingots. Renew after a partial haul if still useful.
- A blocked stair or one short explore_cave probe only covers a small patch. Near productive depth, prefer a fresh dry side passage (explore seek:underground: with a bearing and a nearby mining permission) to a long climb through already checked rock. For iron, explore_cave probes only around Y=16. At other heights it can end immediately. A small vein high up can justify resuming the descent. Don't strand a useful mine for a blind surface search.
- Two spare planks can smelt three items. Plan one batch if possible. Use a safe worksite near the deposit unless the objective requires a return. When a wooden pick will fund several stone recipes, budget their combined stone and group them in the same visit to the table. The player can replace worn stone picks en route from spare cobblestone and sticks.
- Finish productive nearby veins. Look for exposed iron or try around Y=16. With evidence of lava, compare an immediate inspection against the cost of a new search. Open ground favors surface scouting. Long stretches of forest, sea, snow or steep ridges can make a lit staircase toward deep lava around Y=-54 much cheaper, especially if already underground. Judge a search by what it exposes. A dry mold can draw from multiple reachable patches. A diamond pick also lets you recover solid obsidian.
- Compare surfaceSurvey.recentPathBlocks, recentNetBlocks, obstacle and bankFailures with fresh discoveries. A bearing is measured from east toward south. Sky below a rim can still mean a steep climb. Use a known approach, bridge a real gap, swim to visible shores or launch a boat where it would improve the route. Let a viable crossing finish.
- Budget light and wood before leaving trees. Four logs can fund basic tools but leave a long excavation dark or short on tool replacements and smelting fuel. When wood is plentiful and coal is uncertain, match your upfront wood and charcoal budget to the depth of the planned descent and keep enough wood in reserve for torch sticks, replacement tools and smelting rather than burning every log or plank into charcoal upfront. On high rocky terrain or near open caves, check exposed rock and cave openings before committing to a long staircase. A carried furnace lets the player make charcoal as daylight fades. One coal or charcoal plus a stick makes four torches, enough for about sixteen stair levels. A small nearby coal grant can avoid an extra charcoal stop. Reuse an observed staircase. The new staircase estimate assumes excavation in both directions. Avoid turning back for a marginal top-up.
- Compare combat.foodCount and combat.rawMeat with hunger, danger and travel. Hunting and sprinting can cost more food than a sheltered dig. For a short crafting job in good health, skip speculative food trips. When food is scarce near a settlement, hay_block bales in travelLeads offer easy grain for bread without a chase; avoid spending hunger on barren-biome rabbit chases or retrying blocked doorways. Don't abandon an active underground descent for a speculative surface food search while healthy. When surfaceSurvey.course is "crossing", wait for landing unless danger requires turning back. The player can handle urgent meals. When hungry, cook available meat together or stop for an easy catch. For a long expedition, budget provisions, a bed and a camp if practical. At night, compare sleep, protected underground work and travel; avoid unarmored trips across an unlit, hostile surface when a safer underground or sheltered option exists. After death, compare recovery value with danger, distance and despawn risk.
- Read stallAlert, macroLoopAlert and recentReceipts. Try a new stance, sightline, depth or search method after an approach fails. After an unsafe cut (flooded or lava-adjacent), move to dry ground away from the breach instead of retrying an adjacent block in the same hazard pocket. A blocked viewpoint can leave a whole bank or cave worth investigating. Resolve repeated threats or move the workstation when the same opening, cut or craft keeps failing.
- Keep memoryNotes concise (≤500 characters) with the current purpose, landmark coordinates and failed approaches. Plan useful independent work beyond a fragile inspection or short task when possible. Whenever a single navigate, gather_wood, mine_stone, mine_ore, dig_down, explore, smelt or craft order has no follow-on queued, include one safe idle fieldWork fallback (a nearby rule alone does NOT cover an empty queue when the task finishes or fails) so play stays continuous while the next decision runs. A nearby field permission can act during inference. An idle alternative should still make sense if the current attempt succeeds OR fails. Never spend materials just to fill time. Suggest a waitStyle only when the furnace is already needed. Set goalComplete=true only for a custom objective with live evidence of completion.`;

const TASK_KINDS = [
  "gather_wood", "mine_stone", "mine_ore", "craft", "smelt",
  "gather_food", "gather_flint", "fill_water", "clear_inventory",
  "dig_down", "descend_drop", "explore_cave", "cast_portal", "explore", "navigate", "collect_drops", "build_shelter",
  "gather_block", "clear_block", "hunt_entity", "barter", "place_block", "interact_block", "use_item", "recover_items",
  "sleep", "camp", "engage", "eye",
] as const;

const COMBAT_STANCES = ["auto", "aggressive", "defensive", "flee", "shelter"] as const;
type CombatStance = (typeof COMBAT_STANCES)[number];

const DESCENT_METHODS = [
  "auto", "water_pour", "water_clutch", "boat_drop", "cliff_stair", "edge_blocks", "avoid",
] as const;
type DescentMethod = (typeof DESCENT_METHODS)[number];

const WAIT_STYLES = ["auto", "still", "inspect", "admire", "playful"] as const;

const PLAN_TOOL: Tool = {
  name: "submit_survival_plan",
  description: "Submit up to five ordered tasks and tactical preferences. Keep active model work with replaceQueue=false and tasks=[].",
  strict: true,
  parameters: {
    type: "object",
    additionalProperties: false,
    required: ["rationale", "memoryNotes", "replaceQueue", "excavationMode", "combatStance", "descentMethod", "waitStyle", "goalComplete", "tasks", "fieldWork"],
    properties: {
      rationale: { type: "string", description: "One short sentence naming the action and why, or a supported custom completion report." },
      memoryNotes: { type: "string", description: "Use an empty string to retain unchanged notes. Replace only for durable changes to the route, landmarks, reserves or objective. Preserve return coordinates." },
      replaceQueue: { type: "boolean", description: "True to change priorities at the next safe boundary. False appends behind active and queued work; it does not interrupt a journey." },
      excavationMode: { type: "string", enum: ["safe_staircase", "fast"] },
      combatStance: { type: "string", enum: [...COMBAT_STANCES] },
      descentMethod: { type: "string", enum: [...DESCENT_METHODS], description: "Preferred method for high drops/caverns (use 'auto' when no drop is active)." },
      waitStyle: { type: "string", enum: [...WAIT_STYLES], description: "Cosmetic preference for the next safe furnace wait. Usually auto; never delays progress." },
      goalComplete: { type: "boolean", description: "Set true ONLY for custom free-form goals once live state clearly proves completion; keep false for benchmark goals like nether_portal." },
      fieldWork: fieldWorkParameter,
      tasks: {
        type: "array",
        description: "One to five new orders. Empty only to continue existing model work without replacing the queue.",
        maxItems: 5,
        items: {
          type: "object",
          additionalProperties: false,
          required: ["kind", "target", "count", "x", "y", "z", "path", "label", "dependsOnPrevious"],
          properties: {
            path: { type: "array", items: { type: "string" }, minItems: 1, maxItems: 4, description: "Nested public stage names. Reuse shared ancestors." },
            label: { type: "string", description: "Short public action title in plain language." },
            dependsOnPrevious: { type: "boolean", description: "Cancel after a hard failure of the preceding order." },
            kind: { type: "string", enum: [...TASK_KINDS] },
            target: { type: "string" },
            count: { type: "integer" },
            x: { anyOf: [{ type: "integer" }, { type: "null" }] },
            y: { anyOf: [{ type: "integer" }, { type: "null" }] },
            z: { anyOf: [{ type: "integer" }, { type: "null" }] },
          },
        },
      },
    },
  },
};

export interface StrategistOptions {
  readonly model: SurvivalModelSelection;
  readonly dir: string;
  readonly goal: string;
  readonly startedAt?: string;
  /** Sample only when publishing replay data. Does not drive planning or deadlines. */
  readonly elapsedMs?: () => number;
  readonly objective: string;
  readonly authDirectory: string;
  readonly experiencePath?: string;
  readonly signal: AbortSignal;
  readonly assertDisplay: () => void;
  readonly onAccessFailure?: (kind: "authorization" | "quota") => void;
}

interface LiveState extends TravelSightings {
  v: number;
  run: string;
  life: number;
  visit?: number;
  tick: number;
  goal: string;
  health: number;
  food: number;
  x: number;
  y: number;
  z: number;
  dimension: string;
  status: string;
  inventory: Record<string, number>;
  activeTask: Order | null;
  queuedTasks: Order[];
  activeFurnace?: { remainingSec: number };
  recentReceipts: { id: string; kind: string; target: string; outcome: string; detail: string; tick: number }[];
  environment?: Record<string, unknown>;
  tools?: { stable: boolean; pickUses: number; woodPlanks: number; pickaxes: number };
  inventorySpace?: { freeSlots: number; cluttered: boolean };
  nearbyFluids?: Record<string, unknown>;
  spatial?: Record<string, unknown>;
  caves?: Record<string, unknown>;
  portal?: Record<string, unknown> & {
    casting?: { ready: boolean; validSite: boolean; inProgress: boolean; canPrepare?: boolean };
    frame?: { ready: boolean; validSite: boolean; inProgress: boolean };
    lavaLead?: { available: boolean; method: string };
  };
  surfaceSurvey?: { phase: string; course: string; loops: number; bankFailures: number; newTerrainRecently: boolean };
  resourceExpedition?: Expedition & { biomeChanges: number };
  combat?: {
    stance: string;
    action: string;
    activeAction?: string;
    armed: boolean;
    hasShield: boolean;
    hasFood: boolean;
    foodCount?: number;
    rawMeat?: number;
    needsMeal?: boolean;
    shieldEquipped?: boolean;
    trapped: boolean;
    inShelter: boolean;
    shelterSealed: boolean;
    visibleThreatCount: number;
    occludedThreatCount: number;
    incomingArrow: boolean;
    threats: { kind: string; dist: number; occluded: boolean; swelling?: boolean; drawing?: boolean }[];
  };
  modelOrders?: OrderDisposition[];
  fieldWork?: (FieldRule & { id?: string; after?: string })[];
  appliedPlan?: { planId: string; tick: number; accepted?: boolean; reason?: string; dispositions?: OrderDisposition[] };
  descent?: {
    nearbyDrop: boolean;
    dropDepth: number;
    floorObserved: boolean;
    landingSurface: string;
    landingY: number;
    landingLava: boolean;
    landingHazard: boolean;
    landingHostiles: number;
    hasCliffWall: boolean;
    hasSteppedShelf: boolean;
    recommendedMethod: string;
    activeMethod: string;
    activePhase: string;
    gear?: { waterBucket?: boolean; boat?: boolean; pickaxe?: boolean; scaffolds?: number };
  };
  lastDeath?: {
    life: number;
    x: number;
    y: number;
    z: number;
    dist: number;
    despawnRemainingSec: number;
    cause: string;
    itemsBurnedLikely: boolean;
    worthScore: number;
    surfaceAccessible: boolean;
    recovered: boolean;
    needsPickaxeForUnderground: boolean;
    recoveryRecommended: boolean;
    notableItems: string[];
  };
  stallAlert?: {
    active: boolean;
    seq: number;
    durationSec: number;
    diagnosis: string;
    loopDetected: boolean;
  };
  macroLoopAlert?: {
    active: boolean;
    seq: number;
    minutesWithoutProgress: number;
    regionSpanBlocks: number;
    ySpanBlocks: number;
    repeatedFailedKind?: string;
    repeatedFailedCount?: number;
    diagnosis: string;
    trajectory?: string[];
  };
}

interface ParsedPlan {
  fieldWork: FieldRule[] | null;
  rationale: string;
  memoryNotes: string;
  replaceQueue: boolean;
  excavationMode: "safe_staircase" | "fast";
  combatStance: CombatStance;
  descentMethod: DescentMethod;
  waitStyle?: (typeof WAIT_STYLES)[number];
  goalComplete: boolean;
  tasks: { kind: string; target: string; count: number; x: number | null; y: number | null; z: number | null;
    path: string[]; label: string; dependsOnPrevious: boolean }[];
}

// Return a controlled correction, never raw model text, on a rejected order.
function parsePlanArgs(raw: string, hasWork: boolean, custom: boolean): ParsedPlan | string {
  try {
    const o = JSON.parse(raw);
    if (!o || typeof o !== "object" || typeof o.rationale !== "string") return "Provide a text rationale.";
    if (typeof o.replaceQueue !== "boolean") return "Set replaceQueue to true or false.";
    if (o.excavationMode !== "safe_staircase" && o.excavationMode !== "fast") return "Use safe_staircase or fast for excavationMode.";
    const combatStance: CombatStance = COMBAT_STANCES.includes(o.combatStance) ? o.combatStance : "auto";
    const descentMethod: DescentMethod = DESCENT_METHODS.includes(o.descentMethod) ? o.descentMethod : "auto";
    const memoryNotes = typeof o.memoryNotes === "string" ? o.memoryNotes.slice(0, 600) : "";
    const goalComplete = typeof o.goalComplete === "boolean" ? o.goalComplete : false;
    if (goalComplete && !custom) return "Only custom objectives accept a completion report.";
    const fieldWork = parseFieldWork(o.fieldWork);
    if (typeof fieldWork === "string") return fieldWork;
    if (goalComplete && fieldWork?.length) return "Clear fieldWork when reporting completion.";
    if (!Array.isArray(o.tasks)) return "Provide tasks as an array.";
    if (fieldWork?.[0]?.when === "if_partial" && (o.replaceQueue || o.tasks.length))
      return "An if_partial alternative needs replaceQueue=false and tasks=[].";
    if (o.tasks.length > 5) return "Submit at most five tasks. Keep later steps in memoryNotes.";
    if (goalComplete && (o.tasks.length || !o.rationale.trim())) return "Report what you observed and submit no further tasks.";
    if (!goalComplete && !o.tasks.length && (o.replaceQueue || !hasWork))
      return "An idle or replacement plan needs at least one task. Only use [] to retain existing work with replaceQueue=false.";
    const tasks = [];
    for (const t of o.tasks) {
      if (!t || !TASK_KINDS.includes(t.kind)) return `Task ${tasks.length + 1}: use a listed task kind.`;
      if (typeof t.target !== "string") return `Task ${tasks.length + 1}: target must be text.`;
      if (["craft", "smelt", "use_item", "place_block", "interact_block", "gather_block", "clear_block", "engage", "hunt_entity"].includes(t.kind)
          && !/^(?:minecraft:)?[a-z0-9_./-]{1,100}$/.test(t.target))
        return `Task ${tasks.length + 1}: use a lowercase item, block or entity id.`;
      if (!Number.isSafeInteger(t.count) || Math.abs(t.count) > 2_147_483_647)
        return `Task ${tasks.length + 1}: count must be an integer.`;
      if (t.kind === "barter" && (t.target !== "piglin" || t.count < 1 || t.count > 64))
        return `Task ${tasks.length + 1}: barter needs piglin and a maximum of 1–64 gold ingots.`;
      if (t.kind === "explore" && t.target.startsWith("seek:") &&
          (!t.target.replace(/^seek:(?:surface:|underground:)?/, "").trim() || t.target.length > 85 || t.count < 0 || t.count > 60_000_000))
        return `Task ${tasks.length + 1}: use seek:<short purpose> and a nonnegative net distance (0 for open-ended).`;
      const coord = (v: unknown) => v === null || (typeof v === "number" && Number.isSafeInteger(v)
        && Math.abs(v) <= 30_000_000) ? v : undefined;
      const x = coord(t.x), y = coord(t.y), z = coord(t.z);
      if (x === undefined || y === undefined || z === undefined ||
          (x === null) !== (y === null) || (y === null) !== (z === null) || (t.kind === "navigate" && x === null))
        return `Task ${tasks.length + 1}: specify x, y and z as three integers${t.kind === "navigate" ? "." : " or three nulls."}`;
      if (t.kind === "clear_block" && (x === null || t.count !== 1))
        return "Use clear_block for exactly one observed block with all three coordinates.";
      if (t.kind === "eye" && !["locate", "insert"].includes(t.target))
        return "Use eye with locate or insert.";
      const title = (s: unknown) => typeof s === "string" && s.trim().length > 0 && s.length <= 100;
      if (t.path !== undefined && (!Array.isArray(t.path) || !t.path.length || t.path.length > 4 || !t.path.every(title))
          || t.label !== undefined && !title(t.label)) return "Give each task a short label and 1–4 short stage names.";
      const label = t.label ?? `${t.kind.replaceAll("_", " ")} ${t.target}`.trim();
      if (t.dependsOnPrevious !== undefined && (typeof t.dependsOnPrevious !== "boolean" || t.dependsOnPrevious && !tasks.length))
        return "Only later tasks can depend on the preceding order.";
      tasks.push({ kind: t.kind, target: t.target, count: t.count, x, y, z, path: t.path ?? [], label,
        dependsOnPrevious: t.dependsOnPrevious === true });
    }
    return {
      rationale: o.rationale.slice(0, 400),
      fieldWork,
      memoryNotes,
      replaceQueue: o.replaceQueue,
      excavationMode: o.excavationMode,
      combatStance,
      descentMethod,
      waitStyle: WAIT_STYLES.includes(o.waitStyle) ? o.waitStyle : undefined,
      goalComplete,
      tasks,
    };
  } catch {
    return "Provide a valid JSON tool call.";
  }
}

async function openAuthSession(options: StrategistOptions) {
  survivalModelIdentity(options.model);
  if (!isAbsolute(options.authDirectory)) throw new Error("Expected absolute authDirectory.");
  const authDir = join(options.authDirectory, "auth");
  const [folder, file] = await Promise.all([lstat(authDir), lstat(join(authDir, "gameharness.sqlite"))]);
  if (!folder.isDirectory() || !file.isFile()) throw new Error("Missing GameHarness private auth store.");

  const { AuthManager } = await import("../auth/manager.ts");
  let changed = () => {};
  const auth = await AuthManager.create(options.authDirectory, () => changed(), {
    singleInferenceDispatch: true,
    reasoning: options.model.reasoning,
  });
  const ready = Promise.withResolvers<boolean>();
  const onAbort = () => ready.resolve(false);
  const timer = setTimeout(onAbort, DISCOVERY_TIMEOUT_MS);
  options.signal.addEventListener("abort", onAbort, { once: true });
  try {
    changed = () => {
      const snap = auth.snapshot();
      if (snap.status === "ready") {
        ready.resolve(snap.authenticated && snap.provider === options.model.provider
          && snap.models.some(m => m.id === options.model.modelId && m.provider === options.model.provider));
      } else if (snap.status !== "discovering") {
        ready.resolve(false);
      }
    };
    if (options.signal.aborted) onAbort();
    else changed();
    if (!(await ready.promise) || options.signal.aborted) {
      throw new Error(`Model ${survivalModelIdentity(options.model)} not discovered in GameHarness auth.`);
    }
    let inflight: Promise<unknown> | undefined;
    const session = auth.createInferenceSession({
      modelId: options.model.modelId,
      consumer: {
        revoke: () => {},
        drain: async () => { await inflight?.catch(() => {}); },
      },
    });
    return {
      auth,
      session,
      track<T>(p: Promise<T>): Promise<T> {
        inflight = p;
        return p.finally(() => { inflight = undefined; });
      },
      async close() {
        await auth.close();
      },
    };
  } catch (err) {
    await auth.close().catch(() => {});
    throw err;
  } finally {
    changed = () => {};
    clearTimeout(timer);
    options.signal.removeEventListener("abort", onAbort);
  }
}

/** One writer and one replaceable preview. Never wait for the display on the advice path. */
function liveThoughtWriter(dir: string) {
  const tmp = join(dir, `.thinking-${randomUUID()}.tmp`);
  const target = join(dir, "thinking.json");
  let pending: { text: string; done: boolean } | undefined;
  let writing: Promise<void> | undefined;
  async function flush() {
    try {
      while (pending) {
        const value = pending;
        pending = undefined;
        await writeFile(tmp, JSON.stringify(value) + "\n", { flag: "wx", mode: 0o600 });
        await rename(tmp, target);
      }
    } catch {
      // Discard a failed preview rather than leaving an earlier call visible.
      await Promise.all([tmp, target].map(file => unlink(file).catch(() => {})));
      pending = undefined;
    } finally {
      writing = undefined;
    }
  }
  return {
    publish(text: string, done: boolean) {
      pending = { text: displayThought(text), done };
      writing ??= flush();
    },
    drain: () => writing,
  };
}

export function composeMacroStrategist(options: StrategistOptions,
    waitForPoll: (signal: AbortSignal) => Promise<void> = signal => delay(POLL_MS, undefined, { signal })) {
  const runId = basename(options.dir);
  const stratDir = join(options.dir, "strategist");
  const statePath = join(stratDir, "state.json");
  const planPath = join(stratDir, "plan.json");
  const eventsPath = join(stratDir, "events.jsonl");
  const timeline = new PlanTimeline(options.dir, options.startedAt ? Date.parse(options.startedAt) : Date.now(), options.elapsedMs);
  let completion: { id: string; report: string } | undefined;
  const modelName = survivalModelIdentity(options.model);
  const preview = process.env.GAMEHARNESS_GUI_TELEMETRY === "1" ? liveThoughtWriter(stratDir) : null;

  const declaration = {
    strategy: "model" as const,
    model: modelName,
    selection: { ...options.model },
    control: "local" as const,
    mode: "async-macro-task-queue" as const,
    task: options.objective || null,
    limits: {
      requestTimeoutMs: REQUEST_TIMEOUT_MS,
    },
  };

  let admission: "not_opened" | "admitted" | "unavailable" = "not_opened";
  let drain: "not_started" | "running" | "closed" | "failed" = "not_started";
  let requests = 0;
  let plansPublished = 0;
  let plansApplied = 0;
  let seenApplied = "";
  let seenDecision = "";
  let pendingNotes: { exchange: Exchange; memory: string; summary: string; hadFallback: boolean } | undefined;
  let reconsiderFallback = false;
  let providerErrors = 0;
  let lastPlanId = "";
  let lastTriggerKey = "";
  let lastHandledFailedReceiptKey = "";
  let lastRequestAt = 0;
  let lastReplyAt = 0;
  const planning = new PlanningWindow();
  const journey = new JourneyReview();
  let lastHostileRequestAt = 0;
  let visibleHostilesReported = false;
  let mealReported = false;
  let lastHandledStallSeq = 0;
  let lastHandledMacroLoopSeq = 0;
  let lastHandledDeathLife = 0;
  let transportFailures = 0;
  let retryAt = 0;
  let lastLife: number | undefined;
  let lastDimension: string | undefined;
  let lastVisit: number | undefined;
  const shutdown = new AbortController();
  const signal = AbortSignal.any([options.signal, shutdown.signal]);
  let advisor: ReturnType<typeof createSystemOneAdvisor> | undefined;
  let systemOne: SystemOneDecider = createSystemOneDecider(null);
  let conversation: Conversation | undefined;
  let maintenance: ContextMaintenance | undefined;
  const usage = new UsageTotals();
  const maintenanceUsage = new UsageTotals();
  const experience = new ExpeditionExperience();
  let experiencePath = options.experiencePath;
  const reportedSignals = new Set<string>();
  const reportedBiomes = new Set<string>();
  let biomeOrder: string | undefined;
  let climbingOrder: string | undefined;
  let observedPicks = 0;
  let invalidOrder = "";
  let loopTask: Promise<void> | undefined;
  let authHandle: Awaited<ReturnType<typeof openAuthSession>> | undefined;
  const spans: ProviderPendingSpan[] = [];

  const logEvent = (event: string, fields: Record<string, unknown> = {}) =>
    appendFile(eventsPath, `${JSON.stringify({ at: new Date().toISOString(), event, ...fields })}\n`, { mode: 0o600 }).catch(() => {});


  function unavailable(kind: "authorization" | "quota") {
    admission = "unavailable";
    shutdown.abort();
    options.onAccessFailure?.(kind);
    void logEvent("strategist_unavailable", { reason: kind });
  }
  async function readState(): Promise<LiveState | null> {
    try {
      const raw = await readFile(statePath, "utf8");
      const parsed = JSON.parse(raw) as LiveState;
      if (parsed?.v !== 2 || parsed.run !== runId) return null;
      return parsed;
    } catch {
      return null;
    }
  }

  async function recordApplication(applied: LiveState["appliedPlan"]) {
    if (!applied?.planId || applied.planId === seenDecision || applied.planId !== lastPlanId) return;
    seenDecision = applied.planId;
    const notes = pendingNotes;
    pendingNotes = undefined;
    if (notes) conversation!.decided(notes.exchange, notes.memory, notes.summary, applied.accepted !== false,
      { ...applied, accepted: applied.accepted !== false, stage: "admission" });
    if (applied.accepted === false) {
      // The alternative can also start between publication and admission.
      reconsiderFallback = !!notes?.hadFallback;
      invalidOrder = "The player declined your revision. Check appliedPlan.reason and live orders before replanning.";
      await logEvent("plan_declined", applied);
      return;
    }
    seenApplied = applied.planId;
    plansApplied++;
    await logEvent("plan_applied", applied);
  }

  function computeTriggerKey(st: LiveState): string {
    const lastReceipt = st.recentReceipts.at(-1);
    const inv = st.inventory;
    const tier = (inv.diamond_pickaxe ? 4 : inv.iron_pickaxe ? 3 : inv.stone_pickaxe ? 2 : inv.wooden_pickaxe ? 1 : 0);
    const iron = (inv.raw_iron ?? 0) + (inv.iron_ingot ?? 0);
    const diamonds = inv.diamond ?? 0;
    const lowHp = st.health < 12 ? 1 : 0;
    const threatBucket = Math.min(3, (st.combat?.visibleThreatCount ?? 0) + (st.combat?.occludedThreatCount ?? 0));
    const trapped = st.combat?.trapped ? 1 : 0;
    const sheltered = st.combat?.shelterSealed ? 1 : 0;
    const dropKey = st.descent?.nearbyDrop
      ? `${st.descent.landingSurface}:${st.descent.landingLava ? "lava" : "ok"}`
      : "none";
    const stallKey = st.stallAlert?.active ? `stall:${st.stallAlert.seq}:${st.stallAlert.diagnosis}` : "ok";
    const macroKey = st.macroLoopAlert?.active ? `macro:${st.macroLoopAlert.seq}:${st.macroLoopAlert.diagnosis}` : "ok";
    const deathKey = st.lastDeath && !st.lastDeath.recovered ? `death:${st.lastDeath.life}` : "none";
    return JSON.stringify([
      st.life,
      tier,
      iron >= 5 ? 5 : iron,
      diamonds >= 3 ? 3 : diamonds,
      lowHp,
      st.combat?.needsMeal,
      threatBucket,
      trapped,
      sheltered,
      dropKey,
      stallKey,
      macroKey,
      deathKey,
      st.activeTask?.source === "local" ? "local" : "model",
      st.queuedTasks.length === 0 ? "empty" : "queued",
      st.surfaceSurvey?.course, st.surfaceSurvey?.loops, st.surfaceSurvey?.bankFailures,
      lastReceipt ? `${lastReceipt.id}:${lastReceipt.outcome}` : "none",
    ]);
  }

  function recordTransportFailure() {
    transportFailures++;
    if (transportFailures === 1) return;
    const backoffMs = Math.min(60_000, 8_000 * 2 ** Math.min(3, transportFailures - 2));
    retryAt = Date.now() + backoffMs;
    return backoffMs;
  }

  async function callModel(st: LiveState, buffer: WorkBuffer, travel: ReturnType<JourneyReview["assess"]>,
                           preparingTail = false): Promise<void> {
    if (!authHandle || !conversation || signal.aborted) return;
    const { session } = authHandle;
    if (!session.streamFn) return;
    options.assertDisplay();

    const startedNs = osMonotonicNs();
    const startedMs = performance.now();
    const reqAbort = new AbortController();
    const timer = setTimeout(() => reqAbort.abort(), REQUEST_TIMEOUT_MS);
    const reqSignal = AbortSignal.any([signal, session.signal, reqAbort.signal]);
    const hint = advisor?.take(st);
    const request = {
      request: ++requests,
      basisTick: st.tick,
      basisLife: st.life,
      buffer,
      systemOne: hint?.evidence ?? { status: advisor ? "none" : "disabled" },
    };
    let terminalObserved = false;
    let obsolete = false;

    // Keep application, cancellation and pickup receipts visible during a long
    // request. The next decision must still be serialized behind this one.
    let sampling: Promise<void> | undefined;
    const sampler = setInterval(() => {
      sampling ??= readState().then(s => {
        if (s && !signal.aborted) {
          timeline.observe(s);
          journey.observe(s);
          planning.observeTravel(s);
          // A life or dimension transition invalidates every possible reply.
          // Stop waiting for the old world, but join the stream before issuing
          // another request. Ordinary progress still admits useful appends.
          if (!terminalObserved && !reqSignal.aborted && s.tick >= st.tick
              && (s.life > st.life || (s.visit ?? 0) > (st.visit ?? 0)
                  || s.dimension && st.dimension && s.dimension !== st.dimension)) {
            obsolete = true;
            reqAbort.abort();
          }
        }
      })
        .finally(() => { sampling = undefined; });
    }, POLL_MS);
    const parts: string[] = [];
    if (options.objective) parts.push(`Objective: ${options.objective}`);
    if (st.activeTask?.kind === "gather_wood" && st.dimension === "minecraft:overworld"
        && st.environment?.rememberedLogs === 0 && !st.tools?.woodPlanks) {
      parts.push("No remembered logs. Check travelLeads for exposed planks, rails, workstations and chests. " +
        "Rails can lead to wooden supports. A door does not prove a wooden building; prefer visible hay_block bales or exposed planks and move onward toward fresh terrain after a quick check rather than retrying blocked doorways. " +
        "Use gather_block with the actual plank block ID for salvage, then budget recipes directly from planks. " +
        "gather_wood asks for logs and will keep looking for trees even with planks in the pack. " +
        "In barren country look across rivers and choose fresh ground. Don't spend hunger chasing distant rabbits empty-handed.");
    }
    if (st.dimension === "minecraft:the_nether") {
      parts.push("Nether travel: there is no daylight surface, working water bucket or safe bed. Preserve a way back to an observed gate. " +
        "Use explore seek:<purpose> to survey open ground and flanks, with short probes through rock. Optional x,y,z give a bearing AND preferred elevation. " +
        "Use seek:underground:<purpose> only for deliberate longer tunneling at your chosen height. " +
        "environment.outlook.sightLines gives current horizontal ranges. viewpoints gives recent places you stood with a wide view in each direction, NOT destinations at that distance. " +
        "A view across a lava ocean does not mean you can cross it. Keep useful junctions and the way back in your notes. " +
        "A horizontal survey stops after about 24 cutsWithoutView. For distant objectives, choose a sustained outward course, not repeated spokes back to the same junction. " +
        "When local flanks end in solid rock, a funded seek:underground:<purpose> through one wall can reach an entirely new region. Budget about 2 cuts per level block, more on diagonals. " +
        "Compare local sources of wood (crimson or warped stems), food and replacement tools with the cost of returning through a possibly deep gate. " +
        "Crimson forests can replenish meals. A hoglin is dangerous: hunt_entity hoglin counts NEW raw or cooked porkchops. Prefer a lone adult on dry ground, with a good weapon, shield, space and no nearby lava or piglins. Cook the catch. " +
        "Gold gear can prevent hostility from ordinary piglins, but mining gold in front of them still draws attacks. If you have 36 nuggets, four gold ingots can supply boots. " +
        "Use travelLeads for portal and spawner positions. The nearest Nether bricks may be a solid support extending into lava. " +
        "travelLeads.masonry gives observed extremes within 48 horizontal blocks of the nearest brick. clearAbove is a brick with two clear cells overhead. " +
        "Compare those heights with lastBlaze, a past sighting, not a current target. A sound is a bearing, not a confirmed target. " +
        "For a known upper level, navigate to the high landmark with a small radius. Survey distance below it or a hole in a support is not access. " +
        "Weigh useful discoveries against the cost of continuing the current route. Check the actual inventory after every fight.");
      const coverage = journey.coverage(st);
      if (coverage) {
        parts.push("Walked terrain this visit: distances in blocks by compass from fromXZ (the destination during navigation) that fall in previously visited 16x16 areas. Missing means unvisited, not safe. Partial locations are approximate.\n" + JSON.stringify(coverage));
        if (coverage.recentPartialSearches.length >= 2 && coverage.secondsSinceNewSector >= 30)
          parts.push("Several surveys have failed. If still exploring, change the method or leave the searched area. Compare the cost of breaking through with walking back to an old viewpoint. A new search name does not change the terrain.");
      }
      if (st.activeTask?.kind === "navigate" && !st.queuedTasks.length && buffer.handoff)
        parts.push("The player is about to finish this return. Choose the next action now from the known destination and previous observations. Append with replaceQueue=false. Wait only if a specific missing observation or hazard makes the choice unsafe.");
    }
    const continuity = continuityPrompt(buffer);
    if (continuity) parts.push(continuity);
    if (preparingTail) parts.push("A local descent is in progress. Preserve its controls. Leave replaceQueue=false. " +
      "You can append independent tasks or add new idle fieldWork for the landing. " +
      "During this descent request, new idle rules follow the remaining permissions in order, up to three in total. " +
      "Do not repeat existing rules. Use null to leave them unchanged.");
    if (travel) parts.push(
      "Review the yield of the trip across recent orders. Compare the next stretch with a specific alternative. " +
      "A necessary return or a new lead can justify the cost. If the same tactic has failed repeatedly, " +
      "change how you search or what evidence you seek. Consider nearby shelter, a productive depth or a known route.\n" +
      JSON.stringify(travel));
    if (options.goal === "beat_game") {
      parts.push("Objective: Kill the Ender Dragon and enter the End exit portal. Visiting the Nether or reaching the End is not completion. Do not report goalComplete.");
      if (st.dimension === "minecraft:the_nether") {
        parts.push("Think in expeditions. Keep a usable route to the gate. While looking for a fortress, mark a warped forest for later and consider a nearby enderman hunt grant alongside travel. Take safe opportunities for food and pearls. " +
          "For distant searches, compare open sightlines near bridge height with the cost of tunneling high in the roof or getting trapped near lava level. A well-funded passage at a consistent height can bypass a whole obstruction. " +
          "Count rods and pearls by what you actually bring back, including any converted to powder or Eyes. Budget for losses during the search for the stronghold. A separate trip for the remaining supply may be worthwhile.");
      }
    }
    if (options.goal === "custom") parts.push("Only when the objective is achieved, send goalComplete=true with tasks=[] and a concise public report of observed evidence in rationale.");
    if (st.macroLoopAlert?.active) {
      parts.push(
        "MACRO STRATEGY REVIEW: Progress has stalled or repeated failures occurred in this area. " +
        "Step back from tactical retries, inspect the trajectory, fluid/environment diagnostics, and recent failure details, " +
        "and commit to a genuinely different strategic approach.",
      );
    }
    if (hint?.decision) {
      parts.push(`Optional System 1 assessment; prefer current observations over this estimate:\n${JSON.stringify(hint.decision)}`);
    }
    const learned = experience.context(st);
    if (learned) parts.push(`Expedition experience (recent episodes in this life; measured lessons across ordinary runs; estimates, not orders):\n${JSON.stringify(learned)}`);
    if (invalidOrder) parts.push(`Your previous plan was rejected. ${invalidOrder} Use submit_survival_plan exactly once.`);
    if (!preparingTail && !st.combat?.incomingArrow && !st.combat?.visibleThreatCount) {
      const next = surveyHandoff(buffer);
      if (next) parts.push(next);
    }
    // The full exchange is retained only after the player acknowledges the plan.
    parts.push(`Live state:\n${JSON.stringify(st)}`);
    let thinking = "";
    try {
      preview?.publish("", false);
      const turn = conversation.prepare(st, parts.join("\n\n"), [PLAN_TOOL]);
      let lastLive = -Infinity;
      const result = await authHandle.track(inferConversation(session, turn.context, {
        signal: reqSignal, hideThinkingSummary: !preview,
        onThinking: preview ? delta => {
          if (thinking.length >= 1200) return;
          thinking = (thinking + delta).slice(0, 1200);
          if (performance.now() - lastLive > 250) {
            lastLive = performance.now();
            preview.publish(thinking, false);
          }
        } : undefined,
      }));
      usage.add(result.usage, result.dispatched, !!result.call);
      Object.assign(request, { span: turn.span, handoff: turn.handoff, estimated: turn.estimated,
        messages: turn.context.messages.length, usage: result.usage, dispatched: result.dispatched });
      const finishedNs = osMonotonicNs();
      spans.push({ startNs: startedNs, endNs: finishedNs, terminalObserved: true });
      terminalObserved = true;
      clearTimeout(timer);
      if (result.accessFailure) {
        unavailable(result.accessFailure);
        return;
      }
      if (reqSignal.aborted) throw reqSignal.reason;
      const { message: msg, call } = result;
      if (!msg) {
        providerErrors++;
        conversation.recover("capacity");
        await logEvent("plan_invalid", { ...request, category: result.refusal });
        return;
      }
      if (msg.stopReason !== "error") transportFailures = retryAt = 0;
      const ongoing = itinerary(st)[0];
      const parsed = call ? parsePlanArgs(JSON.stringify(call.arguments), !!ongoing, options.goal === "custom") : null;
      if (!call || !parsed || typeof parsed === "string") {
        invalidOrder = msg.stopReason === "aborted" || msg.stopReason === "error" ? ""
          : typeof parsed === "string" ? parsed : result.correction ?? "Submit a plan using the specified tool.";
        providerErrors++;
        const category = result.category ?? result.refusal ?? "invalid_arguments";
        if (result.refusal !== "provider") conversation.recover("invalid");
        const status = msg.errorStatus;
        await logEvent("plan_invalid", {
          ...request, latencyMs: Math.round(performance.now() - startedMs), stopReason: msg.stopReason, category,
          correction: invalidOrder || undefined,
          backoffMs: msg.stopReason === "error" ? recordTransportFailure() : undefined,
          httpStatus: typeof status === "number" && Number.isInteger(status) && status >= 100 && status <= 599 ? status : undefined,
        });
        return;
      }

      invalidOrder = "";
      if (parsed.tasks.length) planning.recordOrders(performance.now() - startedMs);
      const current = await readState();
      if (!current || current.life !== st.life || current.dimension !== st.dimension || current.visit !== st.visit || current.tick < st.tick) {
        await logEvent("plan_discarded", { ...request, category: current ? "context_changed" : "missing_state" });
        return;
      }
      const partial = parsed.fieldWork?.[0]?.when === "if_partial" ? parsed.fieldWork[0] : undefined;
      if (partial?.kind === "navigate" && st.dimension !== "minecraft:the_nether") {
        invalidOrder = "A return to last_opening needs a Nether survey.";
        await logEvent("plan_discarded", { ...request, category: "no_nether_view" });
        return;
      }
      const fieldWork = partial ? [{ ...partial, after: buffer.searchId }] : parsed.fieldWork;
      const idleGrant = parsed.fieldWork?.some(rule => rule.when === "idle");
      if (preparingTail && (parsed.replaceQueue || parsed.goalComplete
          || parsed.fieldWork?.some(rule => rule.when !== "idle"))) {
        await logEvent("plan_discarded", { ...request, category: "descent_in_progress" });
        return;
      }
      // When explicitly offered, a single idle option can follow the
      // partial-only alternative without clearing it or changing controls.
      // Other lists and explicit clears keep replacement semantics.
      const arrivalIdle = !!buffer.arrivalSlot && !parsed.replaceQueue && !parsed.tasks.length
        && parsed.fieldWork?.length === 1 && !!idleGrant;
      const appendIdle = arrivalIdle || preparingTail && !!idleGrant;
      const appendOnly = appendIdle || !!partial || !parsed.replaceQueue && parsed.tasks.length > 0 && parsed.fieldWork === null;
      const keepOnly = !parsed.goalComplete && !parsed.tasks.length && !idleGrant && !partial;
      // Bind only to the physical search in the original snapshot. A pause
      // leaves it live. A terminal result must be visible under that exact id.
      if (partial && (!buffer.searchId || !itinerary(current).some(t => t.id === buffer.searchId)
          && !current.recentReceipts.some(r => r.id === buffer.searchId && r.tick > st.tick && r.outcome === "partial"))) {
        await logEvent("plan_discarded", { ...request, category: "search_changed" });
        return;
      }
      const hadFallback = !!st.fieldWork?.some(rule => rule.when === "if_partial");
      const conflict = current.appliedPlan?.planId !== st.appliedPlan?.planId ? "decision_changed"
        : unseenWork(st, current, appendOnly) ? "unseen_work"
        : keepOnly && !itinerary(current).some(t => t.id === ongoing?.id) ? "retained_work_ended" : undefined;
      if (conflict) {
        reconsiderFallback ||= hadFallback;
        planning.reset();
        await logEvent("plan_discarded", {
          ...request, category: "work_changed", reason: conflict, currentTick: current.tick,
          latencyMs: Math.round(performance.now() - startedMs), taskCount: parsed.tasks.length,
          replaceQueue: parsed.replaceQueue, fieldModes: parsed.fieldWork?.map(rule => rule.when) ?? null,
        });
        return;
      }
      const planId = randomUUID();

      // Replenishment cannot set the actor's current combat, excavation
      // or descent preferences. The new orders retain their own safe mode.
      const controls = preparingTail || partial || arrivalIdle ? {} : {
        excavationMode: parsed.excavationMode, combatStance: parsed.combatStance,
        descentMethod: parsed.descentMethod, waitStyle: parsed.waitStyle,
      };
      const wire = {
        v: 2,
        run: runId,
        planId,
        basisTick: st.tick,
        basisLife: st.life,
        basisDimension: st.dimension,
        basisVisit: st.visit,
        basisWorkIds: [...new Set([
          ...(st.activeTask ? [st.activeTask.id] : []), ...st.queuedTasks.map(t => t.id),
          ...(st.modelOrders ?? []).flatMap(t => [t.id, t.workId]),
        ].filter(Boolean))],
        rationale: parsed.rationale,
        memoryNotes: parsed.memoryNotes,
        replaceQueue: parsed.replaceQueue,
        ...controls,
        goalComplete: parsed.goalComplete,
        appendIdle,
        fieldWork,
        tasks: parsed.tasks,
      };
      const tmp = join(stratDir, `.plan-${planId}.tmp`);
      const handle = await open(tmp, "wx", 0o600);
      try {
        await handle.writeFile(JSON.stringify(wire) + "\n");
      } finally {
        await handle.close();
      }
      if (reqSignal.aborted) {
        await unlink(tmp).catch(() => {});
        throw reqSignal.reason;
      }
      await rename(tmp, planPath);
      timeline.published(planId, parsed.tasks);
      if (parsed.goalComplete) completion = { id: planId, report: displayThought(parsed.rationale) };
      lastPlanId = planId;
      plansPublished++;
      const taskSummary = parsed.tasks.map(t => `${t.kind}(${t.target}x${t.count}${t.x !== null ? `@${t.x},${t.y},${t.z}` : ""})`).join(" -> ") || "continue current work";
      pendingNotes = { exchange: { turn, message: msg, call }, memory: parsed.memoryNotes, hadFallback,
        summary: `t=${st.tick} life=${st.life} [${parsed.combatStance}]: ${taskSummary} | ${parsed.rationale}` };
      await logEvent("plan_published", {
        elapsedMs: options.elapsedMs?.(), planId,
        ...request,
        replaceQueue: parsed.replaceQueue,
        latencyMs: Math.round(performance.now() - startedMs),
        rationale: displayThought(parsed.rationale),
        ...(thinking.trim() ? { summary: displayThought(thinking) } : {}),
        ...controls,
        appendIdle,
        fieldWork,
        tasks: parsed.tasks,
      });
    } catch {
      if (!terminalObserved) {
        spans.push({ startNs: startedNs, endNs: osMonotonicNs(), terminalObserved: false });
      }
      const cancelled = signal.aborted || session.signal.aborted;
      if (obsolete && !cancelled) {
        await logEvent("plan_discarded", { ...request, category: "context_changed",
          latencyMs: Math.round(performance.now() - startedMs) });
        return;
      }
      if (!cancelled) providerErrors++;
      await logEvent(cancelled ? "plan_cancelled" : "provider_error", {
        ...request,
        latencyMs: Math.round(performance.now() - startedMs),
        backoffMs: !cancelled && (!terminalObserved || reqAbort.signal.aborted) ? recordTransportFailure() : undefined,
        category: cancelled ? "cancelled" : reqAbort.signal.aborted ? "timeout" : terminalObserved ? "publication" : "transport",
      });
    } finally {
      clearTimeout(timer);
      clearInterval(sampler);
      await sampling;
      preview?.publish("", true);
    }
  }

  async function admit() {
    try {
      const sys1Config = process.env.GAMEHARNESS_DISABLE_JEV === "1" ? null : await resolveSystemOneConfig(options.authDirectory);
      systemOne = createSystemOneDecider(sys1Config);
      if (systemOne.enabled) {
        advisor = createSystemOneAdvisor(systemOne, signal, logEvent);
        await logEvent("system1_enabled", { model: systemOne.model });
      }
    } catch {
      systemOne = createSystemOneDecider(null);
    }

    try {
      authHandle = await openAuthSession(options);
      admission = "admitted";
      const { session } = authHandle;
      maintenance = new ContextMaintenance(session, {
        signal, record: logEvent, unavailable,
        observe: (meter, dispatched) => maintenanceUsage.add(meter, dispatched, false),
      });
      conversation = new Conversation(session, SYSTEM_PROMPT, undefined, maintenance);
      await logEvent("strategist_admitted", { model: modelName, reasoning: session.thinkingLevel,
        limits: conversationLimits(session), compaction: maintenance.status() });
    } catch (err) {
      admission = "unavailable";
      await logEvent("strategist_unavailable", { reason: err instanceof Error ? err.message : "unknown" });
      return false;
    }
    return true;
  }

  async function loop() {
    while (!signal.aborted) {
      const st = await readState();
      if (st) {
        await recordApplication(st.appliedPlan);
        timeline.observe(st);
        journey.observe(st);
        experience.observe(st);
        if (st.life !== lastLife || st.dimension !== lastDimension || st.visit !== lastVisit) {
          lastLife = st.life;
          lastDimension = st.dimension;
          lastVisit = st.visit;
          planning.reset();
          reconsiderFallback = false;
          lastTriggerKey = "";
          lastHandledFailedReceiptKey = "";
          lastHandledStallSeq = lastHandledMacroLoopSeq = 0;
          reportedSignals.clear();
          reportedBiomes.clear();
          biomeOrder = undefined;
          climbingOrder = undefined;
          observedPicks = 0;
          visibleHostilesReported = false;
          lastHostileRequestAt = 0;
          mealReported = false;
        }

        const key = computeTriggerKey(st);
        const now = Date.now();
        const midDescent = Boolean(st.descent?.activePhase && st.descent.activePhase !== "idle");
        const buffer = planning.inspect(st);
        // The actor's scheduling flag belongs to the host. Neither model
        // needs it to decide which work is worthwhile.
        if (st.activeTask) delete st.activeTask.endingSoon;
        const schedule = planning.schedule(buffer);
        const needsMeal = Boolean(st.combat?.needsMeal);
        if (!needsMeal) mealReported = false;
        const freshMeal = needsMeal && !mealReported;
        const onLocalIdle = buffer.state === "empty"
          && !(needsMeal && st.activeTask?.kind === "gather_food");
        // Multiple receipts can arrive between snapshots. A later successful no-op
        // must not mask a blocked recipe, short batch or failed approach.
        let lastFailedKey = "";
        for (let i = st.recentReceipts.length - 1; i >= 0; i--) {
          const r = st.recentReceipts[i]!;
          if (r.outcome === "failed" || r.outcome === "timeout" || r.outcome === "blocked" || r.outcome === "refused" ||
              (r.outcome === "partial" && !(r.kind === "explore" && r.id.startsWith("local-")))) {
            lastFailedKey = `${r.id}:${r.tick}`;
            break;
          }
        }
        const freshFailure = Boolean(lastFailedKey && lastFailedKey !== lastHandledFailedReceiptKey);
        const freshStall = Boolean(st.stallAlert?.active && st.stallAlert.seq > lastHandledStallSeq);
        const freshMacroLoop = Boolean(st.macroLoopAlert?.active && st.macroLoopAlert.seq > lastHandledMacroLoopSeq);
        const freshDeath = Boolean(st.lastDeath && !st.lastDeath.recovered && st.lastDeath.life > lastHandledDeathLife);
        const visibleHostiles = st.combat?.visibleThreatCount ?? 0;
        // A poll can see a threat while another plan owns the mailbox.
        // Keep the onset pending only until it disappears or gets reported.
        if (visibleHostiles === 0) visibleHostilesReported = false;
        const freshHostileOnset = visibleHostiles > 0 && !visibleHostilesReported
          && now - lastHostileRequestAt >= 25_000;
        const criticalCombat = visibleHostiles > 0 && !st.combat?.shelterSealed && (
          st.health < 12
          || Boolean(st.combat?.trapped)
          || (visibleHostiles >= 2 && !st.combat?.armed)
        );
        const firstCriticalCombat = criticalCombat && now - lastHostileRequestAt >= 18_000;

        // A close sound by known Nether lava is routine during unrelated
        // travel. Retain explicit searches, actual burns and other tasks.
        const cues = st.environment?.audioCues;
        const ambient = st.dimension === "minecraft:the_nether" && Number(st.nearbyFluids?.stillLavaCount) > 0
          && st.activeTask?.kind === "explore" && st.activeTask.target.startsWith("seek:")
          && !/lava/i.test(options.objective) && !/lava/i.test(st.activeTask.target)
          && !st.queuedTasks.some(t => /lava/i.test(t.target)) && !st.fieldWork?.some(t => /lava/i.test(t.target));
        const lava = !ambient && Array.isArray(cues) && cues.some(cue => cue?.kind === "lava" && cue.proximity === "close");
        const burning = st.spatial?.onFire || st.spatial?.inLava;
        if (st.tools?.stable) observedPicks = Math.max(observedPicks, st.tools.pickaxes);
        const lostPick = st.tools?.stable && st.tools.pickaxes < observedPicks && st.tools.pickUses < 32
          && st.environment?.onSurface === false;
        const lowTool = st.tools?.stable && (st.activeTask?.kind === "dig_down" || st.activeTask?.kind === "explore_cave")
          && st.tools.pickUses < 32 && (st.inventory.stick ?? 0) < 2 && st.tools.woodPlanks < 2;
        const pressure = st.tools?.stable && st.inventorySpace?.freeSlots === 0;
        // A low roof or tree crown can hide the sky while admitting ample
        // daylight. Match the player's passage-lighting supply threshold.
        const unlit = st.dimension === "minecraft:overworld" && st.environment?.onSurface === false && Number(st.environment.skyLight) <= 3
          && !st.inventory.torch && !st.inventory.coal && !st.inventory.charcoal;
        const trip = st.resourceExpedition;
        const traveling = !!trip && trip.phase !== "paused" && trip.phase !== "distance_reached";
        // Do not repeatedly report the same boundary as a detour crosses
        // it in both directions. A new physical journey can reassess it.
        if (traveling && biomeOrder !== st.activeTask?.id) {
          biomeOrder = st.activeTask?.id;
          reportedBiomes.clear();
        }
        const biome = traveling && typeof st.environment?.biome === "string" ? st.environment.biome : undefined;
        const newBiome = biome && trip && trip.biomeChanges > 0 && biome !== trip.startBiome && !reportedBiomes.has(biome);
        const price = st.portal?.casting?.ready || st.portal?.frame?.ready ? "funded"
          : st.portal?.casting?.validSite ? "site" : st.portal?.casting?.canPrepare ? "opening"
          : st.portal?.lavaLead?.available ? "bank" : "";
        const survey = st.surfaceSurvey;
        const signals = [lava && "lava", lowTool && "tool", lostPick && "lostPick", pressure && "inventory", unlit && "unlit",
          burning && "burning", !st.portal?.active && price, traveling && trip.phase === "blocked" && "blocked",
          survey?.phase === "surveying" && (survey.loops || survey.bankFailures) && `survey:${survey.loops}:${survey.bankFailures}`,
        ].filter((s): s is string => !!s);
        // Clear resolved signals independently. A disappearing sound
        // doesn't make an already reported lava bank a new discovery.
        if (st.tools?.stable) for (const s of reportedSignals) {
          // A brief pickup pauses a trip without reopening the same route.
          if (s === "blocked" && trip?.phase === "paused") continue;
          if (!signals.includes(s)) reportedSignals.delete(s);
        }
        const newSignal = st.tools?.stable && (newBiome || signals.some(s => !reportedSignals.has(s)));
        const discoveries = journey.discoveries(st);
        const travel = journey.due(st.tick) ? journey.assess(st) : undefined;
        const urgent = criticalCombat || freshFailure || freshHostileOnset || freshStall || freshMacroLoop || freshDeath || freshMeal;
        const fast = (firstCriticalCombat || freshHostileOnset || freshStall || freshMacroLoop || freshDeath || freshMeal
          || onLocalIdle || reconsiderFallback || !!buffer.handoff || !!buffer.routeRisk || !!buffer.collected
          || discoveries.length > 0 || newSignal && price === "funded");
        const cooldownMs = fast ? MIN_COOLDOWN_MS
          : criticalCombat ? 16_000 : freshFailure || newSignal || travel || invalidOrder ? 8_000
          : schedule.cooldownMs;
        // A temporary empty slot during a recipe can make a quota or
        // reserve look uncovered. Don't price routine work on that view.
        const replenish = schedule.replenish && (st.tools?.stable !== false || !!buffer.discovery || !!buffer.handoff
          || !!buffer.depositId || requests === 0);
        const prefetch = midDescent && !urgent && replenish;
        // An unchanged queue or continuing journey alone is not a reason
        // to poll. Retain the review if a verified climb stops or reverses.
        const climbing = trip?.terrain !== "underground" && journey.climbing(st);
        if (climbing || climbingOrder !== st.activeTask?.id) climbingOrder = climbing ? st.activeTask?.id : undefined;
        const ascentStopped = !climbing && !!climbingOrder;
        const eligible = (!midDescent || urgent || prefetch)
          && (requests === 0 || onLocalIdle || newSignal || travel || !!invalidOrder || freshFailure || freshHostileOnset
              || replenish || reconsiderFallback || discoveries.length > 0 || (urgent && key !== lastTriggerKey)
              || ((ascentStopped || !!st.stallAlert?.active || !!st.macroLoopAlert?.active)
                && now - lastRequestAt >= schedule.reviewMs));

        const waitMs = Math.max(lastRequestAt + cooldownMs, retryAt,
          fast || urgent ? 0 : lastReplyAt + MIN_COOLDOWN_MS) - now;
        // Every revision gets a decision, including refusals after a
        // transfer. Never overwrite the actor's single mailbox.
        const awaitingAck = lastPlanId !== seenDecision;
        const crossingComplete = options.goal === "nether_portal" && st.dimension === "minecraft:the_nether";
        if (eligible && waitMs <= 0 && !awaitingAck && !crossingComplete) {
          lastRequestAt = now;
          if (visibleHostiles > 0) lastHostileRequestAt = now;
          const before = plansPublished;
          await callModel(st, buffer, travel, prefetch);
          lastReplyAt = Date.now();
          // A transport failure or discarded answer did not address the trigger.
          // Keep the normal cooldown and provider backoff on every attempt.
          if (plansPublished !== before) {
            reconsiderFallback = false;
            visibleHostilesReported = visibleHostiles > 0;
            if (travel) journey.reported(st);
            lastTriggerKey = key;
            mealReported = needsMeal;
            if (st.tools?.stable) {
              observedPicks = st.tools.pickaxes;
              if (biome) reportedBiomes.add(biome);
              for (const s of signals) reportedSignals.add(s);
            }
            journey.reportedDiscoveries(discoveries);
            if (ascentStopped) climbingOrder = undefined;
            if (lastFailedKey) lastHandledFailedReceiptKey = lastFailedKey;
            if (freshStall && st.stallAlert) lastHandledStallSeq = st.stallAlert.seq;
            if (freshMacroLoop && st.macroLoopAlert) lastHandledMacroLoopSeq = st.macroLoopAlert.seq;
            if (freshDeath && st.lastDeath) lastHandledDeathLife = st.lastDeath.life;
            planning.requested(buffer);
          }
        } else if (advisor) {
          // Speculate only when a macro request is approaching its own cooldown.
          const salient = urgent || visibleHostiles > 0 || Boolean(st.descent?.nearbyDrop) || st.health < 14;
          advisor.observe(st, eligible && salient && transportFailures < 2 && waitMs <= 5_000);
        }
      }
      await waitForPoll(signal).catch(() => {});
    }
  }

  return {
    declaration,
    async start() {
      await mkdir(stratDir, { recursive: true, mode: 0o700 });
      if (experiencePath) {
        try { await experience.load(experiencePath); }
        catch {
          experiencePath = undefined; // never overwrite an unsafe or unrecognized file
          await logEvent("experience_unavailable", { operation: "load" });
        }
      }
      drain = "running";
      const opening = admit();
      loopTask = opening.then(admitted => admitted ? loop() : undefined).catch(() => {});
      // An explicit choice must survive the runner's fresh catalog check before
      // game startup. Auto retains the ordinary asynchronous admission path.
      if (options.model.reasoning && !await opening)
        throw new Error(`Cannot start ${modelName} with ${options.model.reasoning} reasoning. Check model access and supported levels.`);
    },
    async stop() {
      shutdown.abort();
      try {
        await loopTask;
        await advisor?.drain();
        const finalState = await readState();
        if (finalState) experience.observe(finalState);
        if (finalState) timeline.observe(finalState);
        if (!await timeline.drain()) await logEvent("plan_timeline_unavailable");
        if (experiencePath) {
          try { await experience.save(experiencePath); }
          catch { await logEvent("experience_unavailable", { operation: "save" }); }
        }
        if (finalState?.appliedPlan?.planId === lastPlanId) {
          await recordApplication(finalState.appliedPlan);
        }
        pendingNotes = undefined;
        conversation?.close();
        await maintenance?.drain();
        await authHandle?.close();
        await preview?.drain();
        drain = "closed";
      } catch {
        drain = "failed";
        throw new Error("Macro strategist did not drain cleanly.");
      }
    },
    completionReport() { return completion?.id === seenApplied ? completion.report : null; },
    providerTimeline(): ProviderPendingSpan[] {
      return [...spans];
    },
    outcome() {
      const outcome = admission === "unavailable" ? "provider_unavailable"
        : plansApplied > 0 ? "strategy_applied"
        : "no_advice_applied";
      return {
        ...declaration,
        admission,
        drain,
        outcome,
        requests,
        plansPublished,
        plansApplied,
        providerErrors,
        usage: usage.summary(),
        compaction: maintenance && { ...maintenance.status(), usage: maintenanceUsage.summary() },
        systemOne: systemOne.stats(),
      };
    },
  };
}
