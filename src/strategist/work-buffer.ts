import type { FieldRule } from "./field-work.ts";
import { RecoveryWindow, type RecoveryReview, type Standby } from "./standing.ts";

export interface Order {
  id: string;
  source: string;
  kind: string;
  target: string;
  count: number;
  prerequisite?: string;
  pos?: readonly number[];
  knownEmpty?: boolean;
  endingSoon?: boolean;
}

export interface Expedition {
  phase: string;
  terrain?: string;
  netBlocks?: number;
  creditedBlocks?: number;
  bestNetBlocks?: number;
  targetBlocks?: number;
  cutsWithoutView?: number;
  startBiome?: string;
}

interface Snapshot {
  standby?: Standby;
  activeTask?: Order | null;
  queuedTasks: Order[];
  modelOrders?: { workId: string }[];
  fieldWork?: (FieldRule & { id?: string; after?: string; eligible?: boolean; ready?: boolean })[];
  onEnd?: { job: string; when: string; eligible: boolean; reason?: string }[];
  lastBranch?: { result: string; job: string; tick: number };
  effort?: { owner: string; workTicks?: number; workStallTicks?: number };
  activeFurnace?: { remainingSec: number };
  effects?: { furnace?: { phase?: string; outstanding?: { phase?: string }[] } };
  recentReceipts?: { id: string; outcome: string; kind?: string; target?: string }[];
  inventory: Record<string, number>;
  tools?: { stable: boolean };
  tick?: number;
  x?: number;
  y?: number;
  z?: number;
  resourceExpedition?: Expedition;
  surfaceSurvey?: Pick<Expedition, "phase" | "targetBlocks" | "netBlocks">;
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

function carried(work: Target, state: Snapshot) {
  const key = stockKey(work);
  const count = (id: string) => state.inventory[id] ?? 0;
  switch (key) {
    case "stone": return count("cobblestone") + count("cobbled_deepslate") + count("blackstone");
    case "gather_food": return (state.combat?.foodCount ?? 0) + (state.combat?.rawMeat ?? 0);
    case "gather_wood": return Object.keys(state.inventory).reduce((n, k) =>
      n + (/_log$|_wood$|_stem$|_hyphae$/.test(k) ? count(k) : 0), 0);
    case "gather_flint": return count("flint");
    case "fill_water": return count("water_bucket");
    default: return key ? count(key.slice(key.indexOf(":") + 1)) : undefined;
  }
}

function outstanding(work: Target, state: Snapshot) {
  if (work.kind === "fill_water") return !state.inventory.water_bucket && !!state.inventory.bucket;
  const held = carried(work, state);
  return held === undefined || held < work.count;
}

// Estimate the time a queued order can cover, never remove it. Material
// already in the pack might still be spent before its check runs.
function addsWork(order: Order, earlier: Order[], state: Snapshot) {
  // An approaching Fletcher may have no arrow offer at all.
  if (order.kind === "trade") return false;
  if (container(order)) {
    if (order.knownEmpty) return false;
    return !earlier.some(other => container(other)
      && (!order.pos || !other.pos || order.pos.every((n, i) => n === other.pos?.[i])));
  }
  if (covered(order, earlier)) return false;
  return order.count < 1 || outstanding(order, state);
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
  if (rule.when !== "idle" || rule.kind === "cast_portal" || rule.kind === "smelt" || rule.kind === "craft") return false;
  if (covered(rule, orders) || orders.some(t => t.kind === rule.kind && t.target === rule.target && t.count === rule.count))
    return false;
  return outstanding(rule, state);
}

export interface WorkBuffer {
  recovery?: RecoveryReview;
  state: "empty" | "uncovered" | "buffered" | "cooking";
  leadSec: number;
  orders: number;
  idleOptions: number;
  tailId?: string;
  exposedChain?: boolean;
  unusable?: string[];
  searchId?: string;
  depositId?: string;
  discovery?: { id: string; ore: string };
  handoff?: { id: string; reason: "partial" | "arrival" | "collection" };
  arrivalSlot?: boolean;
  production?: { kind: "smelt" | "craft"; nextRecipe?: string; idleSlot?: boolean };
  missingEnd?: "success" | "blind" | "blocked" | "partial";
  checkAfterSec?: number;
  deferRefill?: boolean;
  routeRisk?: { id: string; reason: "probe" | "retreat" };
  lostExit?: { id: string; when: "stopped" | "success" };
  nearSite?: boolean;
}

// This only predicts when a new physical job will invalidate a request.
// The actor still checks the ingredients, the site and the actual pickup.
function productionTransfer(st: Snapshot, buffer: WorkBuffer) {
  const active = st.activeTask;
  const idle = st.fieldWork?.find(r => r.when === "idle" && (r.kind === "smelt" || r.kind === "craft"));
  const furnace = st.effects?.furnace;
  const single = buffer.orders === 1 && active?.id === buffer.tailId;
  const recent = st.recentReceipts?.at(-1);
  const input = active?.kind === "smelt" ? active.target
    : idle?.kind === "smelt" ? idle.target
    : recent?.kind === "smelt" && recent.outcome === "completed" ? recent.target : undefined;
  const stock = input ? [input, stockKey({ kind: "smelt", target: input, count: 1 })?.slice("smelt:".length)] : [];
  // Waiting for the workstation to return is not open-ended coverage.
  if (!buffer.orders && idle?.id && idle.ready && idle.eligible)
    return { key: "ready:" + idle.id, stock, maxMs: 2500 };
  if (!single || !active) return;
  if (active.kind === "smelt") {
    if (idle?.id && idle.kind === "craft" && furnace?.phase === "collecting")
      return { key: "collect:" + idle.id, stock, maxMs: 1500 };
    // Let a larger authorized batch reach its confirmed clock. If the
    // load stalls or is smaller than requested, promptly expose the tail.
    if (active.source === "field" && !st.activeFurnace && !furnace?.outstanding?.some(site => site.phase !== "unconfirmed")
        && ["idle", "placing", "checking"].includes(furnace?.phase ?? "")
        && (active.count - (carried(active, st) ?? 0)) * 10 > buffer.leadSec && (st.effort?.workTicks ?? 0) <= 200)
      return { key: "load:" + active.id, stock, maxMs: 10_000 };
    if (buffer.state === "cooking" && st.activeFurnace)
      return { key: "cook:" + active.id, stock, maxMs: (st.activeFurnace.remainingSec - buffer.leadSec + 1) * 1000 };
  }
  // The last few adjacent pickups can fund a previously granted batch.
  // A stalled approach, missing ingredients or a large deficit cannot.
  if (active.kind === "mine_ore" && idle?.id && idle.kind === "smelt" && idle.eligible
      && stockKey(active) === idle.target && st.tools?.stable && st.effort?.owner === "work"
      && (st.effort.workStallTicks ?? Infinity) < 60 && active.count - (carried(active, st) ?? 0) <= 3)
    return { key: "gather:" + idle.id, stock, maxMs: Math.min(10_000, buffer.leadSec * 1000) };
}

function approachDistance(trip: Expedition, leadSec: number) {
  return trip.terrain === "underground" ? leadSec : 4 * leadSec;
}

function measuredTravel(work: Order) {
  return work.kind === "explore" && (work.target.startsWith("seek:") || work.target === "surface" || work.target === "explore");
}

function remaining(snapshot: Snapshot, work: Order) {
  const { x, y, z, resourceExpedition: trip } = snapshot;
  if (work.kind === "navigate" && work.pos && x !== undefined && y !== undefined && z !== undefined) {
    const [tx, ty, tz] = work.pos;
    if (tx === undefined || ty === undefined || tz === undefined) return;
    const radius = work.count > 0 ? Math.max(1.5, work.count) : 2.5;
    return Math.hypot(Math.floor(x) - tx, Math.floor(y) - ty, Math.floor(z) - tz) - radius;
  }
  if (work.kind === "explore" && work.target === "lava") {
    const survey = snapshot.surfaceSurvey;
    // A bank search tracks dry displacement on its own clock. A paused
    // expedition in the same snapshot can belong to a different job.
    if (survey?.phase === "surveying" && work.count > 0 && survey.targetBlocks === work.count
        && survey.netBlocks !== undefined) return work.count - survey.netBlocks;
    return;
  }
  if (measuredTravel(work) && trip && trip.phase !== "paused"
      && work.count > 0 && trip.targetBlocks === work.count && trip.netBlocks !== undefined)
    return work.count - Math.min(trip.netBlocks, trip.creditedBlocks ?? trip.netBlocks);
}

function routeRisk(work: Order, trip: Expedition, y: number | undefined, leadSec: number): WorkBuffer["routeRisk"] {
  if (trip.terrain !== "underground" || trip.phase === "paused" || trip.phase === "distance_reached") return;
  // CaveJourney tries eight-block probes. A rejected leg followed by
  // losing most of that ground may leave no safe alternative.
  if (trip.phase === "detour" && trip.bestNetBlocks !== undefined && trip.netBlocks !== undefined
      && trip.bestNetBlocks - trip.netBlocks >= 6) return { id: work.id, reason: "retreat" };
  // Only horizontal surveys can stop at forty blind cuts. Allow roughly
  // two cuts per block and wait for at least half the probe as evidence.
  const level = work.pos?.[1];
  if (!work.target.startsWith("seek:underground:") && trip.cutsWithoutView !== undefined
      && trip.cutsWithoutView >= Math.max(20, 40 - 2 * leadSec)
      && (level === undefined || y !== undefined && Math.abs(Math.floor(y) - level) <= 4))
    return { id: work.id, reason: "probe" };
}

// A dependent chain can collapse on a short result. Even on success, a
// final recipe or inspection at the foot of the stairs can take just ticks.
function approachingEnd(snapshot: Snapshot, orders: Order[], leadSec: number, arriving: boolean): WorkBuffer["handoff"] {
  const work = snapshot.activeTask;
  if (!work || work !== orders[0]) return;
  const { id, kind, count } = work;
  if (work.endingSoon) return { id, reason: "partial" };
  if (orders.slice(1).some(order => order.kind !== "craft"
      && !(kind === "dig_down" && order.kind === "explore_cave" && order.count === count))) return;
  // Rough lead distances for a cut staircase and overland travel. Neither
  // displacement nor a full pack authorizes the host to settle an order.
  if (kind === "dig_down" && snapshot.y !== undefined && snapshot.y <= count + Math.ceil(leadSec / 4))
    return { id, reason: "arrival" };
  if (arriving) return { id, reason: "arrival" };
  if (!snapshot.tools?.stable || count < 1 || kind === "craft" || kind === "smelt") return;
  const held = carried(work, snapshot);
  if (held !== undefined && held * 2 >= count && count - held <= Math.ceil(leadSec / 2))
    return { id, reason: "collection" };
}

/** One per model session. Learn from actual order replies, since a short
 * preference-only reply can be much faster than preparing the next orders. */
export class PlanningWindow {
  private readonly recovery = new RecoveryWindow();
  private samples: number[] = [];
  private distances: { id: string; tick: number; left: number }[] = [];
  private askedTail?: string;
  private askedDeposit?: string;
  private askedDiscovery?: string;
  private askedHandoff?: string;
  private askedRisk?: string;
  private askedExit: Partial<Record<"stopped" | "success", string>> = {};
  private transfer?: { key: string; until: number };

