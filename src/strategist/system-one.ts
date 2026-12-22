import { constants } from "node:fs";
import { open } from "node:fs/promises";
import { join } from "node:path";
import { SURVIVAL_AGENT_GOALS } from "../shared/goals.ts";
import { displayThought } from "./thought-text.ts";

const DEFAULT_API_URL = "https://api.typesafe.ai/v1/systemone";
const DEFAULT_MODEL = "jev-latest";
const REQUEST_TIMEOUT_MS = 5_000;

export type SystemOneChoiceQuestion = {
  type: "choice";
  instructions: string;
  criteria: Record<string, string>;
};

export type SystemOneNoulQuestion = {
  type: "noul";
  instructions: string;
};

export type SystemOneQuestion = SystemOneChoiceQuestion | SystemOneNoulQuestion;

export interface SystemOneChoiceAnswer {
  choice: string;
  confidence: number;
  probabilities: Record<string, number>;
}

export interface SystemOneDecision {
  atTick: number;
  latencyMs: number;
  combatStance?: SystemOneChoiceAnswer;
  corpseRun?: SystemOneChoiceAnswer;
  progressVerdict?: SystemOneChoiceAnswer;
  descentChoice?: SystemOneChoiceAnswer;
  shouldInterruptProb?: number;
}

export interface SystemOneInputState {
  tick: number;
  life: number;
  goal: string;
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
    shieldEquipped?: boolean;
    armor?: number;
    armed: boolean;
    hasShield: boolean;
    hasFood: boolean;
    trapped: boolean;
    inShelter: boolean;
    shelterSealed: boolean;
    visibleThreatCount: number;
    occludedThreatCount: number;
    incomingArrow: boolean;
    threats: { kind: string; dist: number; occluded: boolean; swelling?: boolean; drawing?: boolean }[];
  };
  descent?: {
    nearbyDrop: boolean;
    dropDepth: number;
    floorObserved: boolean;
    landingSurface: string;
    landingY?: number;
    landingLava: boolean;
    landingHazard: boolean;
    landingHostiles: number;
    hasCliffWall: boolean;
    hasSteppedShelf: boolean;
    recommendedMethod: string;
    activePhase: string;
    gear?: { waterBucket?: boolean; boat?: boolean; pickaxe?: boolean; scaffolds?: number };
  };
  lastDeath?: {
    life: number;
    dist: number;
    despawnRemainingSec: number;
    cause: string;
    itemsBurnedLikely: boolean;
    worthScore: number;
    surfaceAccessible: boolean;
    recovered: boolean;
    sameDimension?: boolean;
    needsPickaxeForUnderground: boolean;
    notableItems: string[];
  };
  stallAlert?: { active: boolean; seq: number; durationSec: number; diagnosis: string; loopDetected: boolean };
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

export interface SystemOneConfig {
  apiKey: string;
  apiUrl: string;
  model: string;
  proxy?: string;
  fetchFn?: typeof fetch;
}

