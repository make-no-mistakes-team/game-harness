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
  endingSoon?: boolean;
}

export interface Expedition {
  phase: string;
  terrain?: string;
  bearingDegrees?: number;
  netBlocks?: number;
  creditedBlocks?: number;
  bestNetBlocks?: number;
  targetBlocks?: number;
  cutsWithoutView?: number;
  startBiome?: string;
}

interface Snapshot {
  goal?: string;
  activeTask?: Order | null;
  queuedTasks: Order[];
  modelOrders?: { workId: string }[];
  fieldWork?: (FieldRule & { after?: string })[];
  activeFurnace?: { remainingSec: number };
  recentReceipts?: { id: string; outcome: string; kind?: string; target?: string }[];
  inventory: Record<string, number>;
  tools?: { stable: boolean };
  tick?: number;
  x?: number;
  y?: number;
  z?: number;
  resourceExpedition?: Expedition;
  dimension?: string;
  combat?: { foodCount?: number; rawMeat?: number };
  environment?: { oreDeposits?: Record<string, { sites?: { access: string; dist?: number }[]; pickUses?: number }>;
    ores?: Record<string, { dist: number }[]>;
    outlook?: { blocksFromView?: number; canRetrace?: boolean } };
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
  if (rule.when !== "idle" || rule.kind === "cast_portal" || rule.kind === "smelt") return false;
  if (covered(rule, orders) || orders.some(t => t.kind === rule.kind && t.target === rule.target && t.count === rule.count))
    return false;
  return outstanding(rule, state);
}

export interface WorkBuffer {
  state: "empty" | "uncovered" | "buffered" | "cooking";
  leadSec: number;
  orders: number;
  idleOptions: number;
  tailId?: string;
  searchId?: string;
  depositId?: string;
  collected?: { id: string; target: string };
  discovery?: { id: string; ore: string; duringDig?: boolean; sightingOnly?: boolean; unpriced?: boolean };
  handoff?: { id: string; reason: "partial" | "arrival" | "collection" };
  arrivalSlot?: boolean;
  deferRefill?: boolean;
  routeRisk?: { id: string; reason: "probe" | "retreat" | "obstructed" };
  survey?: { bearing?: number; canRetrace?: boolean; hasReturn: boolean };
}

function approachDistance(trip: Expedition, leadSec: number) {
  return trip.terrain === "underground" ? leadSec : 4 * leadSec;
}

function remaining(snapshot: Snapshot, work: Order) {
  const { x, y, z, resourceExpedition: trip } = snapshot;
  if (work.kind === "navigate" && work.pos && x !== undefined && y !== undefined && z !== undefined) {
    const [tx, ty, tz] = work.pos;
    if (tx === undefined || ty === undefined || tz === undefined) return;
    const radius = work.count > 0 ? Math.max(1.5, work.count) : 2.5;
    return Math.hypot(Math.floor(x) - tx, Math.floor(y) - ty, Math.floor(z) - tz) - radius;
  }
  if (work.kind === "explore" && work.target.startsWith("seek:") && trip && trip.phase !== "paused"
      && work.count > 0 && trip.targetBlocks === work.count && trip.netBlocks !== undefined)
    return work.count - Math.min(trip.netBlocks, trip.creditedBlocks ?? trip.netBlocks);
}

