import { parseReference, referenceParameter, type ReferenceRequest } from "./reference.ts";
import type { Tool } from "@oh-my-pi/pi-ai";
import { z } from "zod";
import { fieldItems, parseFieldWork, type FieldRule } from "./field-work.ts";
import { observationParameter, parseObservation, type ObservationRequest } from "./observation-schema.ts";

// Describe a result in its own units. The same definition supplies the model's
// tool schema, validates its response and selects the existing physical skill.
const coordinate = z.int().min(-30_000_000).max(30_000_000);
const point = z.strictObject({ x: coordinate, y: coordinate, z: coordinate });
const at = point.nullable();
const title = z.string().min(1).max(100).regex(/\S/);
const id = z.string().regex(/^(?:minecraft:)?[a-z0-9_./-]{1,100}$/);
const stock = z.int().min(1).max(2304);
const height = z.int().min(-64).max(320);
const radius = z.int().min(1).max(64);
const travel = z.strictObject({ outcome: z.literal("reach"), landmark: title.max(85), at: point, radius });
const seek = z.strictObject({ outcome: z.literal("survey"), purpose: title.max(68),
  terrain: z.enum(["here", "surface", "underground"]), bearing: at,
  blocks: z.int().min(0).max(60_000_000).describe("Net travel. Zero keeps searching until a decision or a blocker.") });
const conditionalSeek = seek.extend({ blocks: z.int().min(1).max(512).describe("Bounded survey of 1–512 net blocks.") });
const portal = z.strictObject({ outcome: z.literal("shape"), portal: z.enum(fieldItems.portals) });
const descend = z.enum(["auto","water_pour","water_clutch","boat_drop","cliff_stair","edge_blocks","avoid"]);
const operation = z.union([
  travel,
  z.strictObject({ outcome: z.literal("reach"), descent: z.union([descend, z.literal("stairs")]), floorY: height }),
  seek,
  z.strictObject({ outcome: z.literal("survey"), stronghold: z.literal("portal_room"),
    clearEntrance: z.boolean().describe("Allow cutting one adjacent two-high stone-brick entrance with a pick. No tunneling or Eye use.") }),
  z.strictObject({ outcome: z.literal("survey"), cave: z.enum(["iron","diamond","coal","lava"]), nearY: height }),
  z.strictObject({ outcome: z.literal("survey"), branch: z.enum(["iron","coal"]),
    nearY: height.describe("Deliberate short dig from an existing dry underground landing within two levels. Direct tasks only.") }),
  z.strictObject({ outcome: z.literal("survey"), scout: z.enum(["surface","lava","explore"]), blocks: z.int().min(0).max(512) }),
  z.strictObject({ outcome: z.literal("supply"), by: z.enum(["gather","craft","smelt"]), item: id, stock, at }),
  z.strictObject({ outcome: z.literal("supply"), pickup: id, gain: stock, at }),
  z.strictObject({ outcome: z.literal("supply"), freeSlots: z.int().min(1).max(36) }),
  z.strictObject({ outcome: z.literal("supply"), recover: z.literal("last_death"), at }),
  z.strictObject({ outcome: z.literal("engage"), hunt: id, gain: stock, at }),
  z.strictObject({ outcome: z.literal("engage"), attack: id, at }),
  z.strictObject({ outcome: z.literal("shape"), clear: id, at: point }),
  z.strictObject({ outcome: z.literal("shape"), place: id, at }),
  portal,
  z.strictObject({ outcome: z.literal("shape"), shelterSeconds: z.int().min(1).max(600) }),
  z.strictObject({ outcome: z.literal("use"), block: id, at }),
  z.strictObject({ outcome: z.literal("use"), item: id, at }),
  z.strictObject({ outcome: z.literal("use"), eye: z.enum(["locate","insert"]), at }),
  z.strictObject({ outcome: z.literal("use"), eye: z.literal("activate"),
    at: point.describe("One observed End portal frame on the ring."),
    maxEyes: z.literal([1,2,3,4,5,6,7,8,9,10,11,12]).describe("Limit for this ring. Fill only a fully funded ring. Stop outside the field.") }),
  z.strictObject({ outcome: z.literal("use"), eye: z.literal("search"),
    maxThrows: z.int().min(1).max(8).describe("Follow visible flights overland, recover drops and rethrow up to this many times including the first throw."),
    keepEyes: z.int().min(0).max(64).describe("Minimum carried stock after each release. Reserve enough to fill the frames.") }),
  z.strictObject({ outcome: z.literal("use"), barter: z.literal("piglin"), maxIngots: z.int().min(1).max(64), at }),
  z.strictObject({ outcome: z.literal("use"), sleep: z.enum(["anchor","portable"]) }),
  z.strictObject({ outcome: z.literal("use"), camp: z.enum(["establish","smelt","return","resupply","pack"]), batch: stock }),
]);
type Result = z.infer<typeof operation>;