  recordOrders(elapsedMs: number) {
    this.samples.push(elapsedMs);
    if (this.samples.length > 8) this.samples.shift();
  }

  // Never acknowledge a watch here. It stays pending for the next basis.
  coalesce(st: Snapshot, buffer: WorkBuffer, now: number,
      notices: () => readonly { when: string; subject: string }[]) {
    const next = productionTransfer(st, buffer);
    if (!next) return false;
    if (next.key !== this.transfer?.key) this.transfer = { key: next.key, until: now + next.maxMs };
    return now < this.transfer.until
      && notices().every(n => n.when === "stock_changed" && next.stock.includes(n.subject));
  }

  // Measure progress toward this order, not path length. A walked
  // gallery can close considerably faster than a tunnel on the same Y.
  observeTravel(snapshot: Snapshot) {
    const { activeTask: work, tick } = snapshot;
    const left = work ? remaining(snapshot, work) : undefined;
    if (!work || left === undefined || tick === undefined) {
      this.distances = [];
      return;
    }
    const last = this.distances.at(-1);
    if (last && (last.id !== work.id || tick < last.tick || tick - last.tick > 60)) this.distances = [];
    if (this.distances.at(-1)?.tick !== tick) this.distances.push({ id: work.id, tick, left });
    while (this.distances.length && tick - this.distances[0]!.tick > 80) this.distances.shift();
  }

