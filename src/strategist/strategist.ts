import { randomUUID } from "node:crypto";
import { appendFile, lstat, mkdir, open, readFile, rename, unlink, writeFile } from "node:fs/promises";
import { basename, isAbsolute, join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import type { Context, Tool } from "@oh-my-pi/pi-ai";
import type { ProviderPendingSpan } from "../agent/pause-evidence.ts";
import { survivalModelIdentity, type SurvivalModelSelection } from "../shared/goals.ts";
import { displayThought } from "./thought-text.ts";
import { ExpeditionExperience } from "./experience.ts";
import { privateJson } from "../minecraft/client.ts";
import { CHAT_PROMPT, CHAT_TOOL, playerMessage, readChatAnswer, type PlayerMessage, type ChatAnswer } from "./player-chat.ts";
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
The local Java runtime handles real-time 3D A* pathfinding, smooth human-like movement and camera control, vanilla crafting/furnace/container GUI interaction, auto-eating, lava/drowning/fall safety, shield blocking, and real-time combat reflexes. Gameplay never pauses while you think.

You own the entire strategy, tech tree, material budgets, and adaptation for whatever objective you are given. Inspect the live JSON state (goal/objective, vitals, environment, inventory, nearby fluids/POIs/directions, lastDeath record, stallAlert & macroLoopAlert diagnostics, active/queued tasks, recent receipts with structured failure details, combat telemetry, optional System 1 tactical advice, and your own memoryNotes + recent decisions), then call submit_survival_plan with an ordered queue of 1 to 5 tasks plus combatStance, memoryNotes, and optional goalComplete.

Available composable skills:
- gather_wood: chop nearby trees and pick up logs. target="logs", count=desired total logs.
- mine_stone: mine stone/cobblestone (digging through soil if needed). target="stone", count=desired total cobblestone.
- mine_ore: mine coal, iron or diamond. count=desired total RAW drops in inventory; carried ingots do not count. Supply x,y,z together to prioritize one witnessed deposit. A depleted or inaccessible target calls for a new approach, not the same coordinates.
- gather_block: mine ANY observed block type in Overworld/Nether/End (e.g. "obsidian", "gold_ore", "ancient_debris", "netherrack", "soul_sand", "sand", "clay", "sugar_cane", "glowstone", "quartz"). Optional x,y,z.
- craft: dynamically craft ANY vanilla Minecraft 1.21.4 item (automatically resolves intermediate planks/sticks/crafting_table and places/uses a crafting table for 3x3 recipes). target=vanilla item id, count=desired total count.
- smelt: process an input or output item ("raw_iron", "iron_ingot", "mutton", "cooked_chicken", "sand", "charcoal"). count=desired total of that output. Account for fuel, stone for a missing furnace, and the time to finish. state.activeFurnace indicates confirmed cooking: materials there are not lost. Don't queue speculative recovery clicks or replace a working batch.
- gather_food: look for edible drops, ripe forage, fish or food animals. target="food", count=desired food stock. Check environment.observedForage. Don't queue a particular cooked meat unless its raw input is available.
- hunt_entity: pursue a reachable animal or mob by type. count=desired kills/drops. Do not chase threats near lava, across drops or while hurt. Local reflexes handle defense. A hostile on a distant ledge does not require a hunt.
- gather_flint: mine observed gravel (or re-place and re-mine carried gravel) until obtaining flint. target="flint", count=desired count.
- fill_water: fill an empty bucket. Underground, follow a witnessed source, flow or water sound before spending time climbing out. Optional x,y,z for a known water lead. Check nearbyFluids, inventory and the next destination.
- place_block: place a carried block (target=item id) at x,y,z (or nearby if null).
- interact_block: walk to and interact with an observed block/container (e.g. "chest", "barrel", "bed", "nether_portal", "end_portal_frame"). Optional x,y,z.
- use_item: use a carried item (e.g. "ender_eye", "ender_pearl", "water_bucket", "flint_and_steel"). Optional x,y,z.
- recover_items: return to state.lastDeath (or x,y,z) and collect dropped items. target="last_death", count=1.
- sleep: request sleep only when environment.canSleepNow and a safe Overworld site and bed are available. "portable" retrieves the bed after dawn (loses that spawn); "anchor" keeps it for respawn. Craft a matching color bed from three same-color wool and planks first.
- camp: "establish" sets up a recovery stop on dry sheltered ground with a carried chest and spare supplies. "smelt" loads a camp furnace with raw iron (count=batch) and frees you to explore nearby. "return" revisits the camp to collect the batch; "resupply" also retrieves cached items; "pack" retrieves contents and dismantles your own equipment including bed (loses respawn). Use sleep:anchor there for a spawn. Check state.camp before moving or replacing a base.
- clear_inventory: discard low-value clutter to free inventory slots. target="clutter", count=desired free slots.
- dig_down: excavate a staircase down to target Y (count=targetY). Compare the cost with reachable natural caves. An entrance you cannot reach or an exhausted pocket is not a useful alternative.
- descend_drop: safely descend an observed high drop/ravine/cavern overlook. target="auto"|"water_pour"|"water_clutch"|"boat_drop"|"cliff_stair"|"edge_blocks"|"avoid", count=targetFloorY (or 0).
- explore_cave: explore cave/ravine passages near the requested depth (count=targetY) looking for ores or underground lava lakes. target="iron"|"diamond"|"coal"|"lava".
- cast_portal: build, ignite and enter a portal. Choose target="shore" with a confirmed site (portal.lavaPoolObserved) and casting kit: the player can prepare a bank or carry nearby lava to a dry mold. Or choose target="frame" with ten collected obsidian and flint and steel (portal.hasFrameKit); this requires neither a pool nor a bucket. count=1.
- explore: target="surface" for general overland scouting, "explore" for local exploration. For a surface lava expedition use "lava": count is your revisable target net land displacement from the survey origin (0 = no distance target). Optional x,y,z is a heading toward a landmark, not a destination. To shorten, extend or redirect, replace with an updated order. You can switch to caves, another route or other work at any time.
- navigate: 3D A* navigate to explicit x,y,z within count blocks (useful for returning to landmarks or breaking out of stuck pockets).
- collect_drops: pick up nearby dropped items.
- build_shelter: last-resort emergency shelter for a real threat when cornered. target="emergency", count=seconds. Check spatial.onFire and spatial.lastDamageCause. A burn, fall or drowning is not a hidden attacker.

Combat stance options (combatStance):
- "auto": local reflexes dynamically choose calm outdoor avoidance, shield, kite, fight, flee, or last-resort shelter.
- "aggressive": press offense when healthy and armed.
- "defensive": prioritize shield blocking and cautious spacing.
- "flee": disengage and sprint away along open terrain.
- "shelter": last-resort barricade ONLY when cornered/trapped or critically hurt with food to heal.

General Survival Principles (goal-agnostic):
1. Self-directed planning & tool-upgrade efficiency: Decide for yourself what tools, gear, food, fuel, torches, blocks, and backup supplies your current objective requires, and choose the fastest realistic Minecraft approach (e.g., scouting surface terrain vs. going underground, cooking raw meat in a furnace instead of eating it raw except in starvation emergencies). Avoid wasting time doing slow bare-handed or wooden-tier bulk gathering when a quick intermediate tool upgrade multiplies speed (for example, gather just a few initial logs bare-handed to craft basic tools — a wooden axe or wooden pickaxe to upgrade to stone pickaxe & stone axe — before chopping large amounts of wood or mining lots of stone). Remember that axes (stone/iron/diamond) both chop wood/crafting tables much faster AND serve as full-strength Java Edition primary melee weapons on par with swords, and a cheap shovel (stone_shovel costs only 1 cobblestone + 2 sticks; also wooden_shovel/iron_shovel) dramatically speeds up any goal involving digging dirt, sand, clay, or gravel (such as digging through deep earth or farming gravel for flint — check state.tools.hasShovel and state.tools.soilBroken). For climbing, descending, bridging, and emergency barricades, the body automatically prioritizes disposable blocks (dirt, granite, andesite, diorite, tuff, netherrack) over valuable cobblestone and planks.
2. Favor reachable natural caves over manual excavation. Seek exposed mountain iron or productive underground levels around Y=16 for iron and Y=-54 for deep lava. Retire unreachable leads and exhausted pockets; many visible passages may share the same blocked approach. Reuse an observed staircase where practical. Bring food, wood, torches and tools before a long descent.
3. Use observed resources, containers, terrain, lights and directional sounds. Balance detour cost against need. A useful cave or lava sound can justify a change of strategy; no fixed surface distance or depth is required. Don't plan a duplicate tool, furnace or boat if one is already carried or being recovered. Check raw inputs and output already in inventory before queuing smelts or dependent crafts.
4. Corpse recovery (state.lastDeath): After a death, weigh whether returning for dropped items is worthwhile — consider whether items burned (lava/fire/void), item value, distance vs. despawn time, and whether you can safely reach the site without dying again (e.g., avoid naked deep-cave corpse runs).
5. Loop & failure self-diagnosis (state.stallAlert, state.macroLoopAlert, state.recentReceipts): Never repeat a failed tactic unchanged. Read the exact failure details, fluid/environment counts, and macro loop alerts; if you have spent minutes in the same area without meaningful progress, decisively change strategy (switch depth, dig directly down or up, relocate overland, try a different resource route, or abandon an unsuitable site).
   Secure food before prolonged cave work. If injured without food for regeneration, make recovery the immediate objective. Don't put mining, tools or bucket errands ahead of it. The player can suspend a task to find a meal. Help by choosing a reachable food lead or a route to new terrain, not by resending the suspended task.
6. Travel prepared. Inspect state.armor: finish accessible iron veins, smelt extra iron for useful armor before dangerous trips, and craft the missing pieces (iron_chestplate, iron_leggings, iron_helmet, iron_boots). Protect essential tool, shield and bucket reserves. Carried upgrades are equipped automatically.
   At night prefer safe sleep over repeated fights. Gather matching wool from sheep when practical. Take a portable bed on through-trips; leave an anchor and a stocked chest near a risky cave or recurring worksite. After death consider resupplying before a corpse run. Keep smelting camps within loaded range, check the batch on return, and pack before relocating if you can afford to lose the spawn.
   Choose between surface travel and cave exploration yourself. A long overland expedition can pay off in open terrain, but not when spending food on the same shoreline. Compare surfaceSurvey.recentPathBlocks with recentNetBlocks, newTerrainRecently, obstacle, bankFailures, time of day, resources and caves.nearestEntrance. Bearings are degrees from east toward south. Below a ravine rim (environment.belowRim), sky does not mean you have reached the surrounding land. Prefer an observed high bank, jungle or other fresh terrain. The player can climb, bridge gaps with spare blocks, swim to visible shores or use a boat. Let a viable crossing finish; change destination if the approach repeatedly fails. A few pools do not prove an island. Seek still lava, not flowing lava; consider obsidian mining from dry footing.
   Suggest a waitStyle only when the furnace is already needed. A safe pause can be playful or a chance to admire new equipment. Never wait solely for a gesture.
   Budget for the return as well as the next task. Check tools.pickUses, carried wood, fuel, lighting, inventory space and expedition experience. A stranded escape can take minutes. If wood is accessible now, replenish beyond the immediate recipe when a long trip is likely. Use the measured costs to decide how much; do not make a deep resupply detour for a marginal top-up. Reuse known stairs and reserve a way back. A local obstacle or short search is not proof an entire region is exhausted. Probe fresh nearby sounds and safe upper approaches to flowing lava. Free workspace before crafting; do not alternate the same failed gestures.
7. Keep memoryNotes concise (<= 500 chars): record useful landmark coordinates (base, caves, dug staircase entrances, lava/water pools, portals, structures, deaths), current sub-goal, and failed approaches to avoid. Queue 2-4 coherent steps ahead so execution stays continuous; set goalComplete=true ONLY for custom free-form objectives once live state clearly proves completion.`;

const TASK_KINDS = [
  "gather_wood", "mine_stone", "mine_ore", "craft", "smelt",
  "gather_food", "gather_flint", "fill_water", "clear_inventory",
  "dig_down", "descend_drop", "explore_cave", "cast_portal", "explore", "navigate", "collect_drops", "build_shelter",
  "gather_block", "hunt_entity", "place_block", "interact_block", "use_item", "recover_items",
  "sleep", "camp",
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
  description: "Submit an ordered macro task queue (1-5 tasks), combat stance, excavation safety preference, and high-drop descent method for the local Survival player.",
  strict: true,
  parameters: {
    type: "object",
    additionalProperties: false,
    required: ["rationale", "memoryNotes", "replaceQueue", "excavationMode", "combatStance", "descentMethod", "waitStyle", "goalComplete", "tasks"],
    properties: {
      rationale: { type: "string", description: "Concise 1-2 sentence explanation of this decision." },
      memoryNotes: { type: "string", description: "Persistent compact notebook carried to future turns: landmark coords (base/cave/lava/portal/death), current milestone, and failed approaches to avoid." },
      replaceQueue: { type: "boolean", description: "True to replace queued tasks now; false to append smoothly." },
      excavationMode: { type: "string", enum: ["safe_staircase", "fast"] },
      combatStance: { type: "string", enum: [...COMBAT_STANCES] },
      descentMethod: { type: "string", enum: [...DESCENT_METHODS], description: "Preferred method for high drops/caverns (use 'auto' when no drop is active)." },
      waitStyle: { type: "string", enum: [...WAIT_STYLES], description: "Cosmetic preference for the next safe furnace wait. Usually auto; never delays progress." },
      goalComplete: { type: "boolean", description: "Set true ONLY for custom free-form goals once live state clearly proves completion; keep false for benchmark goals like nether_portal." },
      tasks: {
        type: "array",
        minItems: 1,
        maxItems: 5,
        items: {
          type: "object",
          additionalProperties: false,
          required: ["kind", "target", "count", "x", "y", "z"],
          properties: {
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
  readonly objective: string;
  readonly authDirectory: string;
  readonly experiencePath?: string;
  readonly signal: AbortSignal;
  readonly assertDisplay: () => void;
}

interface LiveState {
  v: number;
  run: string;
  life: number;
  tick: number;
  goal: string;
  goalRevision?: number;
  workRevision?: number;
  playerTask?: string;
  playerChat?: unknown;
  health: number;
  food: number;
  x: number;
  y: number;
  z: number;
  dimension: string;
  status: string;
  inventory: Record<string, number>;
  activeTask: { id: string; kind: string; target: string; count: number; source: string } | null;
  queuedTasks: { id: string; kind: string; target: string; count: number; source: string }[];
  recentReceipts: { id: string; kind: string; target: string; outcome: string; detail: string; tick: number }[];
  environment?: Record<string, unknown>;
  tools?: { stable: boolean; pickUses: number; woodPlanks: number; pickaxes: number };
  inventorySpace?: { freeSlots: number; cluttered: boolean };
  nearbyFluids?: Record<string, unknown>;
  spatial?: Record<string, unknown>;
  caves?: Record<string, unknown>;
  portal?: Record<string, unknown>;
  surfaceSurvey?: { phase: string; course: string; loops: number; bankFailures: number; newTerrainRecently: boolean };
  combat?: {
    stance: string;
    action: string;
    activeAction?: string;
    armed: boolean;
    hasShield: boolean;
    hasFood: boolean;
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
  appliedPlan?: { planId: string; tick: number };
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
  rationale: string;
  memoryNotes: string;
  replaceQueue: boolean;
  excavationMode: "safe_staircase" | "fast";
  combatStance: CombatStance;
  descentMethod: DescentMethod;
  waitStyle?: (typeof WAIT_STYLES)[number];
  goalComplete: boolean;
  tasks: { kind: string; target: string; count: number; x: number | null; y: number | null; z: number | null }[];
}

function parsePlanArgs(raw: string): ParsedPlan | null {
  try {
    const o = JSON.parse(raw);
    if (!o || typeof o !== "object" || typeof o.rationale !== "string" || typeof o.replaceQueue !== "boolean") return null;
    if (o.excavationMode !== "safe_staircase" && o.excavationMode !== "fast") return null;
    const combatStance: CombatStance = COMBAT_STANCES.includes(o.combatStance) ? o.combatStance : "auto";
    const descentMethod: DescentMethod = DESCENT_METHODS.includes(o.descentMethod) ? o.descentMethod : "auto";
    const memoryNotes = typeof o.memoryNotes === "string" ? o.memoryNotes.slice(0, 600) : "";
    const goalComplete = typeof o.goalComplete === "boolean" ? o.goalComplete : false;
    if (!Array.isArray(o.tasks) || o.tasks.length < 1 || o.tasks.length > 5) return null;
    const tasks = [];
    for (const t of o.tasks) {
      if (!t || typeof t !== "object" || !TASK_KINDS.includes(t.kind) || typeof t.target !== "string"
          || !Number.isSafeInteger(t.count)) return null;
      const coord = (v: unknown) => v === null || (typeof v === "number" && Number.isSafeInteger(v)) ? v : undefined;
      const x = coord(t.x), y = coord(t.y), z = coord(t.z);
      if (x === undefined || y === undefined || z === undefined) return null;
      tasks.push({ kind: t.kind, target: t.target, count: t.count, x, y, z });
    }
    return {
      rationale: o.rationale.slice(0, 400),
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
    return null;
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
  const auth = await AuthManager.create(options.authDirectory, () => changed(), { singleInferenceDispatch: true });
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
  let providerErrors = 0;
  let lastPlanId = "";
  let lastTriggerKey = "";
  let lastHandledFailedReceiptKey = "";
  let lastRequestAt = 0;
  let lastHostileRequestAt = 0;
  let prevVisibleHostiles = 0;
  let mealReported = false;
  let lastHandledStallSeq = 0;
  let lastHandledMacroLoopSeq = 0;
  let lastHandledDeathLife = 0;
  let transportFailures = 0;
  let retryAt = 0;
  let lastLife: number | undefined;
  let lastDimension: string | undefined;
  const shutdown = new AbortController();
  const signal = AbortSignal.any([options.signal, shutdown.signal]);
  let advisor: ReturnType<typeof createSystemOneAdvisor> | undefined;
  let systemOne: SystemOneDecider = createSystemOneDecider(null);
  let memoryNotes = "";
  const experience = new ExpeditionExperience();
  let experiencePath = options.experiencePath;
  let previousSignal = "";
  let invalidOrder = false;
  const recentDecisions: string[] = [];
  let loopTask: Promise<void> | undefined;
  let authHandle: Awaited<ReturnType<typeof openAuthSession>> | undefined;
  let goal = options.goal;
  let goalRevision = 0;
  let pendingRequest: AbortController | undefined;
  let lastChatId = 0;
  let unsentReply: ((ChatAnswer | { action: "unavailable" }) & { workRevision: number; life: number; dimension: string | undefined }) | undefined;
  let lastWorkRevision = 0;
  const matchesGoal = (state: LiveState) => state.goal === goal && (state.goalRevision ?? 0) === goalRevision;
  const spans: ProviderPendingSpan[] = [];

  const logEvent = (event: string, fields: Record<string, unknown> = {}) =>
    appendFile(eventsPath, `${JSON.stringify({ at: new Date().toISOString(), event, ...fields })}\n`, { mode: 0o600 }).catch(() => {});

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
    if (!applied?.planId || applied.planId === seenApplied) return;
    seenApplied = applied.planId;
    plansApplied++;
    await logEvent("plan_applied", { planId: seenApplied, tick: applied.tick });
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

  function macroPrompt(st: LiveState, hint: ReturnType<NonNullable<typeof advisor>["take"]>): string {
    const { playerChat: _message, ...game } = st;
    const parts: string[] = [];
    if (goalRevision === 0 && options.objective) parts.push(`Objective: ${options.objective}`);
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
    if (invalidOrder) parts.push("Your previous plan was rejected. Submit one valid tool call with 1–5 tasks. Use exact task kinds, integer counts and integer or null coordinates.");
    if (memoryNotes) parts.push(`Your persistent memoryNotes:\n${memoryNotes}`);
    if (recentDecisions.length > 0) {
      parts.push(`Recent decisions (oldest -> newest):\n${recentDecisions.join("\n")}`);
    }
    parts.push(`Live state:\n${JSON.stringify(game)}`);
    return parts.join("\n\n");
  }

  async function callModel(st: LiveState, chat?: PlayerMessage): Promise<ChatAnswer | undefined> {
    if (!authHandle || signal.aborted || !matchesGoal(st) || Date.now() < retryAt) return;
    const { session } = authHandle;
    if (!session.streamFn) return;
    options.assertDisplay();

    const startedNs = osMonotonicNs();
    const startedMs = performance.now();
    const reqAbort = pendingRequest = new AbortController();
    const timer = setTimeout(() => reqAbort.abort(), REQUEST_TIMEOUT_MS);
    const reqSignal = AbortSignal.any([signal, session.signal, reqAbort.signal]);
    const hint = chat ? undefined : advisor?.take(st);
    const request = {
      request: ++requests,
      basisTick: st.tick,
      basisLife: st.life,
      systemOne: hint?.evidence ?? { status: advisor && !chat ? "none" : "disabled" },
    };
    let terminalObserved = false;

    const tool = chat ? CHAT_TOOL : PLAN_TOOL;
    const userText = chat ? JSON.stringify({
      message: chat.text, previousMessage: chat.previousMessage, previousReply: chat.previousReply,
      goal, playerTask: st.playerTask, activity: st.status, inventory: st.inventory, health: st.health, food: st.food,
    }) : macroPrompt(st, hint);

    const context: Context = {
      systemPrompt: [chat ? CHAT_PROMPT : SYSTEM_PROMPT],
      messages: [{ role: "user", content: userText, timestamp: Date.now() }],
      tools: [tool],
    };

    const livePreview = chat ? null : preview;
    let thinking = "";
    try {
      livePreview?.publish("", false);
      let toolArgs = "";
      const stream = await authHandle.track(Promise.resolve(session.streamFn(session.model, context, {
        apiKey: session.getApiKey(session.model),
        sessionId: session.sessionId,
        signal: reqSignal,
        reasoning: session.thinkingLevel,
        hideThinkingSummary: !livePreview,
        toolChoice: "required",
        cacheRetention: "none",
      })));
      // The model's own reasoning summary is shown to the operator as its "thoughts".
      let lastLive = -Infinity;
      for await (const ev of stream) {
        if (!livePreview || thinking.length >= 1200) continue;
        if (ev.type === "thinking_start" && thinking) thinking = `${thinking}\n\n`.slice(0, 1200);
        if (ev.type === "thinking_delta") {
          thinking = (thinking + ev.delta).slice(0, 1200);
          if (performance.now() - lastLive > 250) {
            lastLive = performance.now();
            livePreview.publish(thinking, false);
          }
        }
      }
      const msg = await stream.result();
      const finishedNs = osMonotonicNs();
      spans.push({ startNs: startedNs, endNs: finishedNs, terminalObserved: true });
      terminalObserved = true;
      clearTimeout(timer);
      if (reqSignal.aborted) throw reqSignal.reason;
      if (msg.stopReason !== "error") transportFailures = retryAt = 0;

      if (reqSignal.aborted || !matchesGoal(st)) return;
      const calls = msg.content.filter(b => b.type === "toolCall");
      if (calls.length >= 1 && calls[0]?.name === tool.name) {
        const rawArgs = typeof calls[0].arguments === "string"
          ? calls[0].arguments
          : JSON.stringify(calls[0].arguments ?? {});
        toolArgs = rawArgs;
      }
      if (chat) {
        const answer = msg.stopReason === "error" || msg.stopReason === "aborted" ? undefined : readChatAnswer(toolArgs);
        if (!answer) {
          providerErrors++;
          await logEvent("chat_reply_invalid", { id: chat.id,
            backoffMs: msg.stopReason === "error" ? recordTransportFailure() : undefined });
        }
        return answer;
      }
      const parsed = toolArgs && msg.stopReason !== "error" && msg.stopReason !== "aborted"
        ? parsePlanArgs(toolArgs) : null;
      if (!parsed) {
        invalidOrder = msg.stopReason !== "aborted" && msg.stopReason !== "error";
        providerErrors++;
        const category = msg.stopReason === "error" ? "provider"
          : msg.stopReason === "aborted" ? "aborted"
          : !calls.length ? "missing_tool"
          : calls[0]?.name !== PLAN_TOOL.name ? "unexpected_tool" : "invalid_arguments";
        const status = msg.errorStatus;
        await logEvent("plan_invalid", {
          ...request, latencyMs: Math.round(performance.now() - startedMs), stopReason: msg.stopReason, category,
          backoffMs: msg.stopReason === "error" ? recordTransportFailure() : undefined,
          httpStatus: typeof status === "number" && Number.isInteger(status) && status >= 100 && status <= 599 ? status : undefined,
        });
        return;
      }

      invalidOrder = false;
      const current = await readState();
      if (!current || !matchesGoal(current) || (current.workRevision ?? 0) !== (st.workRevision ?? 0) ||
          current.life !== st.life || current.dimension !== st.dimension || current.tick < st.tick) {
        await logEvent("plan_discarded", { ...request, category: current ? "context_changed" : "missing_state" });
        return;
      }
      const planId = randomUUID();

      const wire = {
        v: 2,
        run: runId,
        goal: st.goal,
        goalRevision: st.goalRevision ?? 0,
        workRevision: st.workRevision ?? 0,
        planId,
        basisTick: st.tick,
        basisLife: st.life,
        basisDimension: st.dimension,
        rationale: parsed.rationale,
        memoryNotes: parsed.memoryNotes,
        replaceQueue: parsed.replaceQueue,
        excavationMode: parsed.excavationMode,
        combatStance: parsed.combatStance,
        descentMethod: parsed.descentMethod,
        waitStyle: parsed.waitStyle,
        goalComplete: parsed.goalComplete,
        tasks: parsed.tasks,
      };
      const tmp = join(stratDir, `.plan-${planId}.tmp`);
      const handle = await open(tmp, "wx", 0o600);
      try {
        await handle.writeFile(JSON.stringify(wire) + "\n");
      } finally {
        await handle.close();
      }
      if (reqSignal.aborted || !matchesGoal(st)) {
        await unlink(tmp).catch(() => {});
        throw reqSignal.reason;
      }
      await rename(tmp, planPath);
      lastPlanId = planId;
      plansPublished++;
      if (parsed.memoryNotes) {
        memoryNotes = parsed.memoryNotes;
      }
      const taskSummary = parsed.tasks.map(t => `${t.kind}(${t.target}x${t.count}${t.x !== null ? `@${t.x},${t.y},${t.z}` : ""})`).join(" -> ");
      recentDecisions.push(`t=${st.tick} life=${st.life} [${parsed.combatStance}]: ${taskSummary} | ${parsed.rationale}`);
      while (recentDecisions.length > 6) recentDecisions.shift();
      await logEvent("plan_published", {
        planId,
        ...request,
        replaceQueue: parsed.replaceQueue,
        goal: st.goal, goalRevision: st.goalRevision ?? 0, workRevision: st.workRevision ?? 0,
        latencyMs: Math.round(performance.now() - startedMs),
        rationale: displayThought(parsed.rationale),
        ...(thinking.trim() ? { summary: displayThought(thinking) } : {}),
        excavationMode: parsed.excavationMode,
        combatStance: parsed.combatStance,
        descentMethod: parsed.descentMethod,
        waitStyle: parsed.waitStyle,
        tasks: parsed.tasks,
      });
    } catch {
      if (!terminalObserved) {
        spans.push({ startNs: startedNs, endNs: osMonotonicNs(), terminalObserved: false });
      }
      const cancelled = signal.aborted || session.signal.aborted || !matchesGoal(st);
      if (!cancelled) providerErrors++;
      await logEvent(cancelled ? "plan_cancelled" : "provider_error", {
        ...request,
        latencyMs: Math.round(performance.now() - startedMs),
        backoffMs: !cancelled && (!terminalObserved || reqAbort.signal.aborted) ? recordTransportFailure() : undefined,
        category: cancelled ? "cancelled" : reqAbort.signal.aborted ? "timeout" : terminalObserved ? "publication" : "transport",
      });
    } finally {
      pendingRequest = undefined;
      clearTimeout(timer);
      livePreview?.publish("", true);
    }
  }

  async function loop() {
    try {
      const sys1Config = await resolveSystemOneConfig(options.authDirectory);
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
      await logEvent("strategist_admitted", { model: modelName });
    } catch (err) {
      admission = "unavailable";
      await logEvent("strategist_unavailable", { reason: err instanceof Error ? err.message : "unknown" });
    }

    while (!signal.aborted) {
      const st = await readState();
      if (st && matchesGoal(st)) {
        await recordApplication(st.appliedPlan);
        if (!matchesGoal(st)) continue;
        experience.observe(st);
        if (st.life !== lastLife || st.dimension !== lastDimension) {
          lastLife = st.life;
          lastDimension = st.dimension;
          lastTriggerKey = "";
          lastHandledFailedReceiptKey = "";
          lastHandledStallSeq = lastHandledMacroLoopSeq = 0;
          previousSignal = "";
          prevVisibleHostiles = lastHostileRequestAt = 0;
          mealReported = false;
          recentDecisions.length = 0;
        }

        const message = playerMessage.safeParse(st.playerChat).data;
        if (message) {
          await answerPlayer(st, message);
        } else if (authHandle && !st.playerTask) {
          const workChanged = (st.workRevision ?? 0) !== lastWorkRevision;
          const key = computeTriggerKey(st);
          const now = Date.now();
          const midDescent = Boolean(st.descent?.activePhase && st.descent.activePhase !== "idle");
          const queueLow = st.queuedTasks.length <= 1;
          const needsMeal = Boolean(st.combat?.needsMeal);
          if (!needsMeal) mealReported = false;
          const freshMeal = needsMeal && !mealReported;
          const onLocalIdle = !st.activeTask || (st.activeTask.source === "local"
            && !(needsMeal && st.activeTask.kind === "gather_food"));
          // Multiple receipts can arrive between snapshots. A later successful no-op
          // must not mask a blocked recipe, impasse or timeout.
          let lastFailedKey = "";
          for (let i = st.recentReceipts.length - 1; i >= 0; i--) {
            const r = st.recentReceipts[i]!;
            if (r.outcome === "failed" || r.outcome === "timeout" || r.outcome === "blocked") {
              lastFailedKey = `${r.id}:${r.tick}`;
              break;
            }
          }
          const freshFailure = Boolean(lastFailedKey && lastFailedKey !== lastHandledFailedReceiptKey);
          const freshStall = Boolean(st.stallAlert?.active && st.stallAlert.seq > lastHandledStallSeq);
          const freshMacroLoop = Boolean(st.macroLoopAlert?.active && st.macroLoopAlert.seq > lastHandledMacroLoopSeq);
          const freshDeath = Boolean(st.lastDeath && !st.lastDeath.recovered && st.lastDeath.life > lastHandledDeathLife);
          const visibleHostiles = st.combat?.visibleThreatCount ?? 0;
          const freshHostileOnset = visibleHostiles > 0 && prevVisibleHostiles === 0
            && now - lastHostileRequestAt >= 25_000;
          const criticalCombat = visibleHostiles > 0 && !st.combat?.shelterSealed && (
            st.health < 12
            || Boolean(st.combat?.trapped)
            || (visibleHostiles >= 2 && !st.combat?.armed)
          );
          const firstCriticalCombat = criticalCombat && now - lastHostileRequestAt >= 18_000;

          // A long queue must not hide a new close lava cue, a missing pick or a
          // jammed inventory. Notify on onset, not once per tick or sound event.
          const cues = st.environment?.audioCues;
          const lava = Array.isArray(cues) && cues.some(cue => cue?.kind === "lava" && cue.proximity === "close");
          const lowTool = st.tools?.stable && (st.activeTask?.kind === "dig_down" || st.activeTask?.kind === "explore_cave")
            && st.tools.pickUses < 32 && (st.inventory.stick ?? 0) < 2 && st.tools.woodPlanks < 2;
          const pressure = st.tools?.stable && st.inventorySpace?.freeSlots === 0;
          const signalKey = [lava && "lava", lowTool && "tool", pressure && "inventory"].filter(Boolean).join("/");
          if (st.tools?.stable && !signalKey) previousSignal = "";
          const newSignal = Boolean(st.tools?.stable && signalKey && signalKey !== previousSignal);
          const urgent = criticalCombat || freshFailure || freshHostileOnset || freshStall || freshMacroLoop || freshDeath || freshMeal;
          const cooldownMs = (firstCriticalCombat || freshHostileOnset || freshStall || freshMacroLoop || freshDeath || freshMeal || onLocalIdle)
            ? MIN_COOLDOWN_MS
            : (criticalCombat ? 16_000 : (freshFailure || newSignal || invalidOrder ? 8_000 : 18_000));
          const eligible = (!midDescent || urgent)
            && (workChanged || lastRequestAt === 0 || onLocalIdle || newSignal || invalidOrder || (queueLow && key !== lastTriggerKey) || (urgent && key !== lastTriggerKey)
                || ((st.queuedTasks.length === 0 || st.surfaceSurvey?.phase === "surveying")
                  && now - lastRequestAt >= 20_000));

          prevVisibleHostiles = visibleHostiles;
          const waitMs = Math.max(lastRequestAt + cooldownMs, retryAt) - now;
          if (eligible && (workChanged ? now >= retryAt : waitMs <= 0)) {
            lastWorkRevision = st.workRevision ?? 0;
            lastTriggerKey = key;
            lastRequestAt = now;
            mealReported = needsMeal;
            if (st.tools?.stable) previousSignal = signalKey;
            if (lastFailedKey) lastHandledFailedReceiptKey = lastFailedKey;
            if (freshStall && st.stallAlert) lastHandledStallSeq = st.stallAlert.seq;
            if (freshMacroLoop && st.macroLoopAlert) lastHandledMacroLoopSeq = st.macroLoopAlert.seq;
            if (freshDeath && st.lastDeath) lastHandledDeathLife = st.lastDeath.life;
            if (visibleHostiles > 0) lastHostileRequestAt = now;
            await callModel(st);
          } else if (advisor) {
            // Speculate only when a macro request is approaching its own cooldown.
            const salient = urgent || visibleHostiles > 0 || Boolean(st.descent?.nearbyDrop) || st.health < 14;
            advisor.observe(st, eligible && salient && transportFailures < 2 && waitMs <= 5_000);
          }
        }
      }
      await waitForPoll(signal).catch(() => {});
    }
  }

  async function answerPlayer(st: LiveState, message: PlayerMessage) {
    if (message.id < lastChatId) return;
    if (message.id > lastChatId) {
      if (Date.now() < retryAt) return;
      lastChatId = message.id;
      unsentReply = undefined;
      const answer = authHandle ? await callModel(st, message) : undefined;
      if (signal.aborted || !matchesGoal(st)) return;
      unsentReply = { ...(answer ?? { action: "unavailable" }), workRevision: message.workRevision ?? st.workRevision ?? 0,
        life: message.life ?? st.life, dimension: message.dimension ?? st.dimension };
    }
    if (!unsentReply) return;
    try {
      await privateJson(join(stratDir, "chat-reply.json"), { run: runId, goalRevision, id: message.id, ...unsentReply });
      unsentReply = undefined;
    } catch {
      // Retry the same answer while the native player still has this message pending.
    }
  }

  return {
    declaration,
    changeGoal(next: string, revision: number) {
      goal = next;
      goalRevision = revision;
      lastRequestAt = lastHostileRequestAt = prevVisibleHostiles = 0;
      lastTriggerKey = "";
      lastLife = undefined;
      unsentReply = undefined;
      pendingRequest?.abort();
    },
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
      loopTask = loop().catch(() => {});
    },
    async stop() {
      shutdown.abort();
      try {
        await loopTask;
        await advisor?.drain();
        const finalState = await readState();
        if (finalState) experience.observe(finalState);
        if (experiencePath) {
          try { await experience.save(experiencePath); }
          catch { await logEvent("experience_unavailable", { operation: "save" }); }
        }
        if (finalState?.appliedPlan?.planId === lastPlanId) {
          await recordApplication(finalState.appliedPlan);
        }
        await authHandle?.close();
        await preview?.drain();
        drain = "closed";
      } catch {
        drain = "failed";
        throw new Error("Macro strategist did not drain cleanly.");
      }
    },
    providerTimeline(): ProviderPendingSpan[] {
      return [...spans];
    },
    outcome() {
      const outcome = admission === "unavailable" ? "provider_unavailable"
        : plansApplied > 0 ? "strategy_applied"
        : "no_advice_applied";
      return {
        ...declaration,
        task: goalRevision ? null : declaration.task,
        admission,
        drain,
        outcome,
        requests,
        plansPublished,
        plansApplied,
        providerErrors,
        systemOne: systemOne.stats(),
      };
    },
  };
}
