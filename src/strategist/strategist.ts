import { randomUUID } from "node:crypto";
import { appendFile, lstat, mkdir, open, readFile, rename, unlink } from "node:fs/promises";
import { basename, isAbsolute, join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import type { Context, Tool } from "@oh-my-pi/pi-ai";
import type { ProviderPendingSpan } from "../agent/pause-evidence.ts";
import { survivalModelIdentity, type SurvivalModelSelection } from "../shared/goals.ts";
import { privateJson } from "../minecraft/client.ts";
import { CHAT_PROMPT, CHAT_TOOL, playerMessage, readChatAnswer, type PlayerMessage, type ChatAnswer } from "./player-chat.ts";
import { osMonotonicNs } from "../agent/paths.ts";
import {
  createSystemOneDecider,
  resolveSystemOneConfig,
  type SystemOneDecider,
  type SystemOneDecision,
  type SystemOneInputState,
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
- mine_ore: navigate/dig safely to mine coal, iron, or diamond ore. target="coal"|"iron"|"diamond", count=desired total drops. Optional x,y,z.
- gather_block: mine ANY observed block type in Overworld/Nether/End (e.g. "obsidian", "gold_ore", "ancient_debris", "netherrack", "soul_sand", "sand", "clay", "sugar_cane", "glowstone", "quartz"). Optional x,y,z.
- craft: dynamically craft ANY vanilla Minecraft 1.21.4 item (automatically resolves intermediate planks/sticks/crafting_table and places/uses a crafting table for 3x3 recipes). target=vanilla item id, count=desired total count.
- smelt: place/use a furnace to smelt ANY vanilla smeltable item by input or output (e.g. "raw_iron", "raw_gold", "raw_meat", "sand", "charcoal"). count=desired total output.
- gather_food: harvest visible berries or hunt visible food animals. target="food", count=desired food count.
- hunt_entity: hunt or fight ANY visible animal or mob by type (e.g. "cow", "sheep", "blaze", "enderman", "skeleton", "piglin", "wither_skeleton"). count=desired kills/drops.
- gather_flint: mine observed gravel (or re-place and re-mine carried gravel) until obtaining flint. target="flint", count=desired count.
- fill_water: walk to observed still water and fill an empty bucket into a water_bucket. target="water", count=1.
- place_block: place a carried block (target=item id) at x,y,z (or nearby if null).
- interact_block: walk to and interact with an observed block/container (e.g. "chest", "barrel", "bed", "nether_portal", "end_portal_frame"). Optional x,y,z.
- use_item: use a carried item (e.g. "ender_eye", "ender_pearl", "water_bucket", "flint_and_steel"). Optional x,y,z.
- recover_items: return to state.lastDeath (or x,y,z) and collect dropped items. target="last_death", count=1.
- clear_inventory: discard low-value clutter to free inventory slots. target="clutter", count=desired free slots.
- dig_down: LAST-RESORT manual staircase down to target Y level (count=targetY) ONLY when no unexplored natural caves/ravines are available (caves.unvisitedFrontiers == 0 and no reachable caves.nearestEntrance). Never prefer manual digging over an open cave or ravine!
- descend_drop: safely descend an observed high drop/ravine/cavern overlook. target="auto"|"water_pour"|"water_clutch"|"boat_drop"|"cliff_stair"|"edge_blocks"|"avoid", count=targetFloorY (or 0).
- explore_cave: explore cave/ravine passages near the requested depth (count=targetY) looking for ores or underground lava lakes. target="iron"|"diamond"|"coal"|"lava".
- cast_portal: shore-cast a 10-obsidian Nether portal beside an observed lava pool using water_bucket + building blocks + flint_and_steel, then ignite and enter the Nether. target="shore", count=1.
- explore: explore terrain. Use target="surface" to deliberately scout overland (biomes, villages, animals, ravines, surface lava pools), or target="explore" for general local exploration. count=approximate duration/distance units.
- navigate: 3D A* navigate to explicit x,y,z within count blocks (useful for returning to landmarks or breaking out of stuck pockets).
- collect_drops: pick up nearby dropped items.
- build_shelter: last-resort emergency shelter when genuinely cornered/trapped or critically hurt with food to heal. target="emergency", count=seconds.

Combat stance options (combatStance):
- "auto": local reflexes dynamically choose calm outdoor avoidance, shield, kite, fight, flee, or last-resort shelter.
- "aggressive": press offense when healthy and armed.
- "defensive": prioritize shield blocking and cautious spacing.
- "flee": disengage and sprint away along open terrain.
- "shelter": last-resort barricade ONLY when cornered/trapped or critically hurt with food to heal.

General Survival Principles (goal-agnostic):
1. Self-directed planning & tool-upgrade efficiency: Decide for yourself what tools, gear, food, fuel, torches, blocks, and backup supplies your current objective requires, and choose the fastest realistic Minecraft approach (e.g., scouting surface terrain vs. going underground, cooking raw meat in a furnace instead of eating it raw except in starvation emergencies). Avoid wasting time doing slow bare-handed or wooden-tier bulk gathering when a quick intermediate tool upgrade multiplies speed (for example, gather just a few initial logs bare-handed to craft basic tools — a wooden axe or wooden pickaxe to upgrade to stone pickaxe & stone axe — before chopping large amounts of wood or mining lots of stone). Remember that axes (stone/iron/diamond) both chop wood/crafting tables much faster AND serve as full-strength Java Edition primary melee weapons on par with swords, and a cheap shovel (stone_shovel costs only 1 cobblestone + 2 sticks; also wooden_shovel/iron_shovel) dramatically speeds up any goal involving digging dirt, sand, clay, or gravel (such as digging through deep earth or farming gravel for flint — check state.tools.hasShovel and state.tools.soilBroken). For climbing, descending, bridging, and emergency barricades, the body automatically prioritizes disposable blocks (dirt, granite, andesite, diorite, tuff, netherrack) over valuable cobblestone and planks.
2. Natural caves FIRST — manual staircases are a LAST RESORT: Exploring existing natural caves and ravines (explore_cave + descend_drop for steep ledges) is MUCH faster, preserves pickaxe durability, and exposes exponentially more ores, water, and lava than manually digging tunnels through solid stone. NEVER choose dig_down when an unexplored natural cave or ravine is nearby (state.caves.unvisitedFrontiers > 0 or a reachable state.caves.nearestEntrance, especially ravineLike: true). After defending against or surviving a mob inside a cave or ravine, resume descending and exploring that natural cave/ravine instead of retreating to dig your own staircase! Only fall back to manual dig_down when no unexplored caves/ravines remain — and before doing so, stock up on surface supplies (wood, food, torches/fuel, durable/spare tools). When returning underground later, reuse a nearby state.caves.dugStaircases shaft rather than digging a new one from scratch.
3. Honest senses, exploration & opportunism: Use state.environment's render-distance vantage sightings (sightRangeBlocks), visibleContainers/nearestContainer (chests/barrels in villages, ruined portals, dungeons), observedCaveLights/nearestCaveLight (distant light inside dark caves — often lava!), audioCues (directional vanilla sound cues such as lava pops), and onIslandLikely (if surrounded by ocean, craft a boat to cross open water or explore underground). Whenever you spot ANY useful opportunistic resource along the way (loot chests, exposed ores, animals/crops, gravel, water with an empty bucket, ruined portals, villages), take advantage of it rather than walking past and hunting for it later. When you break into an open cave — especially with visible distant cave light or unvisited passages — explore it with explore_cave before blindly digging into solid stone.
4. Corpse recovery (state.lastDeath): After a death, weigh whether returning for dropped items is worthwhile — consider whether items burned (lava/fire/void), item value, distance vs. despawn time, and whether you can safely reach the site without dying again (e.g., avoid naked deep-cave corpse runs).
5. Loop & failure self-diagnosis (state.stallAlert, state.macroLoopAlert, state.recentReceipts): Never repeat a failed tactic unchanged. Read the exact failure details, fluid/environment counts, and macro loop alerts; if you have spent minutes in the same area without meaningful progress, decisively change strategy (switch depth, dig directly down or up, relocate overland, try a different resource route, or abandon an unsuitable site).
6. Realistic night & combat play: Outdoors at night, do not sit boxed in a field waiting for sunrise; stay armed/shielded, skirt around unnecessary fights, or disengage cleanly when outmatched.
7. Keep memoryNotes concise (<= 500 chars): record useful landmark coordinates (base, caves, dug staircase entrances, lava/water pools, portals, structures, deaths), current sub-goal, and failed approaches to avoid. Queue 2-4 coherent steps ahead so execution stays continuous; set goalComplete=true ONLY for custom free-form objectives once live state clearly proves completion.`;

const TASK_KINDS = [
  "gather_wood", "mine_stone", "mine_ore", "craft", "smelt",
  "gather_food", "gather_flint", "fill_water", "clear_inventory",
  "dig_down", "descend_drop", "explore_cave", "cast_portal", "explore", "navigate", "collect_drops", "build_shelter",
  "gather_block", "hunt_entity", "place_block", "interact_block", "use_item", "recover_items",
] as const;

const COMBAT_STANCES = ["auto", "aggressive", "defensive", "flee", "shelter"] as const;
type CombatStance = (typeof COMBAT_STANCES)[number];

const DESCENT_METHODS = [
  "auto", "water_pour", "water_clutch", "boat_drop", "cliff_stair", "edge_blocks", "avoid",
] as const;
type DescentMethod = (typeof DESCENT_METHODS)[number];

const PLAN_TOOL: Tool = {
  name: "submit_survival_plan",
  description: "Submit an ordered macro task queue (1-5 tasks), combat stance, excavation safety preference, and high-drop descent method for the local Survival player.",
  strict: true,
  parameters: {
    type: "object",
    additionalProperties: false,
    required: ["rationale", "memoryNotes", "replaceQueue", "excavationMode", "combatStance", "descentMethod", "goalComplete", "tasks"],
    properties: {
      rationale: { type: "string", description: "Concise 1-2 sentence explanation of this decision." },
      memoryNotes: { type: "string", description: "Persistent compact notebook carried to future turns: landmark coords (base/cave/lava/portal/death), current milestone, and failed approaches to avoid." },
      replaceQueue: { type: "boolean", description: "True to replace queued tasks now; false to append smoothly." },
      excavationMode: { type: "string", enum: ["safe_staircase", "fast"] },
      combatStance: { type: "string", enum: [...COMBAT_STANCES] },
      descentMethod: { type: "string", enum: [...DESCENT_METHODS], description: "Preferred method for high drops/caverns (use 'auto' when no drop is active)." },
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
  nearbyFluids?: Record<string, unknown>;
  spatial?: Record<string, unknown>;
  caves?: Record<string, unknown>;
  portal?: Record<string, unknown>;
  combat?: {
    stance: string;
    action: string;
    activeAction?: string;
    armed: boolean;
    hasShield: boolean;
    hasFood: boolean;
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

export function composeMacroStrategist(options: StrategistOptions) {
  const runId = basename(options.dir);
  const stratDir = join(options.dir, "strategist");
  const statePath = join(stratDir, "state.json");
  const planPath = join(stratDir, "plan.json");
  const eventsPath = join(stratDir, "events.jsonl");
  const modelName = survivalModelIdentity(options.model);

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
  let lastHandledStallSeq = 0;
  let lastHandledMacroLoopSeq = 0;
  let lastHandledDeathLife = 0;
  let lastSystemOneAt = 0;
  let lastSystemOneKey = "";
  let latestSystemOne: SystemOneDecision | null = null;
  let systemOne: SystemOneDecider = createSystemOneDecider(null);
  let memoryNotes = "";
  const recentDecisions: string[] = [];
  let loopTask: Promise<void> | undefined;
  let authHandle: Awaited<ReturnType<typeof openAuthSession>> | undefined;
  let stopped = false;
  let goal = options.goal;
  let goalRevision = 0;
  let pendingRequest: AbortController | undefined;
  let lastChatId = 0;
  let unsentReply: ChatAnswer | { action: "unavailable" } | undefined;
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
      threatBucket,
      trapped,
      sheltered,
      dropKey,
      stallKey,
      macroKey,
      deathKey,
      st.activeTask?.source === "local" ? "local" : "model",
      st.queuedTasks.length === 0 ? "empty" : "queued",
      lastReceipt ? `${lastReceipt.id}:${lastReceipt.outcome}` : "none",
    ]);
  }

  function macroPrompt(st: LiveState): string {
    const { playerChat: _message, ...game } = st;
    const parts: string[] = [];
    if (goalRevision === 0 && options.objective) parts.push(`Objective: ${options.objective}`);
    if (st.macroLoopAlert?.active || (latestSystemOne?.progressVerdict?.choice === "stuck_pivot_now"
        && (latestSystemOne.progressVerdict.confidence ?? 0) >= 0.65)) {
      parts.push(
        "MACRO STRATEGY REVIEW: Progress has stalled or repeated failures occurred in this area. " +
        "Step back from tactical retries, inspect the trajectory, fluid/environment diagnostics, and recent failure details, " +
        "and commit to a genuinely different strategic approach.",
      );
    }
    if (latestSystemOne && st.tick - latestSystemOne.atTick <= 400) {
      parts.push(`Fast System 1 tactical assessment (calibrated):\n${JSON.stringify(latestSystemOne)}`);
    }
    if (memoryNotes) parts.push(`Your persistent memoryNotes:\n${memoryNotes}`);
    if (recentDecisions.length > 0) {
      parts.push(`Recent decisions (oldest -> newest):\n${recentDecisions.join("\n")}`);
    }
    parts.push(`Live state:\n${JSON.stringify(game)}`);
    return parts.join("\n\n");
  }

  async function callModel(st: LiveState, chat?: PlayerMessage): Promise<ChatAnswer | undefined> {
    if (!authHandle || options.signal.aborted || stopped || !matchesGoal(st)) return;
    const { session } = authHandle;
    if (!session.streamFn) return;
    options.assertDisplay();

    const startedNs = osMonotonicNs();
    const startedMs = performance.now();
    const reqAbort = pendingRequest = new AbortController();
    const timer = setTimeout(() => reqAbort.abort(), REQUEST_TIMEOUT_MS);
    const reqSignal = AbortSignal.any([options.signal, session.signal, reqAbort.signal]);
    requests++;

    const tool = chat ? CHAT_TOOL : PLAN_TOOL;
    const userText = chat ? JSON.stringify({
      message: chat.text, previousMessage: chat.previousMessage, previousReply: chat.previousReply,
      goal, playerTask: st.playerTask, activity: st.status, inventory: st.inventory, health: st.health, food: st.food,
    }) : macroPrompt(st);

    const context: Context = {
      systemPrompt: [chat ? CHAT_PROMPT : SYSTEM_PROMPT],
      messages: [{ role: "user", content: userText, timestamp: Date.now() }],
      tools: [tool],
    };

    try {
      let toolArgs = "";
      const stream = await authHandle.track(Promise.resolve(session.streamFn(session.model, context, {
        apiKey: session.getApiKey(session.model),
        sessionId: session.sessionId,
        signal: reqSignal,
        reasoning: session.thinkingLevel,
        hideThinkingSummary: true,
        toolChoice: "required",
        cacheRetention: "none",
      })));
      for await (const _ev of stream) {
        // drain streaming events
      }
      const msg = await stream.result();
      const finishedNs = osMonotonicNs();
      spans.push({ startNs: startedNs, endNs: finishedNs, terminalObserved: true });

      if (reqSignal.aborted || !matchesGoal(st) || stopped) return;
      const calls = msg.content.filter(b => b.type === "toolCall");
      if (calls.length >= 1 && calls[0]?.name === tool.name) {
        const rawArgs = typeof calls[0].arguments === "string"
          ? calls[0].arguments
          : JSON.stringify(calls[0].arguments ?? {});
        toolArgs = rawArgs;
      }
      if (chat) {
        const answer = readChatAnswer(toolArgs);
        if (!answer) {
          providerErrors++;
          await logEvent("chat_reply_invalid", { id: chat.id });
        }
        return answer;
      }
      const parsed = toolArgs ? parsePlanArgs(toolArgs) : null;
      if (!parsed) {
        providerErrors++;
        await logEvent("plan_invalid", { latencyMs: Math.round(performance.now() - startedMs), stopReason: msg.stopReason });
        return;
      }

      const planId = randomUUID();
      if (parsed.memoryNotes) {
        memoryNotes = parsed.memoryNotes;
      }
      const taskSummary = parsed.tasks.map(t => `${t.kind}(${t.target}x${t.count}${t.x !== null ? `@${t.x},${t.y},${t.z}` : ""})`).join(" -> ");
      recentDecisions.push(`t=${st.tick} life=${st.life} [${parsed.combatStance}]: ${taskSummary} | ${parsed.rationale}`);
      while (recentDecisions.length > 6) recentDecisions.shift();

      const wire = {
        v: 2,
        run: runId,
        goal: st.goal,
        goalRevision: st.goalRevision ?? 0,
        workRevision: st.workRevision ?? 0,
        planId,
        basisTick: st.tick,
        rationale: parsed.rationale,
        memoryNotes: parsed.memoryNotes,
        replaceQueue: parsed.replaceQueue,
        excavationMode: parsed.excavationMode,
        combatStance: parsed.combatStance,
        descentMethod: parsed.descentMethod,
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
      if (reqSignal.aborted || stopped || !matchesGoal(st)) {
        await unlink(tmp).catch(() => {});
        return;
      }
      await rename(tmp, planPath);
      lastPlanId = planId;
      plansPublished++;
      await logEvent("plan_published", {
        planId,
        goal: st.goal, goalRevision: st.goalRevision ?? 0, workRevision: st.workRevision ?? 0,
        basisTick: st.tick,
        latencyMs: Math.round(performance.now() - startedMs),
        rationale: parsed.rationale,
        excavationMode: parsed.excavationMode,
        combatStance: parsed.combatStance,
        descentMethod: parsed.descentMethod,
        tasks: parsed.tasks,
      });
    } catch (err) {
      const finishedNs = osMonotonicNs();
      spans.push({ startNs: startedNs, endNs: finishedNs, terminalObserved: false });
      if (!reqSignal.aborted && !stopped) {
        providerErrors++;
        await logEvent("provider_error", {
          latencyMs: Math.round(performance.now() - startedMs),
          category: err instanceof Error ? err.name : "unknown",
        });
      }
    } finally {
      pendingRequest = undefined;
      clearTimeout(timer);
    }
  }

  async function loop() {
    try {
      const sys1Config = await resolveSystemOneConfig(options.authDirectory);
      systemOne = createSystemOneDecider(sys1Config);
      if (systemOne.enabled) {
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

    while (!options.signal.aborted && !stopped) {
      const st = await readState();
      if (st && matchesGoal(st)) {
        if (st.appliedPlan && st.appliedPlan.planId && st.appliedPlan.planId !== seenApplied) {
          seenApplied = st.appliedPlan.planId;
          plansApplied++;
          await logEvent("plan_applied", { planId: seenApplied, tick: st.appliedPlan.tick });
        }

        const message = playerMessage.safeParse(st.playerChat).data;
        if (message) {
          await answerPlayer(st, message);
        } else if (authHandle && !st.playerTask) {
          await considerPlan(st);
        }
      }
      await delay(POLL_MS, undefined, { signal: options.signal }).catch(() => {});
    }
  }

  async function answerPlayer(st: LiveState, message: PlayerMessage) {
    if (message.id < lastChatId) return;
    if (message.id > lastChatId) {
      lastChatId = message.id;
      unsentReply = undefined;
      const answer = authHandle ? await callModel(st, message) : undefined;
      if (options.signal.aborted || stopped || !matchesGoal(st)) return;
      unsentReply = answer ?? { action: "unavailable" };
    }
    if (!unsentReply) return;
    try {
      await privateJson(join(stratDir, "chat-reply.json"), { run: runId, goalRevision, id: message.id, ...unsentReply });
      unsentReply = undefined;
    } catch {
      // Retry the same answer while the native player still has this message pending.
    }
  }

  async function considerPlan(st: LiveState) {
    const workChanged = (st.workRevision ?? 0) !== lastWorkRevision;
    const key = computeTriggerKey(st);
    const now = Date.now();
    const midDescent = Boolean(st.descent?.activePhase && st.descent.activePhase !== "idle");
    const queueLow = st.queuedTasks.length <= 1;
    const onLocalIdle = !st.activeTask || st.activeTask.source === "local";
    const lastReceipt = st.recentReceipts.at(-1);
    const lastFailedKey = lastReceipt?.outcome === "failed" ? `${lastReceipt.id}:${lastReceipt.tick}` : "";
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

    // Fast System 1 (Jev) tactical check on salient events (~100-500ms, non-blocking fallback if unconfigured)
    const sys1Salient = visibleHostiles > 0 || freshFailure || freshStall || freshMacroLoop || freshDeath
      || Boolean(st.descent?.nearbyDrop) || st.health < 14;
    if (systemOne.enabled && sys1Salient && now - lastSystemOneAt >= 3_000 && key !== lastSystemOneKey) {
      lastSystemOneAt = now;
      lastSystemOneKey = key;
      const decision = await systemOne.decide(st as SystemOneInputState, options.signal);
      if (!matchesGoal(st)) return;
      if (decision) {
        latestSystemOne = decision;
        await logEvent("system1_decision", {
          tick: st.tick,
          latencyMs: decision.latencyMs,
          combatStance: decision.combatStance?.choice,
          combatConf: decision.combatStance?.confidence,
          corpseRun: decision.corpseRun?.choice,
          corpseConf: decision.corpseRun?.confidence,
          progressVerdict: decision.progressVerdict?.choice,
          progressConf: decision.progressVerdict?.confidence,
          descentChoice: decision.descentChoice?.choice,
          shouldInterruptProb: decision.shouldInterruptProb,
        });
      }
    }

    const sys1Interrupt = Boolean(
      latestSystemOne && st.tick - latestSystemOne.atTick <= 100 && (
        (latestSystemOne.shouldInterruptProb ?? 0) >= 0.72
        || (latestSystemOne.progressVerdict?.choice === "stuck_pivot_now"
            && (latestSystemOne.progressVerdict.confidence ?? 0) >= 0.65)
      ),
    );

    const urgent = criticalCombat || freshFailure || freshHostileOnset || freshStall || freshMacroLoop || freshDeath || sys1Interrupt;
    const cooldownMs = (firstCriticalCombat || freshHostileOnset || freshStall || freshMacroLoop || freshDeath || onLocalIdle)
      ? MIN_COOLDOWN_MS
      : (criticalCombat ? 16_000 : (freshFailure || sys1Interrupt ? 8_000 : 18_000));
    const shouldCall = (!midDescent || urgent)
      && (workChanged || now - lastRequestAt >= cooldownMs)
      && (workChanged || lastRequestAt === 0 || onLocalIdle || (queueLow && key !== lastTriggerKey) || (urgent && key !== lastTriggerKey)
          || (st.queuedTasks.length === 0 && now - lastRequestAt >= 20_000));

    prevVisibleHostiles = visibleHostiles;
    if (shouldCall) {
      lastWorkRevision = st.workRevision ?? 0;
      lastTriggerKey = key;
      lastRequestAt = now;
      if (lastFailedKey) lastHandledFailedReceiptKey = lastFailedKey;
      if (freshStall && st.stallAlert) lastHandledStallSeq = st.stallAlert.seq;
      if (freshMacroLoop && st.macroLoopAlert) lastHandledMacroLoopSeq = st.macroLoopAlert.seq;
      if (freshDeath && st.lastDeath) lastHandledDeathLife = st.lastDeath.life;
      if (visibleHostiles > 0) lastHostileRequestAt = now;
      await callModel(st);
    }
  }

  return {
    declaration,
    changeGoal(next: string, revision: number) {
      goal = next;
      goalRevision = revision;
      lastRequestAt = lastHostileRequestAt = prevVisibleHostiles = 0;
      lastTriggerKey = "";
      latestSystemOne = null;
      lastSystemOneAt = 0;
      lastSystemOneKey = "";
      unsentReply = undefined;
      pendingRequest?.abort();
    },
    async start() {
      await mkdir(stratDir, { recursive: true, mode: 0o700 });
      drain = "running";
      loopTask = loop().catch(() => {});
    },
    async stop() {
      stopped = true;
      pendingRequest?.abort();
      try {
        await loopTask;
        const finalState = await readState();
        if (finalState?.appliedPlan?.planId === lastPlanId && lastPlanId && lastPlanId !== seenApplied) {
          seenApplied = lastPlanId;
          plansApplied++;
        }
        await authHandle?.close();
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
