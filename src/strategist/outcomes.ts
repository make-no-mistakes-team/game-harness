import { parseReference, referenceParameter, type ReferenceRequest } from "./reference.ts";
import type { Tool } from "@oh-my-pi/pi-ai";
import { z } from "zod";
import { standing } from "./standing.ts";
import { describeToolIssue } from "../shared/tool-issue.ts";
import { fieldItems, parseFieldWork, type FieldRule } from "./field-work.ts";
import { observationParameter, parseObservation, type ObservationRequest } from "./observation-schema.ts";

// Describe a result in its own units. The same definition supplies the model's
// tool schema, validates its response and selects the existing physical skill.
const coordinate = z.int().min(-30_000_000).max(30_000_000).describe("Block coordinate from -30000000 to 30000000.");
const point = z.strictObject({ x: coordinate, y: coordinate, z: coordinate });
const at = point.nullable();
// Use distinct schemas. The native-call decoder follows $ref and ignores
// a smaller maxLength beside it. Strict transport also strips length limits.
const shortName = (limit: number) => z.string().min(1).max(limit).regex(/\S/);
const title = shortName(100).describe("Short nonblank title, at most 100 characters.");
const id = z.string().regex(/^(?:minecraft:)?[a-z0-9_./-]{1,100}$/)
  .describe("Exact lowercase Minecraft ID, 1–100 characters, no spaces. For a hunt or attack use the mob ID.");
const stock = z.int().min(1).max(2304).describe("Positive integer, 1–2304. Gain means newly collected units. Stock means total held.");
const height = z.int().min(-64).max(320).describe("Y level from -64 to 320.");
const smallCount = (min: number, max: number) => z.literal(Array.from({ length: max - min + 1 }, (_, i) => min + i));
const stack = smallCount(1, 64);
const reserve = smallCount(0, 64).describe("Minimum carried stock after each release.");
const travel = z.strictObject({ outcome: z.literal("reach"),
  landmark: shortName(85).describe("Short site name, at most 85 characters. Put explanations in rationale."),
  at: point, radius: stack });
const seek = z.strictObject({ outcome: z.literal("survey"),
  purpose: shortName(68).describe("Short stable name, at most 68 characters. Omit terrain prefixes, coordinates and explanations."),
  terrain: z.enum(["here", "surface", "underground"]), bearing: at,
  blocks: z.int().min(0).max(60_000_000).describe("Net travel, 0–60000000 blocks. Zero continues until a decision or blocker.") });
const conditionalSeek = seek.extend({ blocks: z.int().min(1).max(512).describe("Bounded survey of 1–512 net blocks.") });
const exitWalk = z.strictObject({ outcome: z.literal("survey"),
  walkExits: z.literal([4, 8, 12]).describe("Check another nearby exit on witnessed dry ground. Maximum steps from the ending stance. No digging or placing.") });