function routeRisk(work: Order, trip: Expedition, y: number | undefined, leadSec: number, nether: boolean): WorkBuffer["routeRisk"] {
  if (trip.terrain !== "underground" || trip.phase === "paused" || trip.phase === "distance_reached") return;
  // CaveJourney tries eight-block probes. A rejected leg followed by
  // losing most of that ground may leave no safe alternative.
  if (trip.phase === "detour" && trip.bestNetBlocks !== undefined && trip.netBlocks !== undefined
      && trip.bestNetBlocks - trip.netBlocks >= 6) return { id: work.id, reason: "retreat" };
  // Give the strategist time to arrange a return before a horizontal
  // survey ends. Directed tunnelling has no such stopping point.
  const level = work.pos?.[1];
  if (!work.target.startsWith("seek:underground:") && trip.cutsWithoutView !== undefined
      && trip.cutsWithoutView >= Math.max(10, 24 - 2 * leadSec)
      && (level === undefined || y !== undefined && Math.abs(Math.floor(y) - level) <= 4))
    return { id: work.id, reason: "probe" };
  if (nether && work.source === "model" && (trip.phase === "detour" || trip.phase === "blocked")
      && !work.target.startsWith("seek:underground:")) return { id: work.id, reason: "obstructed" };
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
  private samples: number[] = [];
  private distances: { id: string; tick: number; left: number }[] = [];
  private askedTail?: string;
  private askedDeposit?: string;
  private askedCollection?: string;
  private askedDiscovery?: string;
  private askedProspect?: string;
  private askedHandoff?: string;
  private askedRisk?: string;
  private askedDetour?: string;

  recordOrders(elapsedMs: number) {
    this.samples.push(elapsedMs);
    if (this.samples.length > 8) this.samples.shift();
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
    // An idle cave survey can finish just as abruptly as a queued one.
    // A sighting must still belong to a requested search, not just any
    // mineral exposed along a staircase to an unrelated destination.
    const reserveSearch = tail?.kind === "dig_down" && snapshot.activeTask?.id === tail.id
      ? snapshot.fieldWork?.find(r => r.when === "idle" && r.kind === "explore_cave") : undefined;
    // The chosen material can be visible before a cave order exists.
    // A close body observation beside the stair may have no exposed face.
    // Request a decision without treating it as permission to mine.
    const digging = snapshot.activeTask?.kind === "dig_down" && snapshot.activeTask.source === "model";
    const nextDig = tail?.kind === "dig_down" && orders[0] === tail;
    const material = digging || nextDig ? /^(iron|coal|diamond)(?:_|$)/.exec(snapshot.goal ?? "")?.[1] : undefined;
    const ore = tail?.kind === "explore_cave" ? tail.target : reserveSearch?.target ?? material;
    const sites = ore ? snapshot.environment?.oreDeposits?.[ore]?.sites : undefined;
    const accessible = Array.isArray(sites) && sites.some(site => site?.access === "here" || site?.access === "walk");
    const equipped = ore && material === ore && (snapshot.environment?.oreDeposits?.[ore]?.pickUses ?? 0) > 0;
    const adjacent = equipped && digging && !sites?.some(site => (site.dist ?? Infinity) <= 4)
      && snapshot.environment?.ores?.[ore]?.some(hit => hit.dist <= 4);
    // Packing the table after making a pick can be the last chance to
    // choose an observed surface deposit without having to climb back.
    // An exposed face beyond the short walk check still needs a route.
    const prospect = nextDig && equipped && snapshot.tools?.stable && tail.id !== this.askedProspect
      && sites?.some(site => site?.access === "unknown" && (site.dist ?? Infinity) <= 24);
    const discovery = !cooking && !depositId && tail?.source === "model" && ore && tail.id !== this.askedDiscovery
      && (accessible || prospect || adjacent) && (tail.kind === "explore_cave" || tail.kind === "dig_down")
      ? { id: tail.id, ore, ...(reserveSearch || digging || nextDig ? { duringDig: true } : {}),
          ...(accessible ? {} : prospect ? { unpriced: true } : { sightingOnly: true }) } : undefined;
    const branch = search && snapshot.fieldWork?.find(rule => rule.when === "if_partial" && rule.after === search.id);
    const guarded = !!branch;
    const state = cooking ? "cooking" : !orders.length ? "empty"
      : independent || idleOptions || (guarded && !depositId) ? "buffered" : "uncovered";
    // A contingency cannot fire after an ordinary distance receipt. Ask
    // once on approach, while there is still time to supply the next leg.
    const onlyPartial = guarded && !independent && !idleOptions && !depositId;
    const active = snapshot.activeTask;
    // A grant can finish the reason for a long journey. Resuming the same
    // order ID used to suppress review until the trip itself was nearly over.
    const receipts = snapshot.recentReceipts?.slice().reverse();
    const pause = active && receipts ? receipts.findIndex(r => r.id === active.id && r.outcome === "interrupted") : -1;
    const result = pause > 0 ? receipts?.slice(0, pause).find(r => /-field-\d+$/.test(r.id)) : undefined;
    const collected = result?.outcome === "completed" && result.target && result.id !== this.askedCollection
      && active === orders[0] && snapshot.tools?.stable !== false
      && ["mine_ore", "gather_wood", "mine_stone", "gather_flint", "fill_water", "hunt_entity"].includes(result.kind ?? "")
      ? { id: result.id, target: result.target } : undefined;
    const trip = active && active === orders[0] && active.kind === "explore"
      && active.target.startsWith("seek:") && snapshot.resourceExpedition?.targetBlocks === active.count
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
    const deferRefill = orders.length === 1 && (lastStride || active?.kind === "navigate" && left !== undefined
      || trip && (trip.phase === "searching" || trip.phase === "detour" && (speed ?? 0) > 1)
        && (!trip.targetBlocks || trip.targetBlocks > 2 * approachDistance(trip, leadSec)));
    const nether = snapshot.dimension === "minecraft:the_nether";
    const risk = state === "uncovered" && trip && active && !handoff && !lastStride && active.id !== this.askedRisk
      ? routeRisk(active, trip, snapshot.y, leadSec, nether && active.id !== this.askedDetour) : undefined;
    const survey = nether && trip && orders.length === 1 && !idleOptions ? {
      bearing: trip.bearingDegrees, canRetrace: snapshot.environment?.outlook?.canRetrace,
      hasReturn: branch?.kind === "navigate",
    } : undefined;
    return { state, leadSec, orders: orders.length, idleOptions, tailId: tail?.id, depositId, discovery, handoff,
      survey, collected,
      arrivalSlot: onlyPartial && handoff?.reason === "arrival" && (snapshot.fieldWork?.length ?? 0) < 3 ? true : undefined,
      deferRefill: deferRefill || undefined, routeRisk: risk,
      searchId: !guarded && (snapshot.fieldWork?.length ?? 0) < 3 ? search?.id : undefined };
  }

  // A dependent chain can disappear at a single failure. Ask once per
  // exposed tail, even as the head changes or a local prerequisite runs.
  schedule(buffer: WorkBuffer) {
    if (buffer.state === "cooking" || buffer.state === "buffered") this.askedTail = undefined;
    const replenish = !!buffer.collected || !!buffer.discovery || !!buffer.handoff || !!buffer.routeRisk
      || buffer.state === "uncovered" && !buffer.deferRefill && (buffer.tailId !== this.askedTail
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
    if (buffer.collected) this.askedCollection = buffer.collected.id;
    if (buffer.discovery?.unpriced) this.askedProspect = buffer.discovery.id;
    else if (buffer.discovery) this.askedDiscovery = buffer.discovery.id;
    if (buffer.handoff) this.askedHandoff = buffer.handoff.id;
    if (buffer.routeRisk?.reason === "obstructed") this.askedDetour = buffer.routeRisk.id;
    else if (buffer.routeRisk) this.askedRisk = buffer.routeRisk.id;
  }

  reset() {
    this.distances = [];
    this.askedCollection = undefined;
    this.askedProspect = undefined;
    this.askedTail = this.askedDeposit = this.askedDiscovery = this.askedHandoff = this.askedRisk = this.askedDetour = undefined;
  }
}

export function continuityPrompt(buffer: WorkBuffer) {
  if (buffer.collected) {
    return `A field detour collected ${buffer.collected.target}. The interrupted route is resuming. Check inventory against the purpose of that trip now. If the supplies are enough, replace obsolete travel with the next useful work at a safe site. Keep travel that still serves a destination.`;
  }
  if (buffer.discovery) {
    if (buffer.discovery.unpriced)
      return `A suitable pick is available for an observed exposed ${buffer.discovery.ore} deposit. Access and yield are unconfirmed. Compare that approach with descending farther. If trying the deposit, plan for a partial yield and check any existing collection permission.`;
    if (buffer.discovery.sightingOnly)
      return `A nearby ${buffer.discovery.ore} block was observed beside the excavation. No exposed face or approach is confirmed. Compare a targeted mine_ore attempt from this stair with passing the sighting and having to return. Check tools, safety and the remaining shortfall.`;
    if (buffer.discovery.duringDig)
      return `A local ${buffer.discovery.ore} lead is available near the excavation. Check access and supplies now. If the ore is the purpose of the descent, consider collecting it here. Provide follow-on work for a small vein. Continue if reaching the depth itself still matters.`;
    return `The final ${buffer.discovery.ore} search already has a nearby lead and may finish immediately. Decide what should follow it before an idle trip leaves the area. Check access, tools and any grants already in force. A sighting is not a pickup.`;
  }
  if (buffer.state === "buffered" && buffer.handoff) {
    const option = buffer.arrivalSlot
      ? "To keep the fallback you may submit tasks=[], replaceQueue=false and just one new idle fieldWork rule for a different result. This adds it after existing permissions. It could also run later after the fallback, so choose work useful either way. "
      : "";
    return "The search is approaching its end. The if_partial alternative cannot run after a normal arrival. " + option +
      "A new task supersedes that alternative. Keep the queue unchanged if the next choice needs fresh evidence.";
  }
  if (buffer.state !== "empty" && buffer.state !== "uncovered") return "";
  if (buffer.routeRisk) {
    const warning = buffer.routeRisk.reason === "obstructed"
      ? "The player is detouring around an obstacle and may have to stop before the next reply."
      : buffer.routeRisk.reason === "probe"
      ? "The survey has cut through rock without finding an opening."
      : "The underground detour has lost ground after a failed approach.";
    const reserve = buffer.searchId ? "Plan for a partial result now using tasks=[], replaceQueue=false, fieldWork with one if_partial alternative. For a useful onward leg or flank, choose explore with a new seek: purpose, distance and explicit bearing. Choose navigate last_opening only to take a different exit from that opening."
      : "This journey has no if_partial slot. Use replaceQueue=false to append independent work or grant idle fieldWork only if it would help after either outcome.";
    return `${warning} This leg may stop short. ${reserve} A keep with no fallback leaves the player waiting for another decision if the search fails.`;
  }
  const handoffs = {
    partial: "The current task may end with a partial result. Check which orders would still be possible with the supplies in hand.",
    collection: "Collection is nearing its target. Plan useful follow-on work from confirmed pickups without interrupting collection.",
    arrival: "The player may reach the destination before this decision arrives. A keep reply leaves no next order. Plan what follows a normal arrival using confirmed leads. Reaching a distance alone proves no discovery.",
  };
  const reason = buffer.handoff ? handoffs[buffer.handoff.reason] : buffer.state === "empty"
    ? "No direct orders remain. Choose useful work now. When ordering a short trip or a nearby waypoint, include the next useful step in this plan if it is already clear. Otherwise wait for the observations from arrival."
    : "The remaining work has no clear independent follow-on. One failure can end a dependent chain.";
  const opportunity = buffer.depositId
    ? "The current deposit can finish the interrupted search. Consider a useful follow-on, including an idle smelt conditional on enough stock. Do not spend uncollected stock."
    : buffer.searchId ? "If the search succeeds you may want to reassess. If it runs out of leads, you can separately authorize one bounded search elsewhere with if_partial." : "";
  return `${reason} ${opportunity} When useful, append an independent next result with replaceQueue=false or authorize an idle fieldWork alternative that will still be needed if this work ends early. Nearby rules need a matching lead and do not prevent a wait after the active order ends or fails. Avoid duplicate spending or busywork. Wait for fresh evidence when no safe next step is known.`;
}

/** Reassessing an arrival and arranging the next safe leg are compatible.
 * The player may interrupt the reserve on a real discovery or a hazard. */
export function surveyHandoff(buffer: WorkBuffer): string {
  const survey = buffer.survey;
  if (!survey) return "";
  const { bearing, canRetrace, hasReturn } = survey;
  const heading = bearing != null && bearing >= 0 ? ` Current bearing ${bearing}°.` : "";
  const returnAdvice = canRetrace === false
    ? " There is no eligible last_opening return here. It needs a view more than 4 and at most 48 blocks away." : "";
  if (buffer.state === "buffered" && !buffer.handoff && !hasReturn) return "";
  const choice = buffer.handoff || hasReturn || !buffer.searchId
    ? "For a general survey, append a short useful next leg or authorize an idle seek with a bearing that works even if the current leg stops early. Check the existing partial branch first."
    : "If the survey fails, grant an if_partial seek with a bearing now. For a funded breakthrough use seek:underground: with a new purpose. If useful either way, an idle seek works after arrival too.";
  return `A new decision can take ${buffer.leadSec}s. Prepare travel through ordinary uncertainty while the player is moving.${heading}${returnAdvice} ${choice} Avoid walking back only to extend the same tunnel. Java will refuse unsafe steps. Preserve a safe stop if there is a specific competing objective or no useful continuation.`;
}
