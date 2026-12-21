import type { FieldRule } from "./field-work.ts";

export interface Order {
  id: string;
  source: string;
  kind: string;
  target: string;
  count: number;
  prerequisite?: string;
  pos?: readonly number[];
  knownEmpty?: boolean;
}

interface Snapshot {
  activeTask?: Order | null;
  queuedTasks: Order[];
  modelOrders?: { workId: string }[];
  fieldWork?: (FieldRule & { after?: string })[];
  activeFurnace?: { remainingSec: number };
  recentReceipts?: { id: string; outcome: string }[];
  inventory: Record<string, number>;
  combat?: { foodCount?: number; rawMeat?: number };
  environment?: { oreDeposits?: Record<string, { sites?: { access: string }[] }> };
}

// Treat alternative verbs for the same inventory total as one objective.
// Never change the actual order, which can still specify a different site.
type Target = Pick<Order, "kind" | "target" | "count">;
function stockKey(work: Target) {
  const item = work.target.trim().toLowerCase().replace(/^minecraft:/, "");
  if (work.kind === "mine_stone" || work.kind === "gather_block" && ["stone", "cobblestone"].includes(item))
    return "stone";
  if (work.kind === "mine_ore" || work.kind === "gather_block") {
    if (item === "logs" || item === "log") return "gather_wood";
    const ore = item.replace(/^deepslate_/, "").replace(/_ore$/, "");
    if (ore === "iron" || ore === "raw_iron") return "raw_iron";
    if (ore === "coal" || ore === "diamond") return ore;
  }
  if (["gather_food", "gather_wood", "fill_water", "gather_flint"].includes(work.kind)) return work.kind;
  if (work.kind === "smelt") {
    if (["iron", "raw_iron"].includes(item)) return "smelt:iron_ingot";
    if (["gold", "raw_gold"].includes(item)) return "smelt:gold_ingot";
    if (["food", "meat"].includes(item)) return "smelt:raw_meat";
  }
  if (["craft", "smelt", "gather_block"].includes(work.kind)) return work.kind + ":" + item;
}

function covered(target: Target, earlier: Order[]) {
  const key = stockKey(target);
  return key !== undefined && earlier.some(t => stockKey(t) === key && t.count >= target.count);
}

// Estimate the time a queued order can cover, never remove it. Material
// already in the pack might still be spent before its check runs.
function addsWork(order: Order, earlier: Order[], state: Snapshot) {
  if (container(order)) {
    if (order.knownEmpty) return false;
    return !earlier.some(other => container(other)
      && (!order.pos || !other.pos || order.pos.every((n, i) => n === other.pos?.[i])));
  }
  if (covered(order, earlier)) return false;
  const key = stockKey(order);
  if (!key || order.count < 1) return true;
  const id = key.includes(":") ? key.slice(key.indexOf(":") + 1) : key;
  switch (id) {
    case "gather_wood": case "gather_flint": case "gather_food": case "fill_water": case "stone":
      return reserve({ when: "idle", kind: id === "stone" ? "mine_stone" : id, target: order.target,
        count: order.count }, state, []);
    default: return (state.inventory[id] ?? 0) < order.count;
  }
}

function container(order: Order) {
  return order.kind === "interact_block"
    && ["container", "chest", "trapped_chest", "ender_chest", "barrel"].includes(order.target.replace(/^minecraft:/, ""));
}

export function itinerary(state: Snapshot): Order[] {
  return [state.activeTask, ...state.queuedTasks].filter((work): work is Order =>
    !!work && (work.source === "field" || work.source === "model"
      && (!state.modelOrders || state.modelOrders.some(slot => slot.workId === work.id))));
}

// Estimate whether an idle permission can cover a handoff. Java still checks
// the actual inventory, witnesses and feasibility every time a rule can fire.
function reserve(rule: FieldRule, state: Snapshot, orders: Order[]) {
  // Neither a possible site nor an uncollected vein guarantees coverage.
  if (rule.when !== "idle" || rule.kind === "cast_portal" || rule.kind === "smelt") return false;
  if (covered(rule, orders) || orders.some(t => t.kind === rule.kind && t.target === rule.target && t.count === rule.count))
    return false;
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
  searchId?: string;
  depositId?: string;
  discovery?: { id: string; ore: string };
}

/** One per model session. Learn from actual order replies, since a short
 * preference-only reply can be much faster than preparing the next orders. */