const gathering = new Map([
  ["logs","gather_wood"], ["stone","mine_stone"], ["flint","gather_flint"],
  ["iron","mine_ore"], ["diamond","mine_ore"], ["coal","mine_ore"], ["food","gather_food"], ["water","fill_water"],
]);
function physical(result: Result) {
  function skill(kind: string, target: string, count = 1, pos: z.infer<typeof at> = null) {
    return { kind, target, count, x: pos?.x ?? null, y: pos?.y ?? null, z: pos?.z ?? null };
  }
  switch (result.outcome) {
    case "reach":
      if ("landmark" in result) return skill("navigate", result.landmark, result.radius, result.at);
      return result.descent === "stairs" ? skill("dig_down", "staircase", result.floorY)
        : skill("descend_drop", result.descent, result.floorY);
    case "survey":
      if ("stronghold" in result) return skill("search_rooms", result.clearEntrance ? "portal_room:entrance" : "portal_room");
      if ("cave" in result) return skill("explore_cave", result.cave, result.nearY);
      if ("branch" in result) return skill("explore_cave", "branch:" + result.branch, result.nearY);
      if ("scout" in result) return skill("explore", result.scout, result.blocks);
      return skill("explore", "seek:" + (result.terrain === "here" ? "" : result.terrain + ":") + result.purpose.trim(),
        result.blocks, result.bearing);
    case "supply": {
      if ("freeSlots" in result) return skill("clear_inventory", "clutter", result.freeSlots);
      if ("recover" in result) return skill("recover_items", result.recover, 1, result.at);
      if ("pickup" in result) return skill("collect_drops", result.pickup, result.gain, result.at);
      const item = result.item.replace(/^minecraft:/, "");
      return skill(result.by === "gather" ? gathering.get(item) ?? "gather_block" : result.by, item, result.stock, result.at);
    }
    case "engage":
      return "hunt" in result ? skill("hunt_entity", result.hunt, result.gain, result.at)
        : skill("engage", result.attack, 1, result.at);
    case "shape":
      if ("portal" in result) return skill("cast_portal", result.portal);
      if ("clear" in result) return skill("clear_block", result.clear, 1, result.at);
      if ("place" in result) return skill("place_block", result.place, 1, result.at);
      return skill("build_shelter", "emergency", result.shelterSeconds);
    case "use":
      if ("block" in result) return skill("interact_block", result.block, 1, result.at);
      if ("item" in result) return skill("use_item", result.item, 1, result.at);
      if ("maxThrows" in result) return skill("eye", "search:" + result.keepEyes, result.maxThrows);
      if ("maxEyes" in result) return skill("eye", "activate", result.maxEyes, result.at);
      if ("eye" in result) return skill("eye", result.eye, 1, result.at);
      if ("sleep" in result) return skill("sleep", result.sleep);
      if ("barter" in result) return skill("barter", result.barter, result.maxIngots, result.at);
      return skill("camp", result.camp, result.batch);
  }
}

const action = z.strictObject({
  path: z.array(title).min(1).max(4), label: title, dependsOnPrevious: z.boolean(), result: operation,
});
const job = z.string().min(1).max(120).describe("Physical work ID, or $1 through $5 for a task in this submission.");
const branch = z.strictObject({
  job, when: z.enum(["blind","partial","blocked","success"]), next: z.union([travel, conditionalSeek]),
});

