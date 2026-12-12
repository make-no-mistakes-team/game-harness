import { SURVIVAL_AGENT_GOALS, type SurvivalAgentGoal } from "./goals.ts";

export function acknowledgedGoal(run: string, initial: unknown, evidence: Record<string, unknown> | null,
    ack: Record<string, unknown> | null): SurvivalAgentGoal | null {
  if (!evidence || !SURVIVAL_AGENT_GOALS.includes(evidence.goal as SurvivalAgentGoal) ||
      !Number.isSafeInteger(evidence.goalRevision) || Number(evidence.goalRevision) < 1 ||
      (evidence.initialGoal !== undefined && evidence.initialGoal !== initial) ||
      ack?.run !== run || ack.goal !== evidence.goal || ack.revision !== evidence.goalRevision) return null;
  return evidence.goal as SurvivalAgentGoal;
}
