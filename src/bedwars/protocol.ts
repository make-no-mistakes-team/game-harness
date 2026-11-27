import { open } from "node:fs/promises";
import { z } from "zod";

export const slotIds = ["red", "blue", "green", "yellow"] as const;
export const slotIdSchema = z.enum(slotIds);
export const profileNameSchema = z.string().regex(/^[A-Za-z0-9_]{3,16}$/);
const sequence = z.int().nonnegative();

export const observationSchema = z.object({
  match_id: z.string(), slot_id: slotIdSchema, sequence, observed_at: sequence, client_boot_id: z.uuid(),
  connected: z.boolean(), life: z.enum(["loading", "alive", "dead", "eliminated"]), life_id: sequence,
  screen: z.string(), can_respawn: z.boolean(),
  command: z.object({
    sequence, status: z.enum(["idle", "running", "applied", "rejected"]), reason: z.string().nullable().optional(),
  }).nullable().optional(),
}).passthrough();
export type BedWarsObservation = z.infer<typeof observationSchema>;
export const frameSchema = z.object({
  sequence, captured_at: sequence, life_id: sequence, client_boot_id: z.uuid(),
  match_id: z.string(), slot_id: slotIdSchema, screen: z.string(), sha256: z.string().regex(/^[a-f0-9]{64}$/),
});

export const actionSchema = z.discriminatedUnion("kind", [
  z.strictObject({
    kind: z.literal("input"), ticks: z.int().min(1).max(100),
    yaw_delta: z.number().min(-180).max(180).optional(), pitch_delta: z.number().min(-90).max(90).optional(),
    forward: z.boolean().optional(), back: z.boolean().optional(), left: z.boolean().optional(), right: z.boolean().optional(),
    jump: z.boolean().optional(), sneak: z.boolean().optional(), sprint: z.boolean().optional(),
    attack: z.boolean().optional(), use: z.boolean().optional(), slot: z.int().min(0).max(8).optional(),
  }),
  z.strictObject({ kind: z.literal("respawn") }),
  z.strictObject({ kind: z.literal("get_wool") }),
  z.strictObject({ kind: z.literal("survey") }),
  z.strictObject({ kind: z.literal("fight"), opponent: profileNameSchema }),
  z.strictObject({
    kind: z.literal("break_bed"), x: z.int().min(-30_000_000).max(30_000_000),
    y: z.int().min(-2048).max(2048), z: z.int().min(-30_000_000).max(30_000_000),
  }),
  z.strictObject({
    kind: z.literal("bridge"), direction: z.enum(["north", "south", "east", "west"]),
    blocks: z.int().min(1).max(32),
  }),
]);
export const planSchema = z.strictObject({ actions: z.array(actionSchema).min(1).max(4) });
export type BedWarsAction = z.infer<typeof actionSchema>;

export const eventSchema = z.object({
  schema_version: z.literal(1), sequence, tick: sequence, type: z.string().min(1).max(40),
  player: profileNameSchema.optional(), winner: profileNameSchema.nullable().optional(), reason: z.string().optional(),
}).passthrough();
export type BedWarsEvent = z.infer<typeof eventSchema>;

export async function readBounded(file: string, maxBytes: number) {
  const handle = await open(file, "r").catch((error: NodeJS.ErrnoException) => {
    if (error.code !== "ENOENT") throw error;
    return null;
  });
  if (!handle) return null;
  try {
    const stat = await handle.stat();
    if (!stat.isFile() || stat.size < 1 || stat.size > maxBytes) return null;
    const bytes = await handle.readFile();
    if (bytes.length > maxBytes) return null;
    return { bytes, modifiedAt: stat.mtimeMs };
  } finally { await handle.close(); }
}