// Field permissions select a locally checked lead. Only direct orders and
// onEnd alternatives accept points. Keep short stock limits as literals
// because the provider adapter removes minimum/maximum in strict mode.
const local = z.null().describe("Local choice only. Use a direct order for coordinates.");
const fieldStock = z.literal(Array.from({ length: 64 }, (_, i) => i + 1));
const fieldBlocks = z.int().min(0).max(512).describe("Net blocks, 0–512.");
function supply(by: "gather" | "smelt" | "craft", items: readonly string[], amount = fieldStock) {
  return z.strictObject({ outcome: z.literal("supply"), by: z.literal(by),
    item: z.enum([...items, ...items.map(name => "minecraft:" + name)]), stock: amount, at: local });
}
const shared = [
  supply("gather", ["logs", "stone", "flint", ...fieldItems.ores]),
  supply("gather", ["water"], z.literal(1)),
  z.strictObject({ outcome: z.literal("survey"), cave: z.literal("lava"), nearY: height }),
  portal,
] as const;
const permission = z.union([
  z.strictObject({ when: z.literal("nearby"), result: z.union(shared) }),
  z.strictObject({ when: z.literal("idle"), result: z.union([
    ...shared,
    supply("gather", ["food"]),
    supply("smelt", fieldItems.inputs),
    supply("craft", fieldItems.recipes, z.literal(1)),
    supply("craft", ["torch"], z.literal(4)),
    z.strictObject({ outcome: z.literal("survey"), cave: z.enum(fieldItems.ores), nearY: height }),
    z.strictObject({ outcome: z.literal("survey"), scout: z.enum(fieldItems.scouts), blocks: fieldBlocks }),
    seek.extend({ bearing: local, blocks: fieldBlocks }),
  ]) }),
]);
const partial = z.strictObject({ when: z.literal("if_partial"), result: conditionalSeek.extend({ bearing: local }) });
const permissions = z.union([z.array(permission).max(3), z.array(partial).length(1)]).nullable()
  .describe("Up to three nearby or idle permissions, or one if_partial survey alone. All at and bearing values must be null.");
const encounter = z.union([
  z.strictObject({ revoke: z.literal(true) }),
  z.strictObject({
    job, target: z.enum(["blaze","enderman"]), radius: z.int().min(2).max(18),
    ticks: z.int().min(20).max(600), arrows: z.int().min(0).max(16), keepArrows: z.int().min(0).max(64),
  }),
]);
const revision = z.strictObject({
  rationale: z.string().min(1).max(400).describe("Brief public purpose and what changed."),
  memoryNotes: z.string().max(1200).describe("Open question, priorities or budget to retain. Empty to keep existing intent."),
  replaceQueue: z.boolean(), excavationMode: z.enum(["safe_staircase", "fast"]),
  combatStance: z.enum(["auto", "aggressive", "defensive", "flee", "shelter"]),
  descentMethod: descend, waitStyle: z.enum(["auto","still","inspect","admire","playful"]),
  goalComplete: z.boolean(),
  tasks: z.array(action).max(5),
  fieldWork: permissions,
  onEnd: z.array(branch).max(3).nullable(),
  encounter: encounter.nullable(),
});
type Revision = z.infer<typeof revision>;

function parameters(wiki = false) {
  const { $schema, ...core } = z.toJSONSchema(revision, { reused: "ref" });
  return { ...core, required: [...revision.keyof().options, "observation", ...(wiki ? ["reference"] : [])],
    properties: { ...core.properties, observation: observationParameter, ...(wiki ? {reference: referenceParameter} : {}) } };
}

export const planTool: Tool = {
  name: "submit_survival_plan",
  description: "Choose outcomes for this visit. One revision can retain work, add orders, set conditional work and request observations.",
  strict: true, parameters: parameters(),
};
export const wikiPlanTool: Tool = { ...planTool, parameters: parameters(true) };
type Activity = ReturnType<typeof physical>;
export type Alternatives = { job: string; when: z.infer<typeof branch>["when"]; next: Activity }[];
export type Plan = Omit<Revision, "tasks" | "fieldWork" | "onEnd"> & {
  tasks: (Activity & Omit<z.infer<typeof action>, "result">)[];
  fieldWork: FieldRule[] | null;
  onEnd: Alternatives | null;
  observation: ObservationRequest | null;
  reference?: ReferenceRequest | null;
};

function validResult(r: Result) {
  if ("purpose" in r && /^(?:seek|surface|underground):/.test(r.purpose.trim())) return false;
  return !("by" in r && r.by === "gather" && r.item.replace(/^minecraft:/, "") === "water" && r.stock !== 1);
}

