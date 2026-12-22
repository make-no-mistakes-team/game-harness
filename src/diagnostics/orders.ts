import { readFile } from "node:fs/promises";
import path from "node:path";
import { z } from "zod";
import { privateJson } from "../minecraft/client.ts";

// A single coordinate-free skill. A diagnostic never generates follow-up orders.
const targets = {
  cast_portal: /^(shore|frame)$/,
  gather_wood: /^logs$/,
  mine_stone: /^stone$/,
  mine_ore: /^(iron|coal|diamond)$/,
  gather_food: /^food$/,
  gather_flint: /^flint$/,
  fill_water: /^water$/,
  explore_cave: /^(iron|coal|diamond|lava)$/,
  explore: /^(surface|lava|explore)$/,
  descend_drop: /^(auto|water_pour|water_clutch|boat_drop|cliff_stair|edge_blocks|avoid)$/,
  craft: /^[a-z0-9_]+$/,
  smelt: /^[a-z0-9_]+$/,
  gather_block: /^[a-z0-9_]+$/,
  collect_drops: /^[a-z0-9_]+$/,
  hunt_entity: /^[a-z0-9_]+$/,
  engage: /^[a-z0-9_]+$/,
};
export type DiagnosticOrder = { kind: keyof typeof targets; target: string; count: number };

export function diagnosticOrderFor(lane: "pool" | "incident-replay" | undefined, text: string | undefined,
    revealOres: boolean): DiagnosticOrder | undefined {
  if (lane && revealOres) throw new Error("--diagnostic-reveal-ores requires an explicit model in the ordinary slot.");
  if (lane !== "incident-replay") {
    if (text !== undefined) throw new Error("--diagnostic-order is only available with --replay-incident.");
    return lane === "pool" ? { kind: "cast_portal", target: "shore", count: 1 } : undefined;
  }
  return parseDiagnosticOrder(text);
}

function parseDiagnosticOrder(text: string | undefined): DiagnosticOrder {
  const match = text?.match(/^([a-z_]+):([a-z0-9_]{1,100}):(0|-?[1-9]\d{0,2})$/);
  if (!match || !Object.hasOwn(targets, match[1]!))
    throw new Error(`--replay-incident requires --diagnostic-order KIND:TARGET:COUNT. Choose one of ${Object.keys(targets).join(", ")}.`);
  const kind = match[1] as DiagnosticOrder["kind"], target = match[2]!, count = Number(match[3]);
  const valid = kind === "explore_cave" || kind === "descend_drop" ? count >= -64 && count <= 319
    : kind === "cast_portal" || kind === "fill_water" || kind === "engage" ? count === 1
    : count >= 1 && count <= (kind === "explore" ? 512 : 64);
  if (!targets[kind].test(target) || !valid) throw new Error("Invalid target or count for --diagnostic-order.");
  return { kind, target, count };
}

const basis = z.object({
  tick: z.number().int().positive(), life: z.number().int().positive(), visit: z.number().int().positive(),
  dimension: z.string().min(1),
});
const state = basis.extend({
  v: z.literal(2), run: z.string(), goal: z.string(),
  appliedPlan: z.object({ planId: z.string(), accepted: z.boolean() }).optional(),
  recentReceipts: z.array(z.object({ id: z.string(), outcome: z.string(), tick: z.number().int() })),
});

function plan(run: string, from: z.infer<typeof basis>, order?: DiagnosticOrder) {
  return {
    v: 2, run, planId: "diagnostic",
    basisTick: from.tick, basisLife: from.life, basisVisit: from.visit, basisDimension: from.dimension,
    basisWorkIds: [], rationale: order ? "One prepared diagnostic order" : "Exercise immediate defensive reactions",
    replaceQueue: !!order, goalComplete: false, excavationMode: "safe_staircase", combatStance: "auto",
    ...(order?.kind === "descend_drop" ? { descentMethod: order.target } : {}),
    tasks: order ? [{ ...order, x: null, y: null, z: null, dependsOnPrevious: false }] : [],
  };
}

const command = (order: DiagnosticOrder) => `${order.kind}:${order.target}:${order.count}`;

/** The standalone combat and descent arenas always start on the first Overworld visit. */
export async function writeArenaPlan(dir: string, descent?: {
  descentMethod: string; target: string; targetFloorY: number; rationale: string;
}) {
  const order = descent && parseDiagnosticOrder(`descend_drop:${descent.target}:${descent.targetFloorY}`);
  if (descent && descent.descentMethod !== order?.target) throw new Error("Conflicting diagnostic descent methods.");
  const wire = plan(path.basename(dir), { tick: 1, life: 1, visit: 1, dimension: "minecraft:overworld" }, order);
  if (descent) wire.rationale = descent.rationale;
  await privateJson(path.join(dir, "strategist", "plan.json"), wire);
  return order ? command(order) : "combat:auto";
}

async function snapshot(dir: string) {
  try {
    const current = state.parse(JSON.parse(await readFile(path.join(dir, "strategist", "state.json"), "utf8")));
    return current.run === path.basename(dir) ? current : null;
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return null;
    throw error;
  }
}

export async function diagnosticAccepted(dir: string) {
  const current = await snapshot(dir);
  return current?.appliedPlan?.planId === "diagnostic" && current.appliedPlan.accepted;
}

/** The saved player may start in another dimension or respawn from an inherited death screen.
 * Bind the only grant to the actual visit. Never silently retry on a new life. */
export class DiagnosticTrial {
  private issued?: ReturnType<typeof plan>;
  constructor(private readonly dir: string, readonly order: DiagnosticOrder) {}

  get command() { return command(this.order); }

  async accepted() {
    return !!this.issued && diagnosticAccepted(this.dir);
  }

  async observe(progressTick: number) {
    const current = await snapshot(this.dir);
    if (!current) return progressTick < 400 ? undefined : "No observation from the diagnostic actor.";
    if (progressTick - current.tick > 400) return "No current observation from the diagnostic actor.";
    if (!this.issued) {
      this.issued = plan(current.run, current, this.order);
      await privateJson(path.join(this.dir, "strategist", "plan.json"), this.issued);
      return;
    }
    const issued = this.issued;
    if (current.life !== issued.basisLife) return "The diagnostic life ended.";
    if (current.visit !== issued.basisVisit || current.dimension !== issued.basisDimension) {
      // The portal landing controller owns several seconds after transfer.
      // Let the client issue its claim after landing, without sending another order.
      if (current.goal === "nether_portal" && current.dimension === "minecraft:the_nether") return;
      return "The diagnostic visit ended without a goal claim.";
    }
    if (current.appliedPlan?.planId !== issued.planId)
      return current.tick - issued.basisTick > 400 ? "No acknowledgment of the diagnostic order." : undefined;
    if (!current.appliedPlan.accepted) return "The actor declined the diagnostic order.";
    const receipt = current.recentReceipts.find(r => r.id === `${issued.planId}-1` && r.outcome !== "interrupted");
    // Let the client publish any resulting goal claim before stopping on a receipt.
    if (receipt && progressTick > receipt.tick + 20)
      return `The diagnostic order ended (${receipt.outcome}) without reaching the selected milestone.`;
  }
}
