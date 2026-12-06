import { randomUUID } from "node:crypto";
import { appendFile, lstat, mkdir, open, readFile, rename, unlink } from "node:fs/promises";
import { basename, isAbsolute, join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import type { Context, Tool } from "@oh-my-pi/pi-ai";
import type { ProviderPendingSpan } from "../agent/pause-evidence.ts";
import { survivalModelIdentity, type SurvivalModelSelection } from "../shared/goals.ts";
import { osMonotonicNs } from "../agent/paths.ts";

const REQUEST_TIMEOUT_MS = 40_000;
const POLL_MS = 350;
const MIN_COOLDOWN_MS = 3_500;
const DISCOVERY_TIMEOUT_MS = 30_000;

const SYSTEM_PROMPT = `You are the stateful asynchronous commander for an autonomous Minecraft Survival player.
The local player handles continuous 3D A* pathfinding, smooth human-like movement and camera control, dynamic vanilla crafting/furnace/container GUI clicks, auto-eating, lava/drowning escape, shield blocking, and real-time combat reflexes. It NEVER pauses while you think.

Your job is high-level reasoning, spatial adaptation, memory, and recovery: inspect the live JSON state (goal, vitals, position, dimension, inventory, spatial compass summary & POIs, lastDeath corpse-run record, stallAlert diagnostics, active/queued tasks, recent outcomes, combat telemetry, and your own memoryNotes + recent decisions) and submit an ordered queue of 1 to 5 tasks plus combatStance, memoryNotes, and optional goalComplete via submit_survival_plan.

Available composable primitives & specialized skills:
- gather_wood: chop trees & pick up logs. target="logs", count=desired total logs (e.g. 4..8).
- mine_stone: mine stone/cobblestone (digs down through soil if needed). target="stone", count=desired total cobblestone (e.g. 14..24).
- mine_ore: navigate/dig safely to mine coal, iron, or diamond ore. target="coal"|"iron"|"diamond", count=desired total drops. Optional x,y,z for a listed ore.
- gather_block: mine ANY observed block type in Overworld/Nether/End (e.g. "obsidian", "gold_ore", "ancient_debris", "netherrack", "soul_sand", "sand", "clay", "sugar_cane", "glowstone", "quartz"). Optional x,y,z.
- craft: dynamically craft ANY official vanilla Minecraft 1.21.4 item (automatically resolves intermediate planks/sticks/blaze_powder/crafting_table and places/uses a crafting table for 3x3 recipes!). Examples: "crafting_table", "wooden_pickaxe", "stone_pickaxe", "stone_shovel", "stone_axe", "stone_sword", "furnace", "torch", "shield", "bucket", "flint_and_steel", "iron_pickaxe", "iron_sword", "iron_chestplate", "iron_helmet", "bow", "arrow", "bed", "boat", "diamond_pickaxe", "blaze_powder", "ender_eye", "brewing_stand", "golden_apple". count=desired total count.
- smelt: place/use furnace to smelt ANY vanilla smeltable item by input or output (e.g. "raw_iron", "raw_gold", "raw_meat", "beef", "porkchop", "sand", "glass", "charcoal", "ancient_debris"). count=desired total smelted output.
- gather_food: harvest visible berries or hunt visible food animals. target="food", count=desired food count.
- hunt_entity: hunt or fight ANY visible animal or mob (e.g. "cow", "sheep", "pig", "chicken", "blaze", "enderman", "skeleton", "spider", "piglin", "wither_skeleton"). count=desired kills/drops.
- gather_flint: mine observed gravel (or re-place & re-mine carried gravel) until obtaining flint. target="flint", count=1.
- fill_water: walk to observed still water and fill an empty bucket into water_bucket. target="water", count=1.
- place_block: place any carried block (target=item id, e.g. "cobblestone", "torch", "white_bed") at x,y,z (or nearby if null).
- interact_block: walk to and right-click an observed block or container (target="chest"|"barrel"|"bed"|"nether_portal"|"end_portal_frame"; automatically loots chests!). Optional x,y,z.
- use_item: use a carried item (target="ender_eye"|"ender_pearl"|"water_bucket"|"flint_and_steel"). Optional x,y,z block target.
- recover_items: corpse-run back to state.lastDeath (or x,y,z) and collect dropped items. target="last_death", count=1.
- clear_inventory: discard low-value clutter to free slots. target="clutter", count=desired free slots (e.g. 6).
- dig_down: dig a safe staircase to target Y level (count=targetY, e.g. 16 for iron or -54 for diamonds/lava).
- descend_drop: safely descend a high drop/ravine/cavern overlook. target="auto"|"water_pour"|"water_clutch"|"boat_drop"|"cliff_stair"|"edge_blocks"|"avoid", count=targetFloorY (or 0).
- explore_cave: scout surface for caves/ravines, explore deep passages for ores or underground lava lakes, and exit dead-ends. target="iron"|"diamond"|"coal"|"lava", count=target Y (e.g. 16 or -54).
- cast_portal: specialized real-time skill to shore-cast a 10-obsidian cornerless Nether portal beside an observed lava pool using water_bucket + cobblestone + flint_and_steel, then ignite and enter the Nether. target="shore", count=1.
- explore: explore terrain across Overworld/Nether/End to find resources, biomes, caves, structures, or lava pools. target="explore", count=20.
- navigate: 3D A* navigate to explicit x,y,z within count blocks (great for breaking out of bad pockets or returning to remembered landmarks!).
- collect_drops: pick up nearby dropped items.
- build_shelter: last-resort roofed emergency shelter when genuinely cornered/trapped or critically hurt with food to heal. target="emergency", count=seconds (e.g. 10).

Combat stance options (combatStance):
- "auto": local reflexes dynamically choose calm outdoor avoidance, shield, kite, fight, flee, or last-resort shelter.
- "aggressive": press offense when healthy and armed.
- "defensive": prioritize shield blocking and cautious spacing.
- "flee": disengage and sprint away along open terrain.
- "shelter": last-resort barricade ONLY when cornered/trapped or critically hurt with food to heal.

Strategic principles:
1. Progression & preparation:
   - For goal="nether_portal" (bucket + lava-pool shore-casting): wood -> crafting_table + wooden_pickaxe -> cobblestone (20+) -> stone_pickaxe (2) + stone_sword + furnace -> mine >= 5 iron_ore -> smelt raw_iron -> craft shield (1 iron + 6 planks, crucial against skeletons & creepers) + bucket (3 iron) + gather_flint + craft flint_and_steel (1 iron + 1 flint) -> fill_water -> find a lava pool (surface or deep cave via explore_cave target="lava" count=-54) -> cast_portal!
   - Cave readiness: always carry at least 4 logs (or 16 planks) and 2 stone/iron pickaxes before descending below y=55 so a broken pickaxe underground never forces a slow barehanded climb!
   - For general/free-form goals (e.g. armor, Nether fortress/blazes, End progression): plan coherent milestones using dynamic craft/smelt/gather_block/hunt_entity/interact_block/use_item and record key landmark coordinates (base, portal, caves, chests, fortress) in memoryNotes.
   - Only set goalComplete=true for free-form custom goals once the live state clearly shows the goal is fulfilled (benchmarked goals like nether_portal are verified programmatically).
2. Corpse-run decision (state.lastDeath): After respawning, inspect state.lastDeath (dist, despawnRemainingSec, cause, itemsBurnedLikely, worthScore, surfaceAccessible, needsPickaxeForUnderground, notableItems, recoveryRecommended). Queue recover_items ONLY when: (a) items did NOT burn (not lava/void/cactus), (b) worthScore >= 25 (don't run back for cheap wooden tools/dirt!), (c) close enough to reach before despawn, (d) reasonably accessible without dying again (do NOT attempt a deep underground cave/ravine corpse run while naked — craft a stone_pickaxe AND stone_sword first if time allows, or rebuild cleanly if despawn time is too tight).
3. Self-diagnosis & stall/loop recovery (state.stallAlert + state.spatial): Whenever state.stallAlert.active is true (or you notice in memoryNotes/recentDecisions that a tactic failed or looped), DO NOT repeat the same task unchanged! Read stallAlert.diagnosis and spatial.directions (e.g. "overhead_fluid_ceiling", "spatial_loop_trapped", "lava_rim_no_site") and decisively pivot: navigate 25-40 blocks in an open direction, switch cave/depth, abandon a bad lava pool, craft a missing tool/shovel, or change approach. Record what failed in memoryNotes.
4. Realistic night, combat & food preparation: Outdoors at night, do NOT box up in a field or hide until sunrise. Craft a shield + sword early, skirt around distant mobs, sprint behind cover if outnumbered, and cook raw meat in a furnace rather than eating it raw (raw meat is only for starvation emergencies). Hunt/forage food opportunistically when animals or berries are visible on the surface or when hungry/hurt (food <= 12 or health < 14) — do NOT stall for minutes looping explore/gather_food in an animal-free biome when you are healthy and still need iron/shield/portal kit!
5. Keep memoryNotes crisp (<= 500 chars): store important coordinates (portal, base, cave, lava, death), current sub-goal, and failed approaches to avoid. Queue 2-4 coherent steps ahead so execution stays continuous and fluid.`;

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
  readonly maxRuntimeMs: number;
  readonly assertDisplay: () => void;
}

