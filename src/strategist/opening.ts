import type { Tool } from "@oh-my-pi/pi-ai";
import type { Plan } from "./outcomes.ts";
import { z } from "zod";

// No world observation exists at this point. Only this narrow launch contract
// may offer work without a basis. It is bound twice, before and after the wire.
// The provider can enforce finite choices at generation time. Range and
// length hints alone allowed invalid calls to consume the entire loading window.
const logCount = z.literal([0, 1, 2, 3, 4, 5, 6, 8, 10, 12]);
const survey = z.literal([0, 4, 8, 12, 16, 18, 20, 24]);
const proposal = z.strictObject({
  logs: logCount.describe("Total logs to find and gather. On open ground this authorizes searching for trees even when none are visible yet. Zero declines."),
  scoutBlocks: survey.describe("If not requesting logs, optional short surface survey on treeless ground. Zero declines."),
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
  if (work) return firstTask(work);
}

function firstTask(work: { kind: string; target: string; count: number; label: string }): Plan {
  return { rationale: work.label, tasks: [{ ...work, x: null, y: null, z: null, path: ["First steps"], dependsOnPrevious: false }],
    fieldWork: null, encounter: null, onEnd: null, observation: null, memoryNotes: "", replaceQueue: false,
    excavationMode: "safe_staircase", combatStance: "auto", waitStyle: "auto", descentMethod: "auto", goalComplete: false };
}

// A copied world can load on either side of a portal. Choose once from the
// objective. No saved character, progress or terrain is read during loading.
const continuation = z.strictObject({
  armor: z.literal([0, 2, 4, 6, 8, 10, 12, 15, 18, 20]).describe("Minimum equipped armor points you require for a Nether expedition."),
  meals: z.literal([0, 1, 2, 4, 6, 8, 10, 12, 16, 24, 32]).describe("Minimum ready food items for that expedition. Zero ignores this condition."),
  leaveNether: z.enum(["never", "if_short", "always"]).describe(
    "Use an adjacent active portal to return to the Overworld at launch. if_short means below either minimum."),
  enterPrepared: z.boolean().describe("Use an adjacent active portal from the Overworld at launch if both minimums are met."),
  sleep: z.boolean().describe("Use and retrieve a carried bed at night on safe Overworld ground before any survey."),
  logs: logCount.describe("Overworld logs to gather when carrying none, before surveying. Zero declines."),
  surface: survey.describe("Short Overworld surface survey distance. Zero declines."),
  underground: survey.describe("Overworld only, on resuming below ground. Walk a short observed passage to inspect unexplored exits without digging or building. Zero declines."),
  onMasonry: z.enum(["none", "portal_room", "portal_room_roof", "portal_room_probe"]).describe(
    "After the underground walk, search nearby witnessed stronghold passages for the portal room. portal_room opens doors without cutting. "
    + "portal_room_roof also permits a pick to open ONE adjacent roof column (at most two masonry blocks) from separate footing, "
    + "then inspect before any short dry descent. Without observed roofing it only checks passages. "
    + "portal_room_probe permits a broader roof and side probe of thick witnessed masonry, at most six masonry cuts in total. "
    + "No placing, general tunneling or Eye use. Choose none to decline."),
  nether: survey.describe("Survey open Nether passages or check nearby exits on witnessed ground if prepared. Zero declines."),
  netherFooting: z.literal([0, 4, 8, 12]).describe("Separately authorize a short reversible Nether walk to check exits, even below expedition minimums or with harmless distant sightings. Only observed dry steps. No pursuit, cutting or building. Zero declines."),
});
const { $schema: continuationSchema, ...resumeParameters } = z.toJSONSchema(continuation);
export const continuationTool: Tool = {
  name: openingTool.name, strict: true, parameters: resumeParameters,
  description: "Choose useful first work separately for each dimension. Optional portal travel takes priority. "
    + "The other side's local work also applies immediately after that crossing, never another trip. "
    + "Decline unrelated actions. Actual location, supplies and hazards will be checked before execution.",
};
export type Continuation = z.infer<typeof continuation>;
export function parseContinuation(value: unknown) {
  return continuation.safeParse(value).data;
}

type View = Spawn & {
  health: number; food: number;
  combat?: { armor?: number; foodCount?: number; visibleThreatCount?: number; occludedThreatCount?: number;
    incomingArrow?: boolean; threats?: { dist: number; occluded: boolean; drawing?: boolean; swelling?: boolean }[] };
};
export type Crossing = { job: string; from: string; tick: number };
type Transit = View & {
  openingContact?: boolean;
  activeTask?: { source: string; id: string } | null;
  recentReceipts: { id: string; outcome: string; tick: number }[];
};

const overworld = "minecraft:overworld";
const nether = "minecraft:the_nether";

// Only preserve a loading proposal until the first settled observation.
// The actor separately checks every contact and the actual walking surface.
export function distantFooting(offer: Continuation, s: View) {
  const c = s.combat;
  return !!offer.netherFooting && s.dimension === nether && s.health >= 14 && s.food >= 10
    && c?.incomingArrow === false && c.occludedThreatCount === 0 && !!c.visibleThreatCount
    && c.threats?.length === c.visibleThreatCount && c.threats.every(t =>
      Number.isFinite(t.dist) && t.dist > 40 && t.occluded === false && !t.drawing && !t.swelling);
}

// The same offer can authorize a second binding only for its own successful
// transfer. Never hold a live revision for a distant portal, combat or a stall.
export function transferPhase(crossing: Crossing, s: Transit) {
  if (s.life !== 1 || s.tick < crossing.tick) return;
  if (s.visit === 1 && s.dimension === crossing.from && s.tick - crossing.tick <= 120
      && s.activeTask?.id === crossing.job && s.openingContact
      && s.health >= 14 && !s.combat?.visibleThreatCount && !s.combat?.incomingArrow) return "entering";
  if (s.visit !== 2 || s.dimension !== (crossing.from === nether ? overworld : nether)) return;
  const receipt = s.recentReceipts.find(r => r.id === crossing.job && r.outcome === "completed");
  if (receipt && receipt.tick >= crossing.tick && receipt.tick <= s.tick && s.tick - receipt.tick <= 120)
    return { landedAt: receipt.tick };
}

export function bindContinuation(offer: Continuation, s: View, landed: boolean): Plan | undefined {
  if (s.life !== 1 || s.visit !== (landed ? 2 : 1) || s.tick < 1 || !landed && s.tick > 120
      || s.queuedTasks.length || s.activeTask && s.activeTask.source !== "local" || !s.environment
      || s.health < 14 || s.food < 10 || s.combat?.armor == null || s.combat.foodCount == null) return;
  const prepared = s.combat.armor >= offer.armor && s.combat.foodCount >= offer.meals;
  const atHome = s.dimension === overworld;
  if (!atHome && s.dimension !== nether) return;
  const travel = atHome ? offer.enterPrepared && prepared
    : offer.leaveNether === "always" || offer.leaveNether === "if_short" && !prepared;
  const env = s.environment;
  const work = (kind: string, target: string, count: number, label: string) =>
    firstTask({ kind, target, count, label });
  if (!s.canStart && !distantFooting(offer, s)) return;
  if (!atHome && offer.netherFooting && env.netherFooting === true && !env.portalStep
      && (!s.canStart || !prepared || !offer.nether))
    return work("explore", "seek:Check footing", offer.netherFooting, "Check exits on dry ground");
  if (!s.canStart) return;
  if (!landed && travel && env.portalStep === true)
    return work("interact_block", "nether_portal", 1, "Cross the nearby portal");
  if (!atHome) {
    if (prepared && offer.nether && env.openPassage === true)
      return work("explore", "seek:Open passages", offer.nether, "Survey open passages");
    if (prepared && offer.nether && env.passageStep === true)
      return work("explore", "seek:Nearby exits", offer.nether, "Check nearby passage exits");
    return;
  }
  if (offer.sleep && env.canSleepNow && env.portableRest === true)
    return work("sleep", "portable", 1, "Sleep and retrieve the bed");
  if (offer.logs && (env.logInReach || env.logLead || env.onSurface)
      && !Object.keys(s.inventory).some(k => k.endsWith("_log") || k.endsWith("_wood")))
    return work("gather_wood", "logs", offer.logs, "Find and gather logs");
  if (offer.surface && env.onSurface) return work("explore", "surface", offer.surface, "Survey the surroundings");
  if (offer.underground && env.onSurface === false && env.passageStep === true) {
    const plan = work("explore", "seek:Nearby exits", offer.underground, "Check nearby passage exits");
    if (offer.onMasonry !== "none") {
      const probe = offer.onMasonry === "portal_room_probe", roof = offer.onMasonry === "portal_room_roof";
      plan.tasks.push({ ...plan.tasks[0]!, kind: "search_rooms",
        target: probe ? "portal_room:probe" : roof ? "portal_room:roof" : "portal_room", count: 1,
        label: probe ? "Check roof and side access in witnessed masonry"
          : roof ? "Check passages and a possible roof entrance" : "Check passages if masonry is present", dependsOnPrevious: true });
      plan.rationale = "Inspect exits and follow observed masonry toward the portal room";
    }
    return plan;
  }
}
