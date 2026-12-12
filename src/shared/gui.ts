import type { SurvivalAgentGoal, SurvivalAgentStrategy, SurvivalSlot, SurvivalThought } from "./goals.ts";

export interface SurvivalRun {
  run: string;
  goal: SurvivalAgentGoal;
  strategy: SurvivalAgentStrategy;
  model: string | null;
  startedAt: string;
  durationMs: number | null;
  deaths: number | null;
  result: string;
  won: boolean | null;
  continuedFrom: string | null;
  canContinue: boolean;
  hasVideo: boolean;
}

export interface SurvivalReplayPoint {
  goal?: SurvivalAgentGoal;
  atMs: number;
  inventory: Record<string, number> | null;
  slots: (SurvivalSlot | null)[] | null;
  health: number | null;
  food: number | null;
  deaths: number | null;
  won: boolean | null;
}

export interface SurvivalReplay {
  goals?: { atMs: number; goal: SurvivalAgentGoal }[];
  initialGoal?: SurvivalAgentGoal;
  run: SurvivalRun;
  thoughts: SurvivalThought[];
  timeline: SurvivalReplayPoint[];
  videoOffsetMs: number | null;
}

export interface SurvivalReadiness {
  checks: { id: string; label: string; ready: boolean }[];
  laneBusy: boolean;
}