  inspect(snapshot: Snapshot): WorkBuffer {
    this.observeTravel(snapshot);
    const samples = [...this.samples].sort((a, b) => a - b);
    const p90 = samples[Math.ceil(samples.length * .9) - 1] ?? 15_000;
    const leadSec = Math.min(30, Math.max(5, Math.ceil(p90 / 1000) + 1));
    const orders = itinerary(snapshot);
    const idleOptions = snapshot.fieldWork?.filter(rule => rule.eligible !== false && reserve(rule, snapshot, orders)).length ?? 0;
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
    const guarded = !!search && snapshot.fieldWork?.some(rule => rule.when === "if_partial" && rule.after === search.id && rule.eligible !== false);
    const state = cooking ? "cooking" : !orders.length ? "empty"
      : independent || idleOptions || (guarded && !depositId) ? "buffered" : "uncovered";
    // A contingency cannot fire after an ordinary distance receipt. Ask
    // once on approach, while there is still time to supply the next leg.
    const onlyPartial = guarded && !independent && !idleOptions && !depositId;
    const active = snapshot.activeTask;
    const trip = active && active === orders[0] && measuredTravel(active)
      && snapshot.resourceExpedition?.targetBlocks === active.count
      ? snapshot.resourceExpedition : undefined;
    const first = this.distances[0];
    const last = this.distances.at(-1);
    const speed = first && last && last.tick - first.tick >= 30
      ? Math.max(1, Math.min(6, 20 * (first.left - last.left) / (last.tick - first.tick))) : undefined;
    const left = active && active === orders[0] ? remaining(snapshot, active) : undefined;
    // At the start of a short open survey there may be no pace sample
    // yet. Give the first decision enough lead even on walking terrain.
    const walking = trip?.terrain !== "underground" || (trip.cutsWithoutView === 0
      && !active?.target.startsWith("seek:underground:") && (trip.targetBlocks ?? 0) <= 4 * leadSec);
    const pace = speed ?? (walking ? 4 : 1);
    // At most a couple of strides remain. Let the receipt give the next
    // decision a fresh basis instead of serializing it behind a stale keep.
    const lastStride = left !== undefined && left <= Math.max(1, pace * 1.5);
    const arriving = left !== undefined && !lastStride && left <= Math.ceil(pace * leadSec);
    const handoff = (state === "uncovered" || onlyPartial) && !detour && active?.id !== this.askedHandoff
      ? approachingEnd(snapshot, orders, leadSec, arriving) : undefined;
    // Let a long, unobstructed journey develop before asking for a
    // follow-on. An early warning must not consume the arrival review.
    const deferRefill = orders.length === 1 && (lastStride || (active?.kind === "navigate"
        || active?.kind === "explore" && active.target === "lava") && left !== undefined
      || trip && (trip.phase === "searching" || trip.phase === "detour" && (speed ?? 0) > 1)
        && (!trip.targetBlocks || trip.targetBlocks > 2 * approachDistance(trip, leadSec)));
    const risk = state === "uncovered" && trip && active && !handoff && !lastStride && active.id !== this.askedRisk
      ? routeRisk(active, trip, snapshot.y, leadSec) : undefined;
    // A branch only provides cover for the result to which it is bound.
    // A stale alias or a safe option on a different exit cannot pay it.
    const options = snapshot.onEnd?.filter(branch => branch.eligible && branch.job === tail?.id) ?? [];
    const ending = risk?.reason === "probe" ? "blind" : risk ? "blocked"
      : handoff?.reason === "partial" ? "partial" : handoff ? "success" : undefined;
    const stopped = options.some(branch => branch.when === "stopped");
    const recovery = !independent && !(stopped && options.some(branch => branch.when === "success"))
      ? this.recovery.inspect(snapshot.standby, active, leadSec) : undefined;
    // A landing, retreat or new hazard can invalidate a previously granted
    // route without changing the queue ID. A jump on its own does not.
    const exits = snapshot.onEnd?.filter(o => o.job === tail?.id) ?? [];
    const lost = (when: "stopped" | "success") => exits.some(o => o.when === when)
      && !exits.some(o => o.when === when && (o.eligible || o.reason === "finishing another action"));
    const lostWhen = (["stopped", "success"] as const).find(when =>
      lost(when) && this.askedExit[when] !== tail?.id);
    const lostExit = tail && lostWhen && state === "uncovered"
      ? { id: tail.id, when: lostWhen } as const : undefined;
    const coveredEnd = ending && (ending !== "success" && stopped || options.some(branch => branch.when === ending));
    // A chain that depends on a single landing or interaction can drain
    // in the next tick. A nearby lead and an unaffordable recipe buy no time.
    const exposedChain = state === "uncovered" && !stopped && tail != null &&
      (orders.some(o => o.prerequisite) || ["search_rooms","eye","use_item","hunt_entity","dig_down"].includes(tail.kind));
    const unusable = snapshot.fieldWork?.filter(rule => rule.when === "idle" &&
      (rule.eligible === false || !outstanding(rule, snapshot))).map(rule => rule.kind + "/" + rule.target);
    const production = state === "uncovered" && orders.length === 1 && active && active.id === tail?.id
      && (active.source === "field" || !!snapshot.activeFurnace) && (active.kind === "smelt" || active.kind === "craft")
      ? active.kind : undefined;
    const planned = production && options.some(o => o.when === "success");
    const recipe = production === "smelt"
      ? snapshot.fieldWork?.find(rule => rule.when === "idle" && rule.kind === "craft") : undefined;
    const checkAfterSec = left !== undefined && speed && left > 0 ? Math.floor(left / speed) : undefined;
    return { state, leadSec, orders: orders.length, idleOptions, tailId: tail?.id,
      ...(recovery ? { recovery } : {}),
      ...(lostExit ? {lostExit} : {}),
      ...(tail?.kind === "search_rooms" || tail?.kind === "explore" && tail.target === "seek:Nearby exits"
        ? { nearSite: true } : {}),
      ...(exposedChain ? {exposedChain} : {}), ...(unusable?.length ? {unusable} : {}), depositId, discovery, handoff: coveredEnd ? undefined : handoff,
      production: production && !planned ? { kind: production, nextRecipe: recipe?.target,
        idleSlot: recipe && (snapshot.fieldWork?.length ?? 0) < 3 || undefined } : undefined,
      missingEnd: !coveredEnd && !guarded ? ending : undefined, checkAfterSec,
      arrivalSlot: onlyPartial && handoff?.reason === "arrival" && (snapshot.fieldWork?.length ?? 0) < 3 ? true : undefined,
      deferRefill: planned || deferRefill || undefined, routeRisk: coveredEnd ? undefined : risk,
      searchId: !guarded && (snapshot.fieldWork?.length ?? 0) < 3 ? search?.id : undefined };
  }

