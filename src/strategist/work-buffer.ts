import type { FieldRule } from "./field-work.ts";

export interface Order {
  id: string;
  source: string;
  kind: string;
  target: string;
  count: number;
  prerequisite?: string;
}

interface Snapshot {
  activeTask?: Order | null;
  queuedTasks: Order[];
  modelOrders?: { workId: string }[];
  fieldWork?: FieldRule[];
  activeFurnace?: { remainingSec: number };
  inventory: Record<string, number>;
  combat?: { foodCount?: number; rawMeat?: number };
}

export function itinerary(state: Snapshot): Order[] {
  return [state.activeTask, ...state.queuedTasks].filter((work): work is Order =>
    !!work && (work.source === "field" || work.source === "model"
      && (!state.modelOrders || state.modelOrders.some(slot => slot.workId === work.id))));
}

// Estimate whether an idle permission can cover a handoff. Java still checks
// the actual inventory, witnesses and feasibility every time a rule can fire.
function reserve(rule: FieldRule, state: Snapshot, orders: Order[]) {
  if (rule.when !== "idle" || rule.kind === "cast_portal") return false; // Requires a funded site.
  if (orders.some(t => t.kind === rule.kind && t.target === rule.target && t.count >= rule.count)) return false;
  const inv = state.inventory;
  const count = (id: string) => inv[id] ?? 0;
  switch (rule.kind) {
    case "fill_water": return count("water_bucket") === 0 && count("bucket") > 0;
    case "mine_stone": return count("cobblestone") + count("cobbled_deepslate") + count("blackstone") < rule.count;
    case "gather_food": return (state.combat?.foodCount ?? 0) + (state.combat?.rawMeat ?? 0) < rule.count;
    case "gather_wood": return Object.keys(inv).reduce((n, k) =>
      n + (/_log$|_wood$|_stem$|_hyphae$/.test(k) ? count(k) : 0), 0) < rule.count;
    case "mine_ore": return count(rule.target === "iron" ? "raw_iron" : rule.target) < rule.count;
    case "gather_flint": return count("flint") < rule.count;
    default: return true;
  }
}

export interface WorkBuffer {
  state: "empty" | "uncovered" | "buffered" | "cooking";
  leadSec: number;
  orders: number;
  idleOptions: number;
  tailId?: string;
}

/** One per model session. Learn from actual order replies, since a short
 * preference-only reply can be much faster than preparing the next orders. */
export class PlanningWindow {
  private samples: number[] = [];
  private askedTail?: string;

  recordOrders(elapsedMs: number) {
    this.samples.push(elapsedMs);
    if (this.samples.length > 8) this.samples.shift();
  }

  inspect(snapshot: Snapshot): WorkBuffer {
    const samples = [...this.samples].sort((a, b) => a - b);
    const p80 = samples[Math.ceil(samples.length * .8) - 1] ?? 15_000;
    const leadSec = Math.min(30, Math.max(5, Math.ceil(p80 / 1000) + 1));
    const orders = itinerary(snapshot);
    const idleOptions = snapshot.fieldWork?.filter(rule => reserve(rule, snapshot, orders)).length ?? 0;
    const independent = orders.slice(1).some(order => !order.prerequisite);
    const cooking = snapshot.activeTask?.kind === "smelt" && (snapshot.activeFurnace?.remainingSec ?? 0) > leadSec;
    const state = !orders.length ? "empty" : independent || idleOptions ? "buffered" : cooking ? "cooking" : "uncovered";
    return { state, leadSec, orders: orders.length, idleOptions, tailId: orders.at(-1)?.id };
  }

  // A dependent chain can disappear at a single failure. Ask once per
  // exposed tail, even as the head changes or a local prerequisite runs.
  schedule(buffer: WorkBuffer) {
    if (buffer.state === "cooking" || buffer.state === "buffered") this.askedTail = undefined;
    const replenish = buffer.state === "uncovered" && buffer.tailId !== this.askedTail;
    return {
      replenish,
      cooldownMs: replenish ? Math.max(8_000, 20_000 - buffer.leadSec * 1000) : 18_000,
      reviewMs: Math.max(20_000, 2_000 * buffer.leadSec),
    };
  }

  requested(buffer: WorkBuffer) {
    this.askedTail = buffer.state === "uncovered" ? buffer.tailId : undefined;
  }

  reset() { this.askedTail = undefined; }
}

export function continuityPrompt(buffer: WorkBuffer) {
  if (buffer.state !== "empty" && buffer.state !== "uncovered") return "";
  const reason = buffer.state === "empty"
    ? "No direct orders remain. Choose useful work now."
    : "The remaining work has no clear independent follow-on. One failure can end a dependent chain.";
  return `${reason} Plan for roughly ${buffer.leadSec}s of reply delay. When useful, append an independent next result with replaceQueue=false or authorize an idle fieldWork alternative that will still be needed if this work ends early. Nearby rules need a matching lead. Avoid duplicate spending or busywork. Wait for fresh evidence when no safe next step is known.`;
}
