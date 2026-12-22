import type { Tool } from "@oh-my-pi/pi-ai";
import { z } from "zod";
import { describeToolIssue } from "../shared/tool-issue.ts";

export const dimensions = z.enum(["minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"]);
const token = z.string().regex(/^[A-Za-z0-9_][A-Za-z0-9_:-]{0,95}$/);
const views = z.enum(["self", "work", "places", "passages", "encounters", "effects", "events", "options"]);
const tick = z.int().min(0).max(2_147_483_647);
const query = z.strictObject({
  view: views,
  subject: token.nullable().default(null).describe("Exact kind, item, entity, work ID or evidence reference."),
  dimension: dimensions.nullable().default(null).describe("Defaults to here. Other dimensions are historical."),
  since: z.union([z.literal("last-revision"), tick]).nullable().default(null),
  until: tick.nullable().default(null),
  near: z.string().regex(/^(here|[ep][0-9]+)$/).nullable().default(null).describe("Here or a known site/event reference."),
  radius: z.int().min(1).max(2048).nullable().default(null).describe("Blocks around near or here."),
  outcome: token.nullable().default(null),
  sort: z.enum(["latest", "earliest", "highest", "lowest", "nearest", "summary"]).nullable().default(null),
  limit: z.int().positive().nullable().default(null)
    .describe("Requested row count. The reader returns up to eight rows per page. Use its cursor to ask for the next page."),
  cursor: z.string().regex(/^[a-f0-9]{24}-[0-9]{1,6}$/).nullable().default(null)
    .describe("Repeat the same selection with the returned cursor to page older evidence."),
});
const inspection = z.strictObject({ queries: z.array(query).min(1).max(4) });
const watchId = z.string().regex(/^[a-z][a-z0-9_-]{0,23}$/)
  .describe("Start with a lowercase letter. Use up to 24 lowercase letters, digits, underscores or hyphens.");
const watchFields = {
  id: watchId,
  ticks: z.int().min(1).max(24000).describe("Expiry after 1–24000 game ticks from the decision, within this visit."),
  rearm: z.boolean().describe("False for one shot. True to notify on later changes."),
};
const unused = z.null().default(null);
const watch = z.union([
  z.strictObject({ when: z.literal("sighted"), ...watchFields,
    subject: token.describe("Entity or drop."), threshold: z.literal([5, 12, 28, 56]).describe("Range in blocks.") }),
  z.strictObject({ when: z.literal("health_below"), ...watchFields, subject: unused,
    threshold: z.literal(Array.from({ length: 20 }, (_, i) => i + 1)).describe("Health in HP, 1–20.") }),
  z.strictObject({ when: z.literal("stalled"), ...watchFields, subject: unused,
    threshold: z.int().min(1).max(2400).describe("Work ticks without progress, 1–2400.") }),
  z.strictObject({ when: z.enum(["stock_changed", "place_changed"]), ...watchFields,
    subject: token.describe("Exact item for stock changes or site kind for place changes."), threshold: unused }),
  z.strictObject({ when: z.literal("receipt"), ...watchFields,
    subject: token.nullable().default(null).describe("Task kind, work ID or null for any result."), threshold: unused }),
]);
const observation = z.strictObject({
  read: z.array(query.extend({ cursor: unused })).max(4).nullable().default(null),
  watches: z.array(watch).max(6).nullable().default(null),
  remove: z.array(watchId).max(6).nullable().default(null),
}).nullable().describe("Optional future readings and watches for this visit. A list replaces that list on acceptance, [] clears it, null preserves it. Use remove to retire watches by ID.");

export type Inspection = z.output<typeof inspection>;
export type Query = z.output<typeof query>;
export type Watch = z.output<typeof watch>;
export type ObservationRequest = NonNullable<z.output<typeof observation>>;

// Strict tools send nulls explicitly. Allow omitted nullable selectors when
// reading a portable request, with the same limits and no extra properties.
function parameters(schema: z.ZodType) {
  const { $schema, ...json } = z.toJSONSchema(schema, { override: ({ jsonSchema }) => { delete jsonSchema.default; } });
  return json;
}

