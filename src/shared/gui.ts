import type { ModelStop, ReasoningLevel, SurvivalAgentGoal, SurvivalAgentStrategy, SurvivalSlot, SurvivalThought } from "./goals.ts";

export interface SurvivalRun {
  run: string;
  goal: SurvivalAgentGoal;
  objective?: string;
  completionReport?: string;
  strategy: SurvivalAgentStrategy;
  model: string | null;
  reasoning?: ReasoningLevel;
  wikiEnabled?: boolean;
  startedAt: string;
  durationMs: number | null;
  deaths: number | null;
  result: string;
  won: boolean | null;
  continuedFrom: string | null;
  canContinue: boolean;
  modelStop?: ModelStop;
  hasVideo: boolean;
}

export interface SurvivalReplayPoint {
  atMs: number;
  inventory: Record<string, number> | null;
  slots: (SurvivalSlot | null)[] | null;
  health: number | null;
  food: number | null;
  deaths: number | null;
  won: boolean | null;
}

export interface SurvivalReplay {
  run: SurvivalRun;
  thoughts: SurvivalThought[];
  timeline: SurvivalReplayPoint[];
  videoOffsetMs: number | null;
}

export interface SurvivalReadiness {
  checks: { id: string; label: string; ready: boolean }[];
  laneBusy: boolean;
}
