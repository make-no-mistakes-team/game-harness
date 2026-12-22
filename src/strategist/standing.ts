import { z } from "zod";
import type { Plan } from "./outcomes.ts";
import type { Order } from "./work-buffer.ts";

const limits = z.strictObject({
  radius: z.literal(Array.from({ length: 24 }, (_, i) => i + 1))
    .describe("1–24 blocks from the first recovery stance, fixed even after a detour."),
  ticks: z.int().min(1).max(1_200).describe("1–1200 game ticks from first recovery, including interruptions."),
  cuts: z.literal(0),
  placements: z.literal(0),
});

export const standing = z.union([z.literal("off"), limits]).nullable().describe(
  "Bound local recovery for the new orders. Null allows 16 blocks and 900 ticks. Off declines. "
  + "The original quantity, destination and safety constraints still apply. No new cuts, placements or attacks.");

export const defaultLimits = Object.freeze({ radius: 16, ticks: 900, cuts: 0, placements: 0 } as const);

export interface Standby {
  job: string;
  radius: number;
  ticksLeft: number;
  attempts: number;
  phase: "evaluating" | "moving" | "observing" | "interrupted" | "exhausted";
  reason: string;
}

export type RecoveryReview = { job: string; why: "started" | "repeated" | "expiring" | "exhausted" };

// These are review triggers, never a forecast of productive work. Time is
// the actor's remaining allowance. Reissuing a label cannot extend it.
export class RecoveryWindow {
  private readonly reviewed = new Map<string, number>();

  inspect(state: Standby | undefined, active: Order | null | undefined, leadSec: number): RecoveryReview | undefined {
    if (!state || active?.source !== "model" || state.job !== active.id || !eligible.has(active.kind)
        || !Number.isInteger(state.ticksLeft) || state.ticksLeft < 0 || state.ticksLeft > 1_200
        || !Number.isInteger(state.attempts) || state.attempts < 0) return;
    const why = state.phase === "exhausted" || !state.ticksLeft ? "exhausted"
      : state.ticksLeft <= (leadSec + 2) * 20 ? "expiring"
      : state.attempts >= 2 ? "repeated" : "started";
    if ((this.reviewed.get(state.job) ?? -1) >= this.rank(why)) return;
    return { job: state.job, why };
  }

  private rank(why: RecoveryReview["why"]) {
    return { started: 0, repeated: 1, expiring: 2, exhausted: 3 }[why];
  }

  acknowledge(review: RecoveryReview) {
    this.reviewed.set(review.job, this.rank(review.why));
    if (this.reviewed.size > 32) this.reviewed.delete(this.reviewed.keys().next().value!);
  }

  reset() { this.reviewed.clear(); }
}

const eligible = new Set(["explore", "explore_cave", "navigate", "gather_wood", "mine_stone",
  "mine_ore", "gather_flint", "search_rooms", "hunt_entity", "collect_drops"]);

type Goal = Pick<Order, "kind" | "target" | "count" | "pos">;

function sameGoal(a: Goal, b: Goal) {
  return a.kind === b.kind && a.count === b.count && (a.target === b.target || a.kind === "navigate")
    && (a.pos === b.pos || !!a.pos && !!b.pos && a.pos.every((n, i) => n === b.pos?.[i]));
}

// Only the new ordinal is named. Quantity, subject and destination remain
// on the physical order, so a grant cannot override them. The actor is the
// final authority on which tasks actually started or became aliases.
export function compileIntents(plan: Pick<Plan, "tasks" | "standing">, planId: string,
    current: readonly Order[], ordinary: boolean) {
  if (!ordinary || !plan.tasks.length) return {};
  const bounds = plan.standing ?? defaultLimits;
  let known: Goal[] = current.filter(order => order.source === "model");
  const intents = plan.tasks.flatMap((task, index) => {
    if (bounds === "off") return [];
    const goal: Goal = { kind: task.kind, target: task.target, count: task.count,
      pos: task.x === null || task.y === null || task.z === null ? undefined : [task.x, task.y, task.z] };
    if (known.some(other => sameGoal(goal, other))) return [];
    // Distinct intervening work can justify a physical return. Java
    // discards any proposal which resolves to an existing physical ID.
    known = [goal];
    if (!eligible.has(task.kind)) return [];
    return [{ job: `${planId}-${index + 1}`, ...bounds }];
  });
  return { intents };
}