interface LiveState {
  v: number;
  run: string;
  life: number;
  tick: number;
  goal: string;
  health: number;
  food: number;
  y: number;
  status: string;
  inventory: Record<string, number>;
  activeTask?: { id: string; kind: string; target: string; count: number; source: string };
  queuedTasks: { id: string; kind: string; target: string; count: number; source: string }[];
  recentReceipts: { id: string; kind: string; target: string; outcome: string; detail: string; tick: number }[];
  combat?: {
    stance: string;
    activeAction: string;
    armed: boolean;
    hasShield: boolean;
    shieldEquipped: boolean;
    trapped: boolean;
    inShelter: boolean;
    shelterSealed: boolean;
    visibleThreatCount: number;
    occludedThreatCount: number;
    threats: { kind: string; dist: number; occluded: boolean }[];
  };
  appliedPlan?: { planId: string; tick: number };
  descent?: {
    nearbyDrop: boolean;
    dropDepth: number;
    floorObserved: boolean;
    landingSurface: string;
    landingY: number;
    landingLava: boolean;
    landingHostiles: number;
    recommendedMethod: string;
    activeMethod: string;
    activePhase: string;
  };
  lastDeath?: {
    life: number;
    x: number;
    y: number;
    z: number;
    dist: number;
    cause: string;
    itemsBurnedLikely: boolean;
    worthScore: number;
    recovered: boolean;
    recoveryRecommended: boolean;
  };
  stallAlert?: {
    active: boolean;
    seq: number;
    durationSec: number;
    diagnosis: string;
    loopDetected: boolean;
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
      maxRuntimeMs: options.maxRuntimeMs,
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
  let lastHandledDeathLife = 0;
  let memoryNotes = "";
  const recentDecisions: string[] = [];
  let loopTask: Promise<void> | undefined;
  let authHandle: Awaited<ReturnType<typeof openAuthSession>> | undefined;
  let stopped = false;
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
      deathKey,
      st.queuedTasks.length === 0 ? "empty" : "queued",
      lastReceipt ? `${lastReceipt.id}:${lastReceipt.outcome}` : "none",
    ]);
  }

  async function callModel(st: LiveState): Promise<void> {
    if (!authHandle || options.signal.aborted || stopped) return;
    const { session } = authHandle;
    if (!session.streamFn) return;
    options.assertDisplay();

    const startedNs = osMonotonicNs();
    const startedMs = performance.now();
    const reqAbort = new AbortController();
    const timer = setTimeout(() => reqAbort.abort(), REQUEST_TIMEOUT_MS);
    const reqSignal = AbortSignal.any([options.signal, session.signal, reqAbort.signal]);
    requests++;

    const parts: string[] = [];
    if (options.objective) parts.push(`Objective: ${options.objective}`);
    if (memoryNotes) parts.push(`Your persistent memoryNotes:\n${memoryNotes}`);
    if (recentDecisions.length > 0) {
      parts.push(`Recent decisions (oldest -> newest):\n${recentDecisions.join("\n")}`);
    }
    parts.push(`Live state:\n${JSON.stringify(st)}`);
    const userText = parts.join("\n\n");

    const context: Context = {
      systemPrompt: [SYSTEM_PROMPT],
      messages: [{ role: "user", content: userText, timestamp: Date.now() }],
      tools: [PLAN_TOOL],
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

      const calls = msg.content.filter(b => b.type === "toolCall");
      if (calls.length >= 1 && calls[0]?.name === PLAN_TOOL.name) {
        const rawArgs = typeof calls[0].arguments === "string"
          ? calls[0].arguments
          : JSON.stringify(calls[0].arguments ?? {});
        toolArgs = rawArgs;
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
      if (options.signal.aborted || stopped) {
        await unlink(tmp).catch(() => {});
        return;
      }
      await rename(tmp, planPath);
      lastPlanId = planId;
      plansPublished++;
      await logEvent("plan_published", {
        planId,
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
      clearTimeout(timer);
    }
  }

  async function loop() {
    try {
      authHandle = await openAuthSession(options);
      admission = "admitted";
      await logEvent("strategist_admitted", { model: modelName });
    } catch (err) {
      admission = "unavailable";
      await logEvent("strategist_unavailable", { reason: err instanceof Error ? err.message : "unknown" });
      return;
    }

    while (!options.signal.aborted && !stopped) {
      const st = await readState();
      if (st) {
        if (st.appliedPlan && st.appliedPlan.planId && st.appliedPlan.planId !== seenApplied) {
          seenApplied = st.appliedPlan.planId;
          plansApplied++;
          await logEvent("plan_applied", { planId: seenApplied, tick: st.appliedPlan.tick });
        }

        const key = computeTriggerKey(st);
        const now = Date.now();
        const midDescent = Boolean(st.descent?.activePhase && st.descent.activePhase !== "idle");
        const queueLow = st.queuedTasks.length <= 1;
        const lastReceipt = st.recentReceipts.at(-1);
        const lastFailedKey = lastReceipt?.outcome === "failed" ? `${lastReceipt.id}:${lastReceipt.tick}` : "";
        const freshFailure = Boolean(lastFailedKey && lastFailedKey !== lastHandledFailedReceiptKey);
        const freshStall = Boolean(st.stallAlert?.active && st.stallAlert.seq > lastHandledStallSeq);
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
        const urgent = criticalCombat || freshFailure || freshHostileOnset || freshStall || freshDeath;
        const cooldownMs = (firstCriticalCombat || freshHostileOnset || freshStall || freshDeath)
          ? MIN_COOLDOWN_MS
          : (criticalCombat ? 16_000 : (freshFailure ? 8_000 : 18_000));
        const shouldCall = (!midDescent || urgent)
          && now - lastRequestAt >= cooldownMs
          && (requests === 0 || (queueLow && key !== lastTriggerKey) || (urgent && key !== lastTriggerKey)
              || (st.queuedTasks.length === 0 && now - lastRequestAt >= 25_000));

        prevVisibleHostiles = visibleHostiles;
        if (shouldCall) {
          lastTriggerKey = key;
          lastRequestAt = now;
          if (lastFailedKey) lastHandledFailedReceiptKey = lastFailedKey;
          if (freshStall && st.stallAlert) lastHandledStallSeq = st.stallAlert.seq;
          if (freshDeath && st.lastDeath) lastHandledDeathLife = st.lastDeath.life;
          if (visibleHostiles > 0) lastHostileRequestAt = now;
          await callModel(st);
        }
      }
      await delay(POLL_MS, undefined, { signal: options.signal }).catch(() => {});
    }
  }

  return {
    declaration,
    async start() {
      await mkdir(stratDir, { recursive: true, mode: 0o700 });
      drain = "running";
      loopTask = loop().catch(() => {});
    },
    async stop() {
      stopped = true;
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
        admission,
        drain,
        outcome,
        requests,
        plansPublished,
        plansApplied,
        providerErrors,
      };
    },
  };
}