export class PlanningWindow {
  private samples: number[] = [];
  private askedTail?: string;
  private askedDeposit?: string;
  private askedDiscovery?: string;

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
    // A field detour borrows the foreground from a route. The resumed
    // route remains the head of the itinerary, not an extra follow-on.
    const route = orders[1];
    const detour = orders[0]?.source === "field" && (route?.source === "model"
      || route?.source === "field" && route.kind === "explore" && route.target.startsWith("seek:"))
      && (["explore", "explore_cave", "dig_down", "navigate"].includes(route.kind)
        || snapshot.recentReceipts?.some(r => r.id === route.id && r.outcome === "interrupted"));
    const independent = orders.some((order, i) => i >= (detour ? 2 : 1)
      && !order.prerequisite && addsWork(order, orders.slice(0, i), snapshot));
    const cooking = snapshot.activeTask?.kind === "smelt" && (snapshot.activeFurnace?.remainingSec ?? 0) > leadSec;
    const tail = orders.at(-1);
    const search = tail?.source === "model" && (tail.kind === "explore" || tail.kind === "explore_cave")
      && orders.length === (detour ? 2 : 1) ? tail : undefined;
    // Collecting a matching deposit can settle the paused search on the next tick.
    // A reserve for a partial result would not run on this successful path.
    const depositId = detour && search?.kind === "explore_cave" && orders[0]?.kind === "mine_ore"
      && orders[0].target === search.target ? orders[0].id : undefined;
    // An earlier cut can expose the very ore the final order is to
    // locate, even before its pick is made. That search may now finish
    // in one tick. Give the strategist the lead before an unrelated
    // fallback can take the player away. Only the player prices a cut.
    const sites = tail?.source === "model" && tail.kind === "explore_cave"
      ? snapshot.environment?.oreDeposits?.[tail.target]?.sites : undefined;
    const discovery = !cooking && !depositId && tail && tail.id !== this.askedDiscovery
      && Array.isArray(sites) && sites.some(site => site?.access === "here" || site?.access === "walk")
      ? { id: tail.id, ore: tail.target } : undefined;
    const guarded = !!search && snapshot.fieldWork?.some(rule => rule.when === "if_partial" && rule.after === search.id);
    const state = cooking ? "cooking" : !orders.length ? "empty"
      : independent || idleOptions || (guarded && !depositId) ? "buffered" : "uncovered";
    return { state, leadSec, orders: orders.length, idleOptions, tailId: tail?.id, depositId, discovery,
      searchId: !guarded && (snapshot.fieldWork?.length ?? 0) < 3 ? search?.id : undefined };
  }

  // A dependent chain can disappear at a single failure. Ask once per
  // exposed tail, even as the head changes or a local prerequisite runs.
  schedule(buffer: WorkBuffer) {
    if (buffer.state === "cooking" || buffer.state === "buffered") this.askedTail = undefined;
    const replenish = !!buffer.discovery || buffer.state === "uncovered" && (buffer.tailId !== this.askedTail
      || !!buffer.depositId && buffer.depositId !== this.askedDeposit);
    return {
      replenish,
      cooldownMs: buffer.discovery ? 8_000 : replenish ? Math.max(8_000, 20_000 - buffer.leadSec * 1000) : 18_000,
      reviewMs: Math.max(20_000, 2_000 * buffer.leadSec),
    };
  }

  requested(buffer: WorkBuffer) {
    this.askedTail = buffer.state === "uncovered" ? buffer.tailId : undefined;
    if (buffer.depositId) this.askedDeposit = buffer.depositId;
    if (buffer.discovery) this.askedDiscovery = buffer.discovery.id;
  }

  reset() { this.askedTail = this.askedDeposit = this.askedDiscovery = undefined; }
}

export function continuityPrompt(buffer: WorkBuffer) {
  if (buffer.discovery) {
    return `The final ${buffer.discovery.ore} search already has a nearby lead and may finish immediately. Decide what should follow it before an idle trip leaves the area. Check access, tools and any grants already in force. A sighting is not a pickup.`;
  }
  if (buffer.state !== "empty" && buffer.state !== "uncovered") return "";
  const reason = buffer.state === "empty"
    ? "No direct orders remain. Choose useful work now."
    : "The remaining work has no clear independent follow-on. One failure can end a dependent chain.";
  const opportunity = buffer.depositId
    ? "The current deposit can finish the interrupted search. Consider a useful follow-on, including an idle smelt conditional on enough stock. Do not spend uncollected stock."
    : buffer.searchId ? "If the search succeeds you may want to reassess. If it runs out of leads, you can separately authorize one bounded search elsewhere with if_partial." : "";
  return `${reason} ${opportunity} When useful, append an independent next result with replaceQueue=false or authorize an idle fieldWork alternative that will still be needed if this work ends early. Nearby rules need a matching lead. Avoid duplicate spending or busywork. Wait for fresh evidence when no safe next step is known.`;
}