export function parseApiKeyText(raw: string): string | null {
  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const eq = trimmed.indexOf("=");
    if (eq > 0 && trimmed.slice(0, eq).trim() === "TYPESAFE_API_KEY") {
      const val = trimmed.slice(eq + 1).trim().replace(/^["']|["']$/g, "");
      if (val) return val;
      continue;
    }
    return trimmed.replace(/^["']|["']$/g, "");
  }
  return null;
}

export async function resolveSystemOneConfig(authDirectory: string): Promise<SystemOneConfig | null> {
  let apiKey = process.env.TYPESAFE_API_KEY?.trim() || null;
  if (!apiKey) {
    let file;
    try {
      file = await open(join(authDirectory, "typesafe-api-key.txt"), constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
      const info = await file.stat();
      if (!info.isFile() || info.uid !== process.getuid?.() || info.nlink !== 1 || (info.mode & 0o077) !== 0 || info.size > 4096) return null;
      apiKey = parseApiKeyText(await file.readFile("utf8"));
    } catch {
      return null;
    } finally { await file?.close(); }
  }
  if (!apiKey) return null;

  const apiUrl = (process.env.TYPESAFE_API_URL?.trim() || DEFAULT_API_URL).replace(/\/+$/, "");
  const model = process.env.TYPESAFE_JEV_MODEL?.trim() || DEFAULT_MODEL;
  const isLocal = /^https?:\/\/(?:127\.0\.0\.1|localhost|\[::1\])(?::\d+)?(?:\/|$)/i.test(apiUrl);
  const proxy = isLocal
    ? undefined
    : (process.env.HTTPS_PROXY || process.env.https_proxy || process.env.HTTP_PROXY || process.env.http_proxy || undefined);
  return { apiKey, apiUrl, model, proxy };
}

export function buildSystemOneQuestions(st: SystemOneInputState): Record<string, SystemOneQuestion> {
  const questions: Record<string, SystemOneQuestion> = {};
  const hostiles = (st.combat?.visibleThreatCount ?? 0) + (st.combat?.occludedThreatCount ?? 0);

  if (hostiles > 0 || st.health < 14) {
    questions.combatStance = {
      type: "choice",
      instructions: "Choose the most sensible human-like combat stance for this live Minecraft Survival situation.",
      criteria: {
        auto: "Balanced local combat reflexes (calm avoidance, kite, shield, and melee when appropriate).",
        aggressive: "Press melee attack because player is healthy, well-armed, and threats are manageable.",
        defensive: "Prioritize shield blocking, cautious spacing, and kiting against ranged or multi-mob pressure.",
        flee: "Disengage and sprint away along open terrain because fight is unfavorable or unnecessary outdoors.",
        shelter: "Last-resort emergency burrow/cover ONLY when genuinely cornered or critically hurt with food to heal.",
      },
    };
  }

  if (st.lastDeath && !st.lastDeath.recovered && st.lastDeath.sameDimension !== false
      && st.lastDeath.despawnRemainingSec > 0) {
    questions.corpseRun = {
      type: "choice",
      instructions: "Decide whether returning to the last death location to recover dropped items is worthwhile and safe.",
      criteria: {
        recover_now: "Items are unburned, valuable, nearby, reachable before despawn, and safe to grab right now.",
        gear_up_first: "Items are valuable and unburned with time remaining, but player should craft basic tool/weapon before entering danger.",
        abandon_and_rebuild: "Items likely burned, are low value, too far/deep, or too risky; faster and smarter to rebuild.",
      },
    };
  }

  if (st.stallAlert?.active || st.macroLoopAlert?.active || st.recentReceipts.at(-1)?.outcome === "failed") {
    questions.progressVerdict = {
      type: "choice",
      instructions: "Judge whether the player is genuinely making progress or stuck/looping and needs a different strategy.",
      criteria: {
        making_progress: "Player is steadily advancing toward useful resources, depth, or milestones.",
        minor_detour: "Brief local obstacle or normal preparation; current approach can continue.",
        stuck_pivot_now: "Player is looping, repeating failed actions, or wasting minutes in a bad pocket and must pivot strategy.",
      },
    };
  }

  if (st.descent?.nearbyDrop) {
    questions.descentChoice = {
      type: "choice",
      instructions: "Choose the safest descent method for the observed drop without stranding the player's sole water bucket.",
      criteria: {
        auto: "Use default safe descent evaluation.",
        water_clutch: "Floor is clearly observed dry solid ground with no lava/hostile swarm; drop and immediately reclaim water.",
        cliff_stair: "Carve a covered staircase along the cliff wall (safest when floor is dark/unseen or carrying only one water bucket).",
        edge_blocks: "Step down gradually using scaffold blocks.",
        water_pour: "Pour a waterfall from the ledge (only when carrying a spare water bucket or water refill is trivial).",
        avoid: "Refuse the drop because of lava, lethal hazard, or hostile swarm at low health.",
      },
    };
  }

  questions.shouldInterrupt = {
    type: "noul",
    instructions: "Should the high-level planner immediately interrupt the current task queue to replan (yes if stuck, looping, facing urgent danger, or after a major failure/death; no if executing smoothly)?",
  };

  return questions;
}

function compactStateForSystemOne(st: SystemOneInputState) {
  return {
    tick: st.tick,
    life: st.life,
    goal: st.goal,
    health: st.health,
    food: st.food,
    pos: [Math.round(st.x), Math.round(st.y), Math.round(st.z)],
    dimension: st.dimension,
    status: st.status,
    environment: st.environment,
    nearbyFluids: st.nearbyFluids,
    spatial: st.spatial,
    caves: st.caves,
    portal: st.portal,
    inventory: st.inventory,
    activeTask: st.activeTask,
    queuedCount: st.queuedTasks.length,
    recentReceipts: st.recentReceipts.slice(-5),
    combat: st.combat,
    descent: st.descent,
    lastDeath: st.lastDeath,
    stallAlert: st.stallAlert,
    macroLoopAlert: st.macroLoopAlert,
  };
}

// Build a separate, bounded view for the immediate-work question. Actor
// snapshots also contain identifiers, free-form goals and provider-derived
// text. Neither unknown fields nor arbitrary nested objects are portable.
type Row = Record<string, unknown>;
type Project = (input: unknown) => unknown;
const measurement = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v) && Math.abs(v) <= 2_147_483_647;
const record = (v: unknown): Row => v && typeof v === "object" && !Array.isArray(v) ? v as Row : {};
const code = (v: unknown) => typeof v === "string" && /^(?:minecraft:)?[a-z][a-z0-9_]{0,63}$/i.test(v)
  && displayThought(v) !== "[redacted]" && !/(?:secret|token|password|credential|api_?key|private|hidden|(?:^|_)seed$|^constructor$)/i.test(v)
  ? v : undefined;
const list = (project: Project, limit = 8, tail = false): Project => v => Array.isArray(v)
  ? (tail ? v.slice(-limit) : v.slice(0, limit)).map(project).filter(x => x !== undefined) : undefined;

function view(values = "", codes = "", children: Record<string, Project> = {}) {
  const scalars = values.split(" ").filter(Boolean);
  const names = codes.split(" ").filter(Boolean);
  const nested = Object.entries(children);
  return (v: unknown): Row | undefined => {
    if (!v || typeof v !== "object" || Array.isArray(v)) return;
    const row = record(v), out: Row = {};
    for (const key of scalars) if (measurement(row[key]) || typeof row[key] === "boolean") out[key] = row[key];
    for (const key of names) out[key] = code(row[key]);
    for (const [key, project] of nested) if (Object.hasOwn(row, key)) out[key] = project(row[key]);
    return out;
  };
}

function stock(input: unknown) {
  const out: Record<string, number> = Object.create(null);
  const row = record(input);
  let scanned = 0;
  for (const key in row) {
    if (++scanned > 64) break;
    if (Object.hasOwn(row, key) && code(key) && measurement(row[key]) && Number.isInteger(row[key]) && row[key] > 0)
      out[key] = row[key];
  }
  return out;
}

const location = view("x y z ageTicks dist distance heightChange");
const point: Project = v => Array.isArray(v)
  ? v.length === 3 && v.every(measurement) ? [...v] : undefined : location(v);
const work = view("count knownEmpty eligible ready tick workTicks workStallTicks lastAdvanceTick",
  "kind source outcome reasonCode when lastAdvance", { pos: point });
function projectedWork(input: unknown) {
  const result = work(input);
  // Journey purposes and waypoint labels are free-form model text.
  if (result && result.kind !== "navigate" && result.kind !== "explore") result.target = code(record(input).target);
  return result;
}
const landmark = view("x y z dist ageTicks eye needsRecheck previouslySeenStill", "kind block");
const contact = view("x y z dist distance count melee perched reachable equippedToTrade", "target item");
const deposit = view("pickUses", "", { sites: list(view("dist dy seen steps ageTicks", "access", { pos: point })) });
const price = view("ready validSite canPrepare inProgress supports needSupports needSources reachableLava needObsidian relocate",
  "method", { anchor: point });
const effect = view("sequence ready raw served lastServedAt restored needed needsProcurement retired workspace count cursor moved collected",
  "phase item operation", { site: point, bed: point, outstanding: list(view("count", "item phase", { site: point })) });
const death = view("life x y z dist ageSec despawnRemainingSec sameDimension itemsBurnedLikely worthScore surfaceAccessible recovered partial needsPickaxeForUnderground recoveryRecommended",
  "cause dimension", { missingItems: stock, notableItems: list(code, 24) });
const world = view("tick life visit health maxHealth food timeOfDay endVisited creditsSeen safeExcavation combatFlowActive", "", {
  inventory: stock, inventorySpace: view("usedSlots freeSlots cluttered", "", { discardCandidates: list(code) }),
  armor: view("protection ironReserve ironTarget ironNeeded", "nextUpgrade nextCraft", { worn: view("", "feet legs chest head") }),
  tools: view("stable pickaxes pickUses woodPlanks hasShovel hasAxe soilBroken"),
  activeTask: projectedWork, queuedTasks: list(projectedWork, 12), recentReceipts: list(projectedWork, 8, true),
  fieldWork: list(projectedWork, 3), onEnd: list(view("eligible ready", "when", { next: projectedWork }), 3),
  lastBranch: view("tick", "result"), modelOrders: list(view("", "status"), 12),
  effort: view("workTicks workStallTicks regionStallTicks ownerTicks safetyTicks bodyStallTicks lastAdvanceTick", "owner workKind lastAdvance"),
  effects: view("sequence", "", { inventory: effect, meal: effect, camp: effect, furnace: effect }),
  activeFurnace: view("x y z remainingSec"), camp: view("active overworld checkOutputInTicks", "",
    { bed: point, chest: point, furnace: point, lastSeenSupplies: stock }),
  environment: view("rememberedLogs logInReach visibleStone visibleWater visibleLava visibleGravel visibleBerries observedForage visibleHostiles visibleFoodAnimals visibleDrops nearbyTables nearbyFurnaces visibleContainers onSurface belowRim skyLight onIslandLikely canSleepNow sightRangeBlocks observedCaveLights",
    "biome timePhase", {
      logLead: location, nearestContainer: location, nearestCaveLight: location, calmEnderman: contact,
      nearbyPiglins: list(contact), nearbyDrops: list(contact), audioCues: list(view("ageSec", "kind dir proximity"), 6),
      ores: view("", "", { iron: list(location, 3), diamond: list(location, 3), coal: list(location, 3) }),
      oreDeposits: view("", "", { iron: deposit, diamond: deposit, coal: deposit }),
      outlook: view("lastOpenX lastOpenY lastOpenZ blocksFromView", "", { sightLines: view("N NE E SE S SW W NW") }),
    }),
  spatial: view("skyLight blockLight underSky inWater inLava onFire damageAgeTicks", "biome lastDamageCause", {
    directions: view("", "N E S W up down"), notablePOIs: list(landmark, 24),
    visibleEntities: list(v => typeof v === "string" && /^[a-z_]+@\d{1,3}m$/.test(v) && code(v.split("@")[0]) ? v : undefined),
  }),
  nearbyFluids: view("stillLavaCount flowingLavaCount stillWaterCount flowingWaterCount waterSoundAgeSec", "waterSoundDirection",
    { nearestStillLava: location, nearestStillWater: location }),
  caves: view("inCave unexploredEntrances unvisitedFrontiers deepestSeenY exhaustedCaves", "mode", {
    nearestEntrance: view("x y z dist ageTicks ravineLike minSeenY"),
    dugStaircases: list(view("depthDrop distToEntry distToDeepest", "", { entry: point, deepest: point })),
  }),
  travelLeads: view("", "", { nearest: list(landmark, 40),
    masonry: view("blocksSeen", "", { lowest: location, highest: location, clearAbove: location, lastBlaze: location }),
    waterBanks: list(view("ageTicks dist needsRecheck", "", { source: point, stand: point })),
  }),
  resourceExpedition: view("cutsWithoutView bearingDegrees netBlocks creditedBlocks bestNetBlocks targetBlocks biomeChanges",
    "phase terrain startBiome previousBiome"),
  surfaceSurvey: view("netBlocks targetBlocks distanceWalked bestNetBlocks activeSeconds secondsWithoutGain sectorsVisited newTerrainRecently bearingDegrees blockedBearings courseBearingDegrees recentNetBlocks recentPathBlocks loops bankFailures escapeAttempts",
    "phase course obstacle"),
  portal: view("active committed hasFrameKit frameBlocks ignited hasKit hasBucket hasWaterBucket hasFlint hasFlintAndSteel lavaPoolObserved assessedAt carriedSupports",
    "stage", { casting: price, frame: price, lavaLead: view("available estimatedTicks tried sources alternatives", "method", { viewpoint: point }) }),
  eyes: view("descended nextThrowTick", "", { lastFlightSighting: location, estimatedStronghold: location,
    bearings: list(view("x z bearingDegrees observedBlocks", "direction")), emptyFrames: list(point, 12), filledFrames: list(point, 12) }),
  targets: list(contact, 10), encounter: view("x y z radius ticks arrows keepArrows boundAt ticksLeft lastSeen baseline melee challenge sawDrop released shotsLeft",
    "status target"),
  combat: view("armed hasShield shieldEquipped blocking shieldBlocks armor hasFood foodCount rawMeat needsMeal scaffoldBlocks trapped openEscapeBearings inShelter shelterWarranted shelterSealed shelterRoofed visibleThreatCount occludedThreatCount incomingArrow weaponScore",
    "stance action activeAction weapon", { threats: list(view("dist occluded fuse swelling drawing", "kind")) }),
  descent: view("nearbyDrop dropDepth floorObserved landingY landingLava landingHazard landingHostiles hasCliffWall hasSteppedShelf refusedHazard",
    "landingSurface recommendedMethod preferredMethod activeMethod activePhase", { gear: view("waterBucket boat canCraftBoat pickaxe scaffolds") }),
  lastDeath: death, earlierUnresolvedDeaths: list(death, 4),
  stallAlert: view("active durationSec loopDetected bboxSpan ySpan tier1EscapesRecent avoidZones", "diagnosis"),
  macroLoopAlert: view("active minutesWithoutProgress regionSpanBlocks ySpanBlocks repeatedFailedCount", "diagnosis repeatedFailedKind"),
});

function workState(st: SystemOneInputState) {
  if (!st || record(st).diagnosticOreReveal || ![st.x, st.y, st.z, st.tick, st.life, st.health, st.food].every(measurement)
      || !["minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"].includes(st.dimension)) return null;
  return { ...world(st), goal: SURVIVAL_AGENT_GOALS.find(goal => goal === st.goal) ?? "custom",
    dimension: st.dimension, pos: [st.x, st.y, st.z].map(Math.round) };
}

function probability(value: unknown): value is number {
  return typeof value === "number" && value >= 0 && value <= 1;
}

function parseChoiceAnswer(question: SystemOneQuestion | undefined, raw: unknown): SystemOneChoiceAnswer | undefined {
  if (question?.type !== "choice" || !raw || typeof raw !== "object") return undefined;
  const obj = raw as Record<string, unknown>;
  const choice = typeof obj.choice === "string" ? obj.choice : undefined;
  if (!choice || !Object.hasOwn(question.criteria, choice)) return undefined;
  const probabilities: Record<string, number> = {};
  if (obj.probabilities && typeof obj.probabilities === "object") {
    for (const [k, v] of Object.entries(obj.probabilities as Record<string, unknown>)) {
      if (Object.hasOwn(question.criteria, k) && probability(v)) probabilities[k] = v;
    }
  }
  const confidence = obj.confidence ?? probabilities[choice];
  if (!probability(confidence)) return undefined;
  return { choice, confidence, probabilities };
}

function parseNoulProb(raw: unknown): number | undefined {
  if (!raw || typeof raw !== "object") return undefined;
  const obj = raw as Record<string, unknown>;
  if (probability(obj.noul)) return obj.noul;
  if (probability(obj.probability)) return obj.probability;
  return undefined;
}

export interface SystemOneDecider {
  readonly enabled: boolean;
  readonly model: string | null;
  decide(st: SystemOneInputState, signal: AbortSignal): Promise<SystemOneDecision | null>;
  /** Rank host-generated actions only. Null leaves selection with the actor. */
  chooseWork?(st: SystemOneInputState, choices: readonly { id: string; description: string }[], signal: AbortSignal):
    Promise<{ id: string; latencyMs: number; confidence: number } | null>;
  stats(): { enabled: boolean; model: string | null; calls: number; errors: number };
}

export function createSystemOneDecider(config: SystemOneConfig | null): SystemOneDecider {
  if (!config) {
    return {
      enabled: false,
      model: null,
      async decide() { return null; },
      async chooseWork() { return null; },
      stats() { return { enabled: false, model: null, calls: 0, errors: 0 }; },
    };
  }

  let calls = 0;
  let errors = 0;
  const fetchImpl = config.fetchFn ?? fetch;

  const { apiUrl, apiKey, proxy, model } = config;
  async function ask<T>(state: unknown, questions: Record<string, SystemOneQuestion>, signal: AbortSignal,
      read: (answers: Record<string, unknown>, latencyMs: number) => T | null): Promise<T | null> {
    if (signal.aborted) return null;
    const started = performance.now();
    const timeoutCtrl = new AbortController();
    const timer = setTimeout(() => timeoutCtrl.abort(), REQUEST_TIMEOUT_MS);
    const reqSignal = AbortSignal.any([signal, timeoutCtrl.signal]);
    try {
      const body = JSON.stringify({ model, state, questions });
      if (questions.immediateWork && (Buffer.byteLength(body) > 48 * 1024 || apiKey.length >= 8 && body.includes(apiKey)))
        return null;
      const options: RequestInit & { proxy?: string } = {
        method: "POST",
        headers: { Authorization: `Bearer ${apiKey}`, "Content-Type": "application/json" },
        body,
        signal: reqSignal,
      };
      if (proxy) options.proxy = proxy;
      if (questions.immediateWork) options.redirect = "error";
      calls++;
      const resp = await fetchImpl(apiUrl, options);
      if (reqSignal.aborted) throw reqSignal.reason;
      const json = resp.ok ? await resp.json() as { answers?: Record<string, unknown> } : null;
      if (reqSignal.aborted) throw reqSignal.reason;
      const answers = json?.answers;
      const result = answers && typeof answers === "object"
        ? read(answers, Math.round(performance.now() - started)) : null;
      if (!result) errors++;
      return result;
    } catch {
      if (!signal.aborted) errors++;
      return null;
    } finally {
      clearTimeout(timer);
    }
  }

  return {
    enabled: true,
    model,
    async decide(st, signal) {
      if (signal.aborted) return null;
      const questions = buildSystemOneQuestions(st);
      return ask(compactStateForSystemOne(st), questions, signal, (answers, latencyMs) => {
        const decision: SystemOneDecision = {
          atTick: st.tick,
          latencyMs,
          combatStance: parseChoiceAnswer(questions.combatStance, answers.combatStance),
          corpseRun: parseChoiceAnswer(questions.corpseRun, answers.corpseRun),
          progressVerdict: parseChoiceAnswer(questions.progressVerdict, answers.progressVerdict),
          descentChoice: parseChoiceAnswer(questions.descentChoice, answers.descentChoice),
          shouldInterruptProb: parseNoulProb(answers.shouldInterrupt),
        };
        return decision.combatStance || decision.corpseRun || decision.progressVerdict
          || decision.descentChoice || decision.shouldInterruptProb !== undefined ? decision : null;
      });
    },
    async chooseWork(st, choices, signal) {
      if (signal.aborted || !Array.isArray(choices) || !choices.length || choices.length > 8) return null;
      // Only local, prevalidated choices can run. Never send their handles
      // or resolve against a caller's possibly changed list after awaiting.
      const ids = new Map<string, string>();
      const criteria: Record<string, string> = {};
      for (const candidate of choices) {
        const id = candidate?.id, text = candidate?.description;
        if (typeof id !== "string" || id === "wait" || !id.trim() || id.length > 128 || Array.from(ids.values()).includes(id)
            || typeof text !== "string" || !text || !/^[ -~]{1,240}$/.test(text) || !text.trim()
            || displayThought(text) === "[redacted]" || /:\/\/|\S+@\S+\.\S+/.test(text)) return null;
        const key = "work" + (ids.size + 1);
        ids.set(key, id);
        criteria[key] = text;
      }
      const state = workState(st);
      if (!state) return null;
      const immediateWork: SystemOneChoiceQuestion = {
        type: "choice",
        instructions: "Which action should the player start right now? The main order queue is empty. " +
          "Each work option is a checked local opportunity on reachable dry ground. The player rechecks safety, stops " +
          "when the main plan arrives and cannot spend blocks. Prefer visible food while hungry, a useful item or " +
          "resource after a shortfall, then a fresh view of unexplored terrain. Choose the most useful option. " +
          "The player independently checks live risk and keeps control of any emergency.",
        criteria,
      };
      return ask(state, { immediateWork }, signal, (answers, latencyMs) => {
        const answer = record(answers.immediateWork);
        if (answer.type !== undefined && answer.type !== "choice") return null;
        const result = parseChoiceAnswer(immediateWork, answer);
        const id = result && ids.get(result.choice);
        return id && result ? { id, confidence: result.confidence, latencyMs } : null;
      });
    },
    stats() {
      return { enabled: true, model: config.model, calls, errors };
    },
  };
}

// Match the circumstances that made the advice relevant, not just its timestamp.
function tacticalContext(st: SystemOneInputState): string {
  const combat = st.combat;
  const drop = st.descent;
  const death = st.lastDeath;
  const receipt = st.recentReceipts.at(-1);
  return JSON.stringify([
    st.life, st.dimension, st.goal, st.status, st.activeTask, st.queuedTasks, st.inventory,
    receipt?.id, receipt?.tick, receipt?.outcome, st.health, st.food,
    st.stallAlert?.active && st.stallAlert.seq, st.macroLoopAlert?.active && st.macroLoopAlert.seq,
    combat && [combat.visibleThreatCount, combat.occludedThreatCount, combat.incomingArrow,
      combat.armed, combat.hasShield, combat.shieldEquipped, combat.armor, combat.hasFood,
      combat.trapped, combat.inShelter, combat.shelterSealed, combat.activeAction ?? combat.action,
      combat.threats.map(t => [t.kind, t.occluded, t.swelling, t.drawing, t.dist <= 4])],
    drop?.nearbyDrop && [Math.floor(st.x), Math.floor(st.y), Math.floor(st.z), drop],
    death && [death.life, death.recovered, death.sameDimension, death.despawnRemainingSec > 0,
      death.needsPickaxeForUnderground, death.itemsBurnedLikely, death.surfaceAccessible],
  ]);
}

interface TacticalSample {
  id: number;
  context: string;
  tick: number;
  started: number;
  decision?: SystemOneDecision;
  discarded?: "context_changed" | "expired" | "unavailable";
}

/** One speculative call at a time. Never hold a macro request for an answer. */
export function createSystemOneAdvisor(
  decider: SystemOneDecider,
  signal: AbortSignal,
  logEvent: (event: string, fields: Record<string, unknown>) => Promise<void>,
) {
  let pending: Promise<void> | undefined;
  let sample: TacticalSample | undefined;
  let prefetchController: AbortController | undefined;
  let sequence = 0;
  let lastStarted = -Infinity;

  async function evaluate(st: SystemOneInputState, basis: TacticalSample, request: AbortSignal) {
    const decision = await decider.decide(st, request);
    const fields = { decisionId: basis.id, tick: st.tick, life: st.life };
    if (!decision || request.aborted) {
      basis.discarded = "unavailable";
      await logEvent(request.aborted ? "system1_cancelled" : "system1_error", fields);
      return;
    }
    basis.decision = decision;
    await logEvent("system1_decision", {
      ...fields,
      latencyMs: decision.latencyMs,
      combatStance: decision.combatStance?.choice,
      combatConf: decision.combatStance?.confidence,
      corpseRun: decision.corpseRun?.choice,
      corpseConf: decision.corpseRun?.confidence,
      progressVerdict: decision.progressVerdict?.choice,
      progressConf: decision.progressVerdict?.confidence,
      descentChoice: decision.descentChoice?.choice,
      descentConf: decision.descentChoice?.confidence,
      shouldInterruptProb: decision.shouldInterruptProb,
    });
  }

  function invalidate(st: SystemOneInputState, now: number, context: string) {
    if (!sample || sample.discarded) return;
    if (context !== sample.context) sample.discarded = "context_changed";
    else if (st.tick < sample.tick || st.tick - sample.tick > 100 || now - sample.started > 5_000) {
      sample.discarded = "expired";
    }
  }

  return {
    observe(st: SystemOneInputState, prefetch: boolean, now = performance.now()) {
      if (signal.aborted || (!sample && !prefetch)) return;
      const context = tacticalContext(st);
      invalidate(st, now, context);
      if (!prefetch || pending || now - lastStarted < 3_000 || sample?.context === context) return;
      lastStarted = now;
      sample = { id: ++sequence, context, tick: st.tick, started: now };
      prefetchController = new AbortController();
      pending = evaluate(st, sample, AbortSignal.any([signal, prefetchController.signal]))
        .finally(() => { pending = undefined; prefetchController = undefined; });
    },
    // An executable choice outranks a possible hint for a later prompt.
    // Wait for the old request to drain before another advisory dispatch.
    yieldToWork() {
      if (!pending) return;
      prefetchController?.abort();
      sample = undefined;
      return pending;
    },
    take(st: SystemOneInputState, now = performance.now()) {
      if (!sample || signal.aborted) return;
      invalidate(st, now, tacticalContext(st));
      const basis = sample;
      sample = undefined;
      const decision = basis.discarded ? undefined : basis.decision;
      return {
        decision,
        evidence: {
          decisionId: basis.id,
          ageTicks: st.tick - basis.tick,
          ageMs: Math.round(now - basis.started),
          status: basis.discarded ?? (decision ? "included" : "pending"),
        },
      };
    },
    busy: () => !!pending,
    async drain() { await pending; },
  };
}