export const observationParameter = parameters(observation);
export const inspectWorldTool: Tool = {
  name: "inspect_world",
  strict: true,
  description: "Read one batch of the player's observed evidence, without actions or new sensing. Use null for unused selectors.",
  parameters: parameters(inspection),
};

export const observationPrompt = `Observation memory is sampled. Older evidence may have changed. An omitted sighting, an estimated position and a lost contact cannot establish absence or death. Inventory deltas require stable counts and do not identify their cause. A passage records an approach in one direction. Recheck footing and access.
When offered, inspect_world reads one batch before a decision. For example, ask for places with subject spawner and sort highest, passages with outcome partial near a site reference, or encounters since last-revision. Use events with an evidence reference for detail. Set unused fields to null. Ask for up to four views, each page returns at most eight rows. The observation field on submit_survival_plan can request future readings and up to six watches. A sighted watch for blaze with threshold 12 asks for a notice only. A watch never permits an action.`;

function validSelection(q: Query) {
  return typeof q.since !== "number" || q.until === null || q.since <= q.until;
}

export function parseInspection(value: unknown): Inspection | string {
  const result = inspection.safeParse(value);
  return result.success && result.data.queries.every(validSelection) ? result.data
    : "Request 1–4 views (self, work, places, passages, encounters, effects, events or options), with positive limits. Pages hold at most eight rows. Use IDs, game ticks, blocks and null for unused filters.";
}

export function parseObservation(value: unknown): ObservationRequest | null | string {
  if (value == null) return null;
  const result = observation.safeParse(value);
  if (!result.success) return describeToolIssue(observationParameter, result.error.issues[0]!, "observation");
  if (!result.data) return null;
  const { read, watches, remove } = result.data;
  if (read?.some(q => !validSelection(q))) return "Use an ordered time range in future readings.";
  const ids = [...(remove ?? []), ...(watches ?? []).map(w => w.id)];
  if (new Set(ids).size !== ids.length) return "Use distinct watch IDs. Do not remove and register the same ID.";
  return result.data;
}

// The only portable data. No arbitrary labels, run or job IDs, model text,
// inventory, evidence of completion or active claims survive a handoff.
const coordinate = z.int().min(-30_000_000).max(30_000_000);
const height = z.int().min(-128).max(512);
const point = z.tuple([coordinate, height, coordinate]);
export const historicalPlace = z.strictObject({
  dimension: dimensions, tick, x: coordinate, y: height, z: coordinate,
  kind: z.enum([
    "nether_portal", "end_portal", "end_exit", "end_portal_frame", "end_gateway", "end_fountain_clue",
    "nether_fortress_clue", "masonry_highest", "masonry_lowest", "masonry_clear_above", "bastion_clue",
    "stronghold_clue", "village_clue", "building_clue", "ancient_city_clue", "end_city_clue", "farm_clue",
    "lava_bank_clue", "lava_sighting", "water_bank", "still_water", "still_lava", "chest", "spawner",
    "trial_spawner", "vault", "obsidian", "reserved_obsidian", "crying_obsidian", "gold_ore", "ancient_debris",
    "brewing_stand", "enchanting_table", "bed", "hay_block", "rail", "iron", "coal", "diamond",
    "cave_entrance", "camp_bed", "camp_chest", "camp_furnace", "arrival", "departure",
  ]),
});
export const historicalPassage = z.strictObject({
  dimension: dimensions, tick, from: point, to: point,
  kind: z.enum(["explore", "explore_cave", "navigate", "dig_down", "descend_drop", "staircase", "approach"]),
  outcome: z.enum(["partial", "failed", "blocked", "refused", "replaced", "skipped", "timeout", "interrupted", "sampled", "dug"]),
});
const history = z.strictObject({
  v: z.literal(1), places: z.array(historicalPlace).max(64), passages: z.array(historicalPassage).max(32),
});
export type ObservationHistory = z.output<typeof history>;
export function isObservationHistory(value: unknown): value is ObservationHistory {
  return history.safeParse(value).success;
}
