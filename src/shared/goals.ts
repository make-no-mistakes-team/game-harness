export const SURVIVAL_AGENT_GOALS = [
  "wooden_pickaxe", "stone_pickaxe", "iron_pickaxe", "diamond", "diamond_pickaxe", "nether_portal",
  "beat_game", "custom",
] as const;

export type SurvivalAgentGoal = (typeof SURVIVAL_AGENT_GOALS)[number];

export function isCustomObjective(value: unknown): value is string {
  return typeof value === "string" && value.length <= 500 && value.trim().length > 0 &&
    !/[\p{Cc}\p{Cs}\u2028\u2029]/u.test(value);
}

/** Goal eligibility only. Reusing an earlier milestone after a portal win also needs a saved checkpoint. */
export function canSelectGoal(source: SurvivalAgentGoal, won: boolean, goal: SurvivalAgentGoal): boolean {
  const from = SURVIVAL_AGENT_GOALS.indexOf(source), to = SURVIVAL_AGENT_GOALS.indexOf(goal);
  if (from < 0 || to < 0) return false;
  if (source === "custom") return !won && (goal === "custom" || goal === "beat_game");
  if (won && source === "nether_portal") return goal !== source;
  return to >= from + Number(won);
}

export const SURVIVAL_AGENT_STRATEGIES = ["deterministic", "model"] as const;
export type SurvivalAgentStrategy = (typeof SURVIVAL_AGENT_STRATEGIES)[number];

/** Explicit Codex effort tiers only. Auto omits the preference entirely. */
export const REASONING_LEVELS = ["minimal", "low", "medium", "high", "xhigh", "max"] as const;
export type ReasoningLevel = (typeof REASONING_LEVELS)[number];
export function isReasoningLevel(value: unknown): value is ReasoningLevel {
  return REASONING_LEVELS.some(level => level === value);
}

export interface SurvivalModelSelection {
  provider: string;
  modelId: string;
  reasoning?: ReasoningLevel;
}

/** Identity is explicit; validation does not open credentials or contact a provider. */
export function survivalModelIdentity(selection: SurvivalModelSelection): string {
  if (!selection || typeof selection.provider !== "string" || typeof selection.modelId !== "string" ||
      !/^[a-z0-9][a-z0-9._-]{0,63}$/.test(selection.provider) ||
      !/^[A-Za-z0-9][A-Za-z0-9._:/-]{0,191}$/.test(selection.modelId))
    throw new Error("Select an explicit model as PROVIDER/MODEL.");
  if (selection.reasoning !== undefined && !isReasoningLevel(selection.reasoning))
    throw new Error("Select a supported reasoning level.");
  return `${selection.provider}/${selection.modelId}`;
}
export const SURVIVAL_AGENT_STRATEGY_OUTCOMES = [
  "strategy_applied", "no_advice_applied", "provider_unavailable",
] as const;

export const LAN_EXIT_POLICIES = ["ask", "continue", "end"] as const;
export type LanExitPolicy = (typeof LAN_EXIT_POLICIES)[number];
export type LanExitDecision = { id: string; choice: "continue" | "end"; remember: boolean };

export interface SurvivalAgentStart {
  goal: SurvivalAgentGoal;
  objective?: string;
  strategy: SurvivalAgentStrategy;
  model?: SurvivalModelSelection;
  continueFrom?: string;
  together?: true;
  lanPort?: number;
  lanGuest?: boolean;
  lanHandoff?: { folder: string; policy?: LanExitPolicy; remember?: boolean };
}

export interface SurvivalAgentSnapshot {
  phase: "idle" | "starting" | "playing" | "stopping" | "handoff" | "awaiting_host_choice" | "hosting" | "ended";
  goal: SurvivalAgentGoal | null;
  objective?: string;
  strategy: SurvivalAgentStrategy | null;
  model: string | null;
  reasoning?: ReasoningLevel;
  /** Projected only from the finalized model-strategy outcome. */
  strategyOutcome: (typeof SURVIVAL_AGENT_STRATEGY_OUTCOMES)[number] | null;
  status: string;
  lan?: boolean;
  lanNotice?: string;
  worldPort?: number;
  hostChoice?: string;
  /** Null until the supervisor has finalized its outcome. */
  won: boolean | null;
  /** Opaque run identifier, never a filesystem path. */
  run: string | null;
  elapsedMs: number;
  health: number | null;
  food: number | null;
  /** Deaths observed in this attempt, not the starting world's lifetime count. */
  deaths: number | null;
  /** Player inventory by slot: 0-8 hotbar, 9-35 main, 36-39 armor (feet to head), 40 offhand. */
  slots: (SurvivalSlot | null)[] | null;
  /** Number of finished model thoughts available from the thoughts endpoint. */
  thoughtCount: number;
  result?: string | null;
  continuedFrom?: string | null;
  canContinue?: boolean;
  inventory?: Record<string, number> | null;
  /** Native personal crafting slots: result at 0, then the 2x2 inputs at 1-4. */
  craftingSlots?: (SurvivalSlot | null)[] | null;
}

export interface SurvivalSlot { id: string; count: number }

/** One line of the model's own reasoning, in run time. Never a plan, counter or failure. */
export interface SurvivalThought {
  n: number;
  atMs: number;
  text: string;
  source: "summary" | "rationale";
}

export interface SurvivalThoughts { items: SurvivalThought[]; live: string | null }