export function parsePlan(value: Record<string, unknown>, hasWork: boolean, custom: boolean, wiki = false): Plan | string {
  const { observation: asked, reference: lookup, ...rest } = value;
  if (!wiki && "reference" in value) return "Reference lookups are disabled.";
  const reference = parseReference(lookup);
  if (typeof reference === "string") return reference;
  const parsed = revision.safeParse(rest);
  if (!parsed.success) {
    if (parsed.error.issues[0]?.path[0] === "fieldWork")
      return "Use up to three listed local field permissions with null at and bearing. Send if_partial alone for a survey of 1–512 blocks.";
    const field = parsed.error.issues[0]?.path.slice(0, 3).join(".") || "plan";
    return `Invalid ${field}. Use the listed result fields, integer units and exact identifiers.`;
  }
  const observation = parseObservation(asked);
  if (typeof observation === "string") return observation;
  const r = parsed.data;
  if (r.goalComplete) {
    if (!custom || r.tasks.length || r.fieldWork?.length || r.encounter || r.onEnd?.length || !r.rationale.trim())
      return "Only report a completed custom goal with evidence and no more actions.";
  } else if (!r.tasks.length && (r.replaceQueue || !hasWork)) return "Give an idle player work. Only keep existing work with an empty task list.";
  if (r.tasks[0]?.dependsOnPrevious) return "The first task cannot depend on a preceding task.";
  if (r.tasks.some(t => !validResult(t.result))) return "Use a plain survey purpose or request one water bucket.";
  const tasks = r.tasks.map(({ result,...t }) => ({...t, ...physical(result)}));
  if (tasks.some(t => t.kind === "eye" && t.target === "activate")
      && tasks.filter(t => t.kind === "eye" && ["activate","insert"].includes(t.target)).length > 1)
    return "Review one activation before requesting additional frame use.";
  if (tasks.slice(0,-1).some(t => t.kind === "cast_portal" || t.kind === "interact_block" && ["nether_portal","end_portal"].includes(t.target)))
    return "A portal crossing ends the itinerary. Reassess after arrival.";
  if (r.fieldWork?.some(rule => !validResult(rule.result))) return "Invalid field condition.";
  const field = r.fieldWork?.map(rule => ({when: rule.when, ...physical(rule.result)}));
  const fieldWork = parseFieldWork(field);
  if (typeof fieldWork === "string") return fieldWork;
  if (fieldWork?.[0]?.when === "if_partial" && (r.replaceQueue || tasks.length || r.onEnd !== null || r.encounter !== null))
    return "Use if_partial alone on an existing search, or onEnd.";
  if (r.onEnd?.some(o => !validResult(o.next)))
    return "A conditional survey needs a plain purpose and 1–512 blocks.";
  if (r.encounter && "target" in r.encounter && r.encounter.target === "enderman" && r.encounter.arrows)
    return "Enderman encounters require zero arrows.";
  const onEnd = r.onEnd?.map(e => ({...e, next: physical(e.next)})) ?? null;
  return {...r, observation, tasks, onEnd, fieldWork, ...(wiki ? { reference } : {})};
}

export function bindAlternatives(plan: Plan, planId: string, physicalIds: readonly string[],
                                 live: readonly {id:string; kind:string; target:string}[] = []) {
  function resolve(ref: string) {
    if (physicalIds.includes(ref)) return ref;
    if (/^\$[1-5]$/.test(ref) && Number(ref.slice(1)) <= plan.tasks.length) return planId + "-" + ref.slice(1);
    return "";
  }
  let onEnd = plan.onEnd?.map(({job,when,next},i) => ({
    job: resolve(job), when, next: { ...next, id: `${planId}-end-${i+1}`, dependsOnPrevious: false },
  })) ?? null;
  const e = plan.encounter;
  const encounter = e && "job" in e ? { ...e, job: resolve(e.job) } : e;
  if (onEnd?.some(rule => !rule.job) || encounter && "job" in encounter && !encounter.job)
    return "Use a physical work ID visible at the decision, or $1 through the last newly submitted task.";
  // A cave inspection or a landmark can return partial but can never
  // produce the blind-tunnel receipt. Drop only the impossible duplicate
  // condition, never infer permission from a different result.
  if (onEnd?.some(o => o.when === "blind")) {
    const original = onEnd;
    onEnd = original.filter(rule => {
      if (rule.when !== "blind") return true;
      const parent = live.find(t => t.id === rule.job)
        ?? plan.tasks.find((_,i) => rule.job === planId + "-" + (i + 1));
      if (!parent || parent.kind === "explore" && parent.target.startsWith("seek:")) return true;
      const n = rule.next;
      return !original.some(o => o.job === rule.job && o.when === "partial"
        && o.next.kind === n.kind && o.next.target === n.target && o.next.count === n.count
        && o.next.x === n.x && o.next.y === n.y && o.next.z === n.z);
    });
  }
  return { onEnd, encounter };
}
