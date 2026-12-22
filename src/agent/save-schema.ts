import { z } from "zod";

// Portable historical descriptors have no input or spending authority.
export const dimensions = z.enum(["minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"]);
const tick = z.int().min(0).max(2_147_483_647);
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

const place = z.strictObject({
  tick: z.int().nonnegative(), life: z.int().positive(), visit: z.int().positive().optional(),
  dimension: z.enum(["minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"]),
});
const historyLine = z.strictObject({
  at: place, proposal: z.string().max(8000), result: z.string().max(3000),
});
export const strategicReconnect = z.strictObject({
  v: z.literal(1), notes: z.string().max(1200), recent: z.array(historyLine).max(128),
  interrupted: z.array(z.strictObject({ kind: z.string().max(64), target: z.string().max(100), count: z.int() })).max(16),
}).refine(value => Buffer.byteLength(JSON.stringify(value)) <= 16_384);
export type StrategicReconnect = z.infer<typeof strategicReconnect>;
