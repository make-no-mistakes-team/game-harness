import { constants } from "node:fs";
import { open } from "node:fs/promises";
import { join } from "node:path";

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

  if (st.lastDeath && !st.lastDeath.recovered) {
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

  const hasFailures = st.recentReceipts.some((r) => r.outcome === "failed");
  if (st.stallAlert?.active || st.macroLoopAlert?.active || hasFailures) {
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

function parseChoiceAnswer(raw: unknown): SystemOneChoiceAnswer | undefined {
  if (!raw || typeof raw !== "object") return undefined;
  const obj = raw as Record<string, unknown>;
  const choice = typeof obj.choice === "string" ? obj.choice : undefined;
  if (!choice) return undefined;
  const probabilities: Record<string, number> = {};
  if (obj.probabilities && typeof obj.probabilities === "object") {
    for (const [k, v] of Object.entries(obj.probabilities as Record<string, unknown>)) {
      if (typeof v === "number" && Number.isFinite(v)) probabilities[k] = v;
    }
  }
  const confidence = typeof obj.confidence === "number" && Number.isFinite(obj.confidence)
    ? obj.confidence
    : (probabilities[choice] ?? 0.5);
  return { choice, confidence, probabilities };
}

function parseNoulProb(raw: unknown): number | undefined {
  if (!raw || typeof raw !== "object") return undefined;
  const obj = raw as Record<string, unknown>;
  if (typeof obj.noul === "number" && Number.isFinite(obj.noul)) return obj.noul;
  if (typeof obj.probability === "number" && Number.isFinite(obj.probability)) return obj.probability;
  return undefined;
}

export interface SystemOneDecider {
  readonly enabled: boolean;
  readonly model: string | null;
  decide(st: SystemOneInputState, signal: AbortSignal): Promise<SystemOneDecision | null>;
  stats(): { enabled: boolean; model: string | null; calls: number; errors: number };
}

export function createSystemOneDecider(config: SystemOneConfig | null): SystemOneDecider {
  if (!config) {
    return {
      enabled: false,
      model: null,
      async decide() { return null; },
      stats() { return { enabled: false, model: null, calls: 0, errors: 0 }; },
    };
  }

  let calls = 0;
  let errors = 0;
  const fetchImpl = config.fetchFn ?? fetch;

  return {
    enabled: true,
    model: config.model,
    async decide(st: SystemOneInputState, signal: AbortSignal): Promise<SystemOneDecision | null> {
      const questions = buildSystemOneQuestions(st);
      const started = performance.now();
      const timeoutCtrl = new AbortController();
      const timer = setTimeout(() => timeoutCtrl.abort(), REQUEST_TIMEOUT_MS);
      const reqSignal = AbortSignal.any([signal, timeoutCtrl.signal]);
      calls++;
      try {
        const fetchOpts: RequestInit & { proxy?: string } = {
          method: "POST",
          headers: {
            "Authorization": `Bearer ${config.apiKey}`,
            "Content-Type": "application/json",
          },
          body: JSON.stringify({
            model: config.model,
            state: compactStateForSystemOne(st),
            questions,
          }),
          signal: reqSignal,
        };
        if (config.proxy) fetchOpts.proxy = config.proxy;

        const resp = await fetchImpl(config.apiUrl, fetchOpts);
        if (!resp.ok) {
          errors++;
          return null;
        }
        const json = await resp.json() as { answers?: Record<string, unknown> };
        const answers = json?.answers;
        if (!answers || typeof answers !== "object") {
          errors++;
          return null;
        }
        return {
          atTick: st.tick,
          latencyMs: Math.round(performance.now() - started),
          combatStance: parseChoiceAnswer(answers.combatStance),
          corpseRun: parseChoiceAnswer(answers.corpseRun),
          progressVerdict: parseChoiceAnswer(answers.progressVerdict),
          descentChoice: parseChoiceAnswer(answers.descentChoice),
          shouldInterruptProb: parseNoulProb(answers.shouldInterrupt),
        };
      } catch {
        if (!signal.aborted) errors++;
        return null;
      } finally {
        clearTimeout(timer);
      }
    },
    stats() {
      return { enabled: true, model: config.model, calls, errors };
    },
  };
}