  // Reads take an additional inference. Require useful physical work during
  // both replies. The next control basis is always sampled again.
  canInspect(b: WorkBuffer, state: Snapshot) {
    if (state.standby || b.discovery || b.handoff || b.routeRisk || b.lostExit || state.tools?.stable === false ||
        state.effort && (state.effort.owner !== "work" || (state.effort.workStallTicks ?? 0) > 40)) return false;
    const need = 2 * b.leadSec + 2;
    if (b.state === "cooking") return (state.activeFurnace?.remainingSec ?? 0) > need;
    return b.orders > 0 && ((b.checkAfterSec ?? 0) > need || b.state === "buffered" && b.orders > 1);
  }

  // A dependent chain can disappear at a single failure. Ask once per
  // exposed tail, even as the head changes or a local prerequisite runs.
  schedule(buffer: WorkBuffer) {
    if (buffer.state === "cooking" || buffer.state === "buffered") this.askedTail = undefined;
    const replenish = !!buffer.recovery || !!buffer.discovery || !!buffer.handoff || !!buffer.routeRisk || !!buffer.lostExit
      || buffer.state === "uncovered" && !buffer.deferRefill && (buffer.tailId !== this.askedTail
        || !!buffer.depositId && buffer.depositId !== this.askedDeposit);
    return {
      replenish,
      cooldownMs: buffer.discovery ? 8_000 : replenish ? Math.max(8_000, 20_000 - buffer.leadSec * 1000) : 18_000,
      reviewMs: Math.max(20_000, 2_000 * buffer.leadSec),
    };
  }