const portal = z.strictObject({ outcome: z.literal("shape"), portal: z.enum(fieldItems.portals) });
const descend = z.enum(["auto","water_pour","water_clutch","boat_drop","cliff_stair","edge_blocks","avoid"]);
const operation = z.union([
  travel,
  z.strictObject({ outcome: z.literal("reach"), descent: z.union([descend, z.enum(["stairs","stronghold"])]), floorY: height }),
  seek,
  z.strictObject({ outcome: z.literal("survey"), stronghold: z.literal("portal_room"),
    clearEntrance: z.union([z.boolean(), z.literal(["roof","probe"])]).describe("False for walking, true for one two-high brick wall, roof to open one adjacent column of at most two bricks from solid ground, probe for roof and side access up to six masonry cuts in total. No general tunneling or Eye use.") }),
  z.strictObject({ outcome: z.literal("survey"), cave: z.enum(["iron","diamond","coal","lava"]), nearY: height }),
  z.strictObject({ outcome: z.literal("survey"), branch: z.enum(["iron","coal"]),
    nearY: height.describe("Deliberate short dig from an existing dry underground landing within two levels. Direct tasks only.") }),
  z.strictObject({ outcome: z.literal("survey"), scout: z.enum(["surface","lava","explore"]),
    blocks: z.int().min(0).max(512).describe("Net travel, 0–512 blocks.") }),
  z.strictObject({ outcome: z.literal("supply"), by: z.enum(["gather","craft","smelt"]), item: id, stock, at }),
  z.strictObject({ outcome: z.literal("supply"), pickup: id, gain: stock, at }),
  z.strictObject({ outcome: z.literal("supply"), buy: z.literal("arrow"), stock: z.int().min(1).max(128).describe("Carry 1–128 arrows in total."), at,
    maxEmeralds: smallCount(1, 8).describe("Total emeralds to spend, including any earned in the same visit."),
    maxSticks: z.int().min(0).max(256).describe("Spare sticks to sell only if needed, 0–256. Zero buys with carried emeralds only.") }),
  z.strictObject({ outcome: z.literal("supply"), freeSlots: smallCount(1, 36) }),
  z.strictObject({ outcome: z.literal("supply"), recover: z.literal("last_death"), at }),
  z.strictObject({ outcome: z.literal("engage"), hunt: id, gain: stock, at }),
  z.strictObject({ outcome: z.literal("engage"), attack: id, at }),
  z.strictObject({ outcome: z.literal("shape"), clear: id, at: point }),
  z.strictObject({ outcome: z.literal("shape"), place: id, at }),
  portal,
  z.strictObject({ outcome: z.literal("shape"), shelterSeconds: z.int().min(1).max(600).describe("1–600 seconds.") }),
  z.strictObject({ outcome: z.literal("use"), block: id, at }),
  z.strictObject({ outcome: z.literal("use"), item: id, at }),
  z.strictObject({ outcome: z.literal("use"), eye: z.enum(["locate","insert"]), at }),
  z.strictObject({ outcome: z.literal("use"), eye: z.literal("activate"),
    at: point.describe("One observed End portal frame on the ring."),
    maxEyes: z.literal([1,2,3,4,5,6,7,8,9,10,11,12]).describe("Limit for this ring. Fill only a fully funded ring. Stop outside the field.") }),
  z.strictObject({ outcome: z.literal("use"), eye: z.literal("search"),
    maxThrows: smallCount(1, 8).describe("Follow visible flights overland, recover drops and rethrow up to this many times including the first throw."),
    keepEyes: reserve }).describe("Reserve enough Eyes to fill the frames."),
  z.strictObject({ outcome: z.literal("use"), barter: z.literal("piglin"), maxIngots: stack, at }),
  z.strictObject({ outcome: z.literal("use"), sleep: z.enum(["anchor","portable"]) }),
  z.strictObject({ outcome: z.literal("use"), camp: z.enum(["establish","smelt","return","resupply","pack"]), batch: stock }),
]);
type Result = z.infer<typeof operation>;

