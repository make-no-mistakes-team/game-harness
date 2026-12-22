import type { Tool } from "@oh-my-pi/pi-ai";
import type { Plan } from "./outcomes.ts";
import { z } from "zod";

// No world observation exists at this point. Only this narrow launch contract
// may offer work without a basis. It is bound twice, before and after the wire.
const proposal = z.strictObject({
  logs: z.int().min(0).max(12).describe("Total logs to find and gather. On open ground this authorizes searching for trees even when none are visible yet. Zero declines."),
  scoutBlocks: z.int().min(0).max(24).describe("If not requesting logs, optional short surface survey on treeless ground. Zero declines."),
  rationale: z.string().min(1).max(300),
});
const { $schema, ...parameters } = z.toJSONSchema(proposal);
export const openingTool: Tool = {
  name: "submit_survival_plan",
  description: "Propose first work on a fresh spawn, only if safe and relevant to the objective. Set both limits to zero to wait for observations.",
  strict: true, parameters,
};

export type Opening = z.infer<typeof proposal>;
export function parseOpening(value: unknown) {
  return proposal.safeParse(value).data;
}

type Spawn = {
  tick: number; life: number; visit?: number; dimension: string; canStart?: boolean;
  activeTask?: { source: string } | null; queuedTasks: unknown[];
  inventory: Record<string,number>; environment?: Record<string,unknown>;
};

export function bindOpening(offer: Opening, s: Spawn): Plan | undefined {
  if (!s.canStart || s.life !== 1 || s.visit !== 1 || s.dimension !== "minecraft:overworld" || s.tick > 120
      || s.queuedTasks.length || s.activeTask && s.activeTask.source !== "local" || !s.environment) return;
  const logs = s.environment.logInReach || s.environment.logLead;
  // Let the same supply job follow an emerging lead. Ending a short
  // sighting-only survey used to strand the player before the next reply.
  const work = (logs || s.environment.onSurface) && offer.logs && !Object.keys(s.inventory).some(k => k.endsWith("_log") || k.endsWith("_wood"))
    ? { kind: "gather_wood", target: "logs", count: offer.logs, label: "Find and gather logs" }
    : !offer.logs && !logs && s.environment.onSurface && offer.scoutBlocks
      ? { kind: "explore", target: "surface", count: offer.scoutBlocks, label: "Inspect the surroundings" }
      : null;
  if (!work) return;
  return { rationale: offer.rationale, tasks: [{ ...work, x: null, y: null, z: null, path: ["First steps"], dependsOnPrevious: false }],
    fieldWork: null, encounter: null, onEnd: null, observation: null, memoryNotes: "", replaceQueue: false,
    excavationMode: "safe_staircase", combatStance: "auto", waitStyle: "auto", descentMethod: "auto", goalComplete: false };
}