  requested(buffer: WorkBuffer) {
    if (buffer.recovery) this.recovery.acknowledge(buffer.recovery);
    this.askedTail = buffer.state === "uncovered" ? buffer.tailId : undefined;
    if (buffer.depositId) this.askedDeposit = buffer.depositId;
    if (buffer.discovery) this.askedDiscovery = buffer.discovery.id;
    if (buffer.handoff) this.askedHandoff = buffer.handoff.id;
    if (buffer.routeRisk) this.askedRisk = buffer.routeRisk.id;
    if (buffer.lostExit) this.askedExit[buffer.lostExit.when] = buffer.lostExit.id;
  }

  reset() {
    this.recovery.reset();
    this.distances = [];
    this.transfer = undefined;
    this.askedExit = {};
    this.askedTail = this.askedDeposit = this.askedDiscovery = this.askedHandoff = this.askedRisk = undefined;
  }
}

export function continuityPrompt(buffer: WorkBuffer) {
  if (buffer.recovery) {
    const situation = buffer.recovery.why === "exhausted" ? "Local recovery has ended."
      : buffer.recovery.why === "expiring" ? "Local recovery may expire before your reply."
      : buffer.recovery.why === "repeated" ? "The player has tried several local approaches."
      : "The player is trying to recover the current goal locally.";
    return situation + " Check standby, the last real gain and current terrain. Decide whether the same outcome is still useful. "
      + "Prepare the next independent step now or change method if the evidence warrants it. A keep supplies no successor. "
      + "Do not repeat a paid action or rely on another local attempt.";
  }
  if (buffer.lostExit) {
    const { id, when } = buffer.lostExit;
    return `The ${when} exit for ${id} is no longer available. Check onEnd reasons now. `
      + "When a route would lead back toward pursuers, consider a lateral approach from cover or a different safe bearing. "
      + "Keep useful alternatives for the other result. Two distinct stopped routes can protect a risky approach. "
      + "Use only useful destinations and preserve the current job unless it needs to end.";
  }
  if (buffer.discovery) {
    return `The final ${buffer.discovery.ore} search already has a nearby lead and may finish immediately. Decide what should follow it before an idle trip leaves the area. Check access, tools and any grants already in force. A sighting is not a pickup.`;
  }
  if (buffer.state === "buffered" && buffer.handoff) {
    const option = buffer.arrivalSlot
      ? "To keep the fallback you may submit tasks=[], replaceQueue=false and just one new idle fieldWork rule for a different result. This adds it after existing permissions. It could also run later after the fallback, so choose work useful either way. "
      : "";
    return "The search is approaching its end. The if_partial alternative cannot run after a normal arrival. " + option +
      "A new task supersedes that alternative. If the next step requires new evidence, request a watch.";
  }
  if (buffer.state !== "empty" && buffer.state !== "uncovered") return "";
  if (buffer.production) {
    const { kind, nextRecipe, idleSlot } = buffer.production;
    const stage = nextRecipe
      ? `The furnace may fund the pending ${nextRecipe} craft. A direct order runs before that permission. Plan beyond the craft now.`
      : kind === "smelt" ? "Protect this batch through collection. If granting a short recipe, consider another useful idle step in this decision, such as a separate funded batch from remaining inputs."
      : "The craft may finish before you reply. A keep supplies no successor. If a route depends on the result, use onEnd for this craft with success and a useful alternative for blocked or partial.";
    const reserve = idleSlot
      ? "To add work after the short recipe, send replaceQueue=false, tasks=[], null onEnd and encounter, and just one new idle fieldWork rule for a distinct result. This appends without changing controls. It must also be useful if the recipe cannot run."
      : "When useful, grant distinct idle options in order, even after a short recipe. Only funded work can run.";
    return `${stage} ${reserve} Nearby permissions need an actual lead. Never pay twice, spend uncollected output or invent chores.`;
  }
  if (buffer.routeRisk) {
    const warning = buffer.routeRisk.reason === "probe"
      ? "The survey has cut through rock without finding an opening."
      : "The underground detour has lost ground after a failed approach.";
    const reserve = `For this exact job (${buffer.tailId}) use onEnd with when=${buffer.routeRisk.reason === "probe" ? "blind" : "blocked"} to reach a known stance or survey a different approach. Check other outcomes too. `
      + (buffer.searchId ? "A bounded if_partial survey alone is another option." : "A field survey can receive a new onEnd.");

    return `${warning} Prepare the next useful step now, before the search ends. ${reserve} If the choice needs new evidence, wait.`;
  }
  const handoffs = {
    partial: "The current task may end with a partial result. Check which orders would still be possible with the supplies in hand.",
    collection: "Collection is nearing its target. Plan useful follow-on work from confirmed pickups without interrupting collection.",
    arrival: "The player may reach the destination before this decision arrives. A keep reply leaves no next order. Plan what follows a normal arrival using confirmed leads. Reaching a distance alone proves no discovery.",
  };
  const reason = buffer.handoff ? handoffs[buffer.handoff.reason] : buffer.state === "empty"
    ? "No direct orders remain. Choose useful work now. For a brief trip, a nearby waypoint or a short job, send the next independent step or a guarded option now. A short job can end before a second decision."
    : "The remaining work has no clear independent follow-on. One failure can end a dependent chain.";
  const opportunity = buffer.depositId
    ? "The current deposit can finish the interrupted search. Consider a useful follow-on, including an idle smelt conditional on enough stock. Do not spend uncollected stock."
    : buffer.searchId ? "If the search succeeds you may want to reassess. If it runs out of leads, you can separately authorize one bounded search elsewhere with if_partial." : "";
  const site = buffer.nearSite
    ? " Stay near any site you still need. A walk can reach the landmark during this reply. Prepare its next useful task now. "
      + "For a blocked entrance, walkExits can fail immediately in a known passage. Pair it with a second stopped option "
      + "on the original job for a different witnessed stance when one exists. A short return can have its own success "
      + "option via $end1 or $end2. Preserve useful grants for other results. "
      + "An underground survey can dig past the entire site, even when named after it."
    : "";
  const risk = buffer.exposedChain
    ? ` A failed prerequisite can leave the entire queue empty immediately. Provide a usable onEnd with job=${buffer.tailId}, when=stopped now for a different approach if this chain fails. If changing the tail, bind it to the new final job. A keep alone does not cover this risk.`
    : "";
  const unavailable = buffer.unusable?.length
    ? ` These idle choices cannot start with the current stock and conditions: ${buffer.unusable.join(", ")}. Choose something executable now.`
    : "";
  return `${reason} ${opportunity}${risk}${site}${unavailable} Your next decision may take ${buffer.leadSec}s. Give the player useful work for both success and failure now. Append independent tasks with replaceQueue=false or authorize an eligible idle fieldWork alternative. An idle craft or smelt spends only once funded. Nearby rules need a matching lead. A bounded route can follow a failed search. Avoid duplicate spending or busywork. Wait for fresh evidence only if no useful safe continuation is known.`;
}