const gathering = new Map([
  ["logs","gather_wood"], ["stone","mine_stone"], ["flint","gather_flint"],
  ["iron","mine_ore"], ["diamond","mine_ore"], ["coal","mine_ore"], ["food","gather_food"], ["water","fill_water"],
]);
function physical(result: Result | z.infer<typeof exitWalk>) {
  function skill(kind: string, target: string, count = 1, pos: z.infer<typeof at> = null) {
    return { kind, target, count, x: pos?.x ?? null, y: pos?.y ?? null, z: pos?.z ?? null };
  }
  switch (result.outcome) {
    case "reach":
      if ("landmark" in result) return skill("navigate", result.landmark, result.radius, result.at);
      if (result.descent === "stronghold") return skill("dig_down", "stronghold", result.floorY);
      return result.descent === "stairs" ? skill("dig_down", "staircase", result.floorY)
        : skill("descend_drop", result.descent, result.floorY);
    case "survey":
      if ("walkExits" in result) return skill("explore", "seek:Nearby exits", result.walkExits);
      if ("stronghold" in result) return skill("search_rooms", typeof result.clearEntrance === "string" ? "portal_room:" + result.clearEntrance : result.clearEntrance ? "portal_room:entrance" : "portal_room");
      if ("cave" in result) return skill("explore_cave", result.cave, result.nearY);
      if ("branch" in result) return skill("explore_cave", "branch:" + result.branch, result.nearY);
      if ("scout" in result) return skill("explore", result.scout, result.blocks);
      return skill("explore", "seek:" + (result.terrain === "here" ? "" : result.terrain + ":") + result.purpose.trim(),
        result.blocks, result.bearing);
    case "supply": {
      if ("buy" in result) return skill("trade", `arrow:${result.maxEmeralds}:${result.maxSticks}`, result.stock, result.at);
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
  path: z.array(title).min(1).max(4).describe("1–4 stage titles."), label: title, dependsOnPrevious: z.boolean(), result: operation,
});
const job = z.string().min(1).max(120).describe("Physical work ID, or $1 through $5 for a task in this submission.");
const masonryProbe = z.strictObject({
  outcome: z.literal("survey"), stronghold: z.literal("portal_room"), clearEntrance: z.literal("probe"),
}).describe("At nearby witnessed masonry only. One supported roof and side probe, up to six masonry cuts in total. No Eye use.");
const branch = z.strictObject({
  job: job.describe("Final physical job ID, $1–$5 for a new job, or $end1 or $end2 for an earlier first-level option in this list."),
  when: z.enum(["stopped","blind","partial","blocked","success"])
    .describe("Prefer stopped for one fallback if the last job is blocked, partial, blind or cancelled by a failed prerequisite."), next: z.union([travel, exitWalk, masonryProbe, conditionalSeek]),
});

// Field permissions select a locally checked lead. Only direct orders and
// onEnd alternatives accept points. Keep short stock limits as literals
// because the provider adapter removes minimum/maximum in strict mode.
const local = z.null().describe("Local choice only. Use a direct order for coordinates.");
const fieldBlocks = z.int().min(0).max(512).describe("Net blocks, 0–512.");
function supply(by: "gather" | "smelt" | "craft", items: readonly string[], amount = stack) {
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
const encounterLimits = {
  radius: smallCount(2, 18), ticks: z.int().min(20).max(600).describe("20–600 ticks."),
  keepArrows: reserve,
};
const encounter = z.union([
  z.strictObject({ revoke: z.literal(true) }),
  z.strictObject({ target: z.literal("blaze"), job, ...encounterLimits, arrows: smallCount(0, 16) }),
  z.strictObject({ target: z.literal("enderman"), job, ...encounterLimits, arrows: z.literal(0) }),
]);
const revision = z.strictObject({
  rationale: z.string().min(1).max(400).describe("Brief public purpose and what changed, 1–400 characters."),
  memoryNotes: z.string().max(1200).describe("Open question, priorities or budget to retain, up to 1200 characters. Empty to keep existing intent."),
  replaceQueue: z.boolean(), excavationMode: z.enum(["safe_staircase", "fast"]),
  combatStance: z.enum(["auto", "aggressive", "defensive", "flee", "shelter"]),
  descentMethod: descend, waitStyle: z.enum(["auto","still","inspect","admire","playful"]),
  goalComplete: z.boolean(),
  tasks: z.array(action).max(5),
  standing,
  fieldWork: permissions,
  onEnd: z.array(branch).max(3).nullable().describe("Pre-authorize a next route now for a short or dependent chain. Use stopped for any unsuccessful exit and success separately. Null keeps existing rules on append."),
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
export type Plan = Omit<Revision, "tasks" | "fieldWork" | "onEnd" | "standing"> & {
  standing?: Revision["standing"];
  tasks: (Activity & Omit<z.infer<typeof action>, "result">)[];
  fieldWork: FieldRule[] | null;
  onEnd: Alternatives | null;
  observation: ObservationRequest | null;
  reference?: ReferenceRequest | null;
};

function validResult(r: Result | z.infer<typeof exitWalk>) {
  if ("purpose" in r && r.terrain === "here" && r.purpose.trim() === "Nearby exits") return false;
  if ("purpose" in r && /^(?:seek|surface|underground):/.test(r.purpose.trim())) return false;
  return !("by" in r && r.by === "gather" && r.item.replace(/^minecraft:/, "") === "water" && r.stock !== 1);
}

export function parsePlan(value: Record<string, unknown>, hasWork: boolean, custom: boolean, wiki = false): Plan | string {
  const { observation: asked, reference: lookup, ...rest } = value;
  if (!wiki && "reference" in value) return "Reference lookups are disabled.";
  const reference = parseReference(lookup);
  if (typeof reference === "string") return reference;
  const parsed = revision.safeParse({ standing: null, ...rest });
  if (!parsed.success) return describeToolIssue(planTool.parameters, parsed.error.issues[0]!);
  const observation = parseObservation(asked);
  if (typeof observation === "string") return observation;
  const r = parsed.data;
  if (r.goalComplete) {
    if (!custom || r.tasks.length || r.fieldWork?.length || r.encounter || r.onEnd?.length || !r.rationale.trim())
      return "Only report a completed custom goal with evidence and no more actions.";
  } else if (!r.tasks.length && (r.replaceQueue || !hasWork)) return "Give an idle player work. Only keep existing work with an empty task list.";
  if (r.tasks[0]?.dependsOnPrevious) return "The first task cannot depend on a preceding task.";
  const invalid = r.tasks.findIndex(t => !validResult(t.result));
  if (invalid >= 0) return "purpose" in r.tasks[invalid]!.result
    ? `Invalid tasks.${invalid}.result.purpose (use a short name without a terrain or seek prefix).`
    : `Invalid tasks.${invalid}.result.stock (request one filled bucket).`;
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
  const e = plan.encounter;
  const encounter = e && "job" in e ? { ...e, job: resolve(e.job) } : e;
  if (encounter && "job" in encounter && !encounter.job)
    return "Use a physical work ID visible at the decision, or $1 through the last newly submitted task.";
  if (!plan.onEnd) return { onEnd: null, encounter };
  const onEnd: (Omit<Alternatives[number], "next"> & {
    next: Activity & { id: string; dependsOnPrevious: false };
  })[] = [];
  const roots = new Map<string, string>();
  for (const [i, rule] of plan.onEnd.entries()) {
    const child = rule.job.startsWith("$end");
    const job = child ? roots.get(rule.job) : resolve(rule.job);
    if (job === undefined) return "Use $end1 or $end2 only after the referenced first-level option in this submission.";
    if (!job) return "Use a physical work ID visible at the decision, or $1 through the last newly submitted task.";
    const n = rule.next;
    if (rule.when === "blind") {
      // An impossible duplicate must not shift a later option onto the
      // wrong parent. Bind ordinals before compacting wire IDs.
      const parent = child ? plan.onEnd[Number(rule.job.slice(4)) - 1]?.next :
        live.find(t => t.id === job) ?? plan.tasks.find((_,j) => job === planId + "-" + (j + 1));
      const impossible = parent && (parent.kind !== "explore" || !parent.target.startsWith("seek:")
        || parent.target === "seek:Nearby exits");
      if (impossible && plan.onEnd.some(o => o.job === rule.job && o.when === "partial"
          && o.next.kind === n.kind && o.next.target === n.target && o.next.count === n.count
          && o.next.x === n.x && o.next.y === n.y && o.next.z === n.z)) continue;
    }
    const id = `${planId}-end-${onEnd.length + 1}`;
    if (!child) roots.set("$end" + (i + 1), id);
    onEnd.push({ job, when: rule.when, next: { ...n, id, dependsOnPrevious: false } });
  }
  return { onEnd, encounter };
}
