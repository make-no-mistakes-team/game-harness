import { historicalPassage, historicalPlace, type ObservationHistory, type Query } from "./observation-schema.ts";
import type { ActorFact } from "./observation-stream.ts";

type ObjectData = Record<string, unknown>;
export type Point = [number, number, number];
interface Stamp { life: number; dimension: string; visit?: number; tick: number }
export interface Snapshot extends Stamp {
  run: string; x: number; y: number; z: number; health: number; food: number;
  inventory: Record<string, number>; tools?: { stable: boolean };
  activeTask?: unknown; queuedTasks?: unknown[]; recentReceipts?: unknown[]; modelOrders?: unknown[];
  encounter?: unknown; fieldWork?: unknown; onEnd?: unknown;
  environment?: unknown; travelLeads?: unknown; targets?: unknown; resourceExpedition?: unknown;
  inventorySpace?: unknown; combat?: unknown; portal?: unknown; spatial?: unknown;
  camp?: unknown; caves?: unknown; nearbyFluids?: unknown; activeFurnace?: unknown;
  effort?: unknown; effects?: unknown; facts?: unknown; diagnosticOreReveal?: boolean;
}

type Details = Record<string, string | boolean | number>;
interface Evidence {
  view: Query["view"]; kind: string; subject: string; pos?: Point; from?: Point;
  outcome?: string; workId?: string; site?: string; details?: Details;
  unknownAge?: boolean;
}
export interface Fact extends Evidence, Stamp {
  ref: string; revision: number; learned: number; source: string; seq?: number;
}
export interface Frame extends Stamp {
  revision: number; through: number; pos: Point; stable: boolean; health: number;
  events: Fact[]; live: Fact[];
}
export const sameVisit = (a: Stamp, b: Stamp) =>
  a.life === b.life && a.dimension === b.dimension && (a.visit ?? 0) === (b.visit ?? 0);
export const distance = (a: Point, b: Point) => Math.hypot(a[0] - b[0], a[1] - b[1], a[2] - b[2]);
const data = (v: unknown): ObjectData => v && typeof v === "object" && !Array.isArray(v) ? v as ObjectData : {};
const list = (v: unknown) => Array.isArray(v) ? v.slice(0, 32).map(data) : [];
const token = (v: unknown) => typeof v === "string" && /^[A-Za-z0-9_][A-Za-z0-9_:-]{0,95}$/.test(v) ? v : undefined;
const number = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v);
const where = (p: { x: number; y: number; z: number }): Point => [p.x, p.y, p.z];
function point(v: unknown): Point | undefined {
  const { x, y, z } = data(v);
  const [a, b, c] = Array.isArray(v) ? v : [x, y, z];
  if (number(a) && number(b) && number(c)) return [a, b, c];
}

// Projection always names the fields it understands. Do not copy nested
// actor data, action labels, free text, model output or evaluator state.
function fields(v: unknown, names: string): Details {
  const source = data(v), out: Details = {};
  for (const key of names.split(" ")) {
    const item = source[key];
    if (number(item) || typeof item === "boolean" || token(item)) out[key] = item as Details[string];
  }
  return out;
}
const ownerKeys = "workKind workTicks safetyTicks ownerTicks bodyStallTicks regionStallTicks workStallTicks lastAdvanceTick lastAdvance";
const effectKeys = "sequence ready raw served lastServedAt restored needed needsProcurement item phase operation retired workspace count cursor moved collected";
const routeKeys = "phase terrain netBlocks bestNetBlocks creditedBlocks targetBlocks bearingDegrees biomeChanges cutsWithoutView";
const bodyKeys = "health food air fire lava falling submerged incoming damage healed minAir";
const retain = new Set(["visit", "death", "receipt", "admission", "body", "effect", "stock", "gap", "coverage", "attempt", "transfer"]);
const group = (f: Fact) => f.dimension + "/" + f.subject;

/** Separate long-lived site identities from their observations and from
 * the latest state. An omission from a nearest list has no negative meaning.
 */
export class ObservationIndex {
  events: Fact[] = [];
  readonly places = new Map<string, Fact>();
  passages: Fact[] = [];
  frame?: Frame;
  evicted = 0;
  inventoryEvictedThrough = 0;
  lastGap?: Fact;
  private next = 0;
  private nextSite = 0;
  private readonly representative = new Map<string, string>();
  private scope?: Stamp;
  private starts = new Map<string, Point>();
  private receipts = new Set<string>();
  private stable?: Map<string, number>;
  private lastTask?: string;
  private lastOwner?: string;
  private lastRoute?: string;
  private lastBody?: string;
  private lastEncounter?: string;
  private departed?: Point;
  private base!: Pick<Fact, "tick" | "learned" | "visit" | "dimension" | "life" | "source" | "seq" | "revision">;

  private stamp(s: Stamp, learned: number, revision: number, source: string, seq?: number) {
    const { tick, life, dimension, visit = 0 } = s;
    this.base = { tick, life, dimension, visit, learned, revision, source, seq };
  }

  private fact(e: Evidence, live = false, tick = this.base.tick) {
    const fact: Fact = { ...this.base, ...e, ref: "e" + ++this.next, tick };
    if (live) this.frame!.live.push(fact);
    else {
      this.frame?.events.push(fact);
      this.events.push(fact);
      if (e.kind === "gap" || e.kind === "coverage") this.lastGap = fact;
      if (e.view === "passages" && e.from && e.pos) {
        this.passages.push(fact);
        if (this.passages.length > 256) this.passages.shift();
      }
    }
    return fact;
  }

  private trim() {
    // Reserve room for outcomes under sustained motion or perception churn.
    // Keep source order so an event query can still reconstruct reversals.
    if (this.events.length <= 2048) return;
    let excess = this.events.length - 2048;
    const important = new Set(this.events.filter(e => retain.has(e.kind)).slice(-512));
    this.evicted += excess;
    this.events = this.events.filter(f => {
      if (important.has(f) || !excess) return true;
      excess--;
      if (f.kind === "stock" || f.kind === "inventory" && f.details?.baseline)
        this.inventoryEvictedThrough = Math.max(this.inventoryEvictedThrough, f.revision);
      return false;
    });
  }

  private place(subject: string, at: unknown, outcome = "remembered", details?: Details, age = data(at).ageTicks) {
    const pos = point(at);
    if (!pos) return;
    const key = [this.base.dimension, subject, ...pos].join("/");
    const old = this.places.get(key);
    const known = number(age) && age >= 0 && age <= this.base.tick;
    const tick = known ? this.base.tick - age : this.base.tick;
    const unknownAge = outcome === "remembered" && !known;
    if (old && old.source !== "parent" && outcome === "remembered") {
      if (old.tick > tick || old.outcome === "empty") return;
      if (unknownAge || old.tick === tick) {
        if (old.outcome === "removed") return;
        if (!details || JSON.stringify(details) === JSON.stringify(old.details)) return old;
      }
    }
    const site = old?.site ?? "p" + ++this.nextSite;
    const updated = !old || old.source === "parent" || old.outcome !== outcome && outcome !== "remembered"
      || old.outcome === "removed"
      || JSON.stringify(old.details) !== JSON.stringify(details);
    // Repeated listings can refresh an age without flooding change history.
    const current = updated
      ? this.fact({ view: "places", kind: "landmark", site, subject, pos, details, outcome, unknownAge }, false, tick)
      : { ...old, tick, unknownAge, learned: this.base.learned };
    this.places.delete(key);
    this.places.set(key, current);
    this.representative.set(group(current), key);
    if (this.places.size > 512) {
      let victim = this.places.keys().next().value!;
      for (const [k, place] of this.places) {
        if (this.representative.get(group(place)) !== k || place.outcome === "removed") {
          victim = k;
          break;
        }
      }
      const label = group(this.places.get(victim)!);
      if (this.representative.get(label) === victim) this.representative.delete(label);
      this.places.delete(victim);
      this.evicted++;
    }
    return current;
  }

  private enter(s: Stamp, pos: Point) {
    if (this.scope && sameVisit(this.scope, s)) return;
    const previous = this.scope;
    this.scope = this.base;
    this.starts.clear();
    this.stable = undefined;
    this.lastTask = this.lastOwner = this.lastRoute = this.lastBody = this.lastEncounter = undefined;
    // Witnessed endpoints describe the direction of this transfer only.
    // Never derive a destination by scaling coordinates.
    if (previous && previous.life === s.life && previous.dimension !== s.dimension && this.departed) {
      this.place("arrival", pos, "sampled");
      this.fact({ view: "passages", kind: "transfer", subject: "arrival", pos, from: this.departed,
        outcome: "sampled", details: { fromDimension: previous.dimension } });
    }
    this.fact({ view: "events", kind: "visit", subject: "scope", pos,
      outcome: previous && previous.life !== s.life ? "respawn" : previous ? "transfer" : "start" });
  }

  private receipt(d: ObjectData, pos: Point) {
    const workId = token(d.id), subject = token(d.kind), outcome = token(d.outcome);
    if (!workId || !subject || !outcome) return;
    const tick = number(d.tick) ? d.tick : this.base.tick;
    const key = [workId, tick, outcome].join("/");
    if (this.receipts.has(key) || tick < this.scope!.tick && this.base.revision > 1) return;
    this.receipts.add(key);
    if (this.receipts.size > 128) this.receipts.delete(this.receipts.values().next().value!);
    const from = this.starts.get(workId);
    const details = fields(d, "target reasonCode workTicks workStallTicks lastAdvanceTick lastAdvance effortThroughTick");
    // Receipts describe a local physical result. Only extract known numeric
    // costs from the explanation, which may contain model-supplied prose.
    const cuts = typeof d.detail === "string" && /\b(\d{1,5}) (?:cuts|blocks cut)\b/i.exec(d.detail);
    if (cuts) details.cuts = Number(cuts[1]);
    if (["encounter", "hunt_entity", "collect_drops"].includes(subject) && typeof d.detail === "string") {
      const gain = /(?:^|, )gained (\d{1,5}) ([a-z0-9_]{1,64}) of (\d{1,5}) requested$/.exec(d.detail);
      if (gain) {
        details.reportedGain = Number(gain[1]);
        details.item = gain[2]!;
        details.requested = Number(gain[3]);
      }
    }
    // ChestVisit publishes a closed-menu receipt with the actual container
    // position. A later sighting of its block says nothing about its contents.
    if (subject === "interact_block" && typeof d.detail === "string" &&
        /^(?:minecraft:)?(?:container|chest|trapped_chest|barrel)$/.test(String(d.target))) {
      const empty = / at (-?\d{1,8}), (-?\d{1,3}), (-?\d{1,8}), container empty$/.exec(d.detail);
      if (empty) this.place("chest", empty.slice(1).map(Number), "empty");
    }
    this.fact({ view: "work", kind: "receipt", subject, workId, outcome, details }, false, tick);
    if (from && ["explore", "explore_cave", "navigate", "dig_down", "descend_drop"].includes(subject)) {
      this.fact({ view: "passages", kind: "attempt", subject, workId, from, pos, outcome, details }, false, tick);
    }
    if (outcome !== "interrupted") this.starts.delete(workId);
  }

  private owner(d: ObjectData, pos: Point, live = false) {
    const subject = token(d.owner), workId = token(d.workId);
    if (!subject) return;
    if (workId && !this.starts.has(workId)) this.starts.set(workId, pos);
    const id = subject + "/" + workId;
    const e = { view: "work", kind: "owner", subject, workId, pos, details: fields(d, ownerKeys) } as const;
    if (this.lastOwner !== id) this.fact(e);
    if (live) this.fact(e, true);
    this.lastOwner = id;
  }

  private change(subject: string, amount: number) {
    if (!amount) return;
    this.fact({ view: "effects", kind: "stock", subject, outcome: amount > 0 ? "gain" : "decrease",
      details: { delta: amount } });
  }

  private effect(subject: string, d: ObjectData, live = false) {
    const pos = point(d.site);
    this.fact({ view: "effects", kind: "effect", subject, outcome: token(d.phase),
      details: fields(d, effectKeys), pos }, live);
    for (const item of list(d.outstanding)) this.fact({ view: "effects", kind: "outstanding",
      subject: token(item.item) ?? subject, details: fields(item, "count phase"), pos: point(item.site) }, live);
  }

  private dispositions(value: unknown, live = false) {
    for (const slot of list(value)) {
      const subject = token(slot.id), workId = token(slot.workId), outcome = token(slot.status);
      if (subject && outcome)
        this.fact({ view: "work", kind: "disposition", subject, workId, outcome }, live);
    }
  }

  private actor(f: ActorFact) {
    const d = f.data, pos = where(f), subject = token(d.subject);
    this.stamp(f, this.frame!.tick, this.frame!.revision, f.source, f.seq);
    this.enter(f, pos);
    this.departed = pos;
    switch (f.kind) {
      case "visit": break;
      case "death": this.fact({ view: "events", kind: "death", subject: "self", pos }); break;
      case "admission":
        this.fact({ view: "work", kind: "admission", subject: "plan",
          workId: token(d.planId), outcome: d.accepted === true ? "accepted" : "declined" });
        this.dispositions(d.dispositions);
        break;
      case "owner": this.owner(d, pos); break;
      case "receipt": this.receipt(d, pos); break;
      case "inventory": {
        this.fact({ view: "effects", kind: "inventory", subject: "inventory",
          details: fields(d, "stable baseline pickUses") });
        if (d.stable === true && d.baseline === false) {
          for (const [item, amount] of Object.entries(data(d.delta)).slice(0, 96))
            if (token(item) && number(amount)) this.change(item, amount);
        }
        break;
      }
      case "body": this.fact({ view: "self", kind: "body", subject: "health", pos, details: fields(d, bodyKeys) }); break;
      case "contact": if (subject) this.fact({ view: "encounters", kind: "contact", subject, pos: point(d),
        outcome: token(d.change), details: fields(d, "type episode firstTick lastTick closest dist") }); break;
      case "landmark": if (subject) this.place(subject, d, d.change === "removed" ? "removed" : "seen"); break;
      case "effect": if (token(d.area)) this.effect(String(d.area), d); break;
      case "movement": this.fact({ view: "passages", kind: "movement", subject: "approach", pos, outcome: "sampled",
        workId: token(d.workId), from: point([d.fromX, d.fromY, d.fromZ]), details: fields(d, "owner fromTick grounded") }); break;
      case "gap":
      case "coverage": this.fact({ view: "events", kind: f.kind, subject: subject ?? "journal",
        details: fields(d, "from to critical omitted") }); break;
    }
  }

  private sites(s: Snapshot) {
    const leads = data(s.travelLeads), masonry = data(leads.masonry);
    for (const lead of list(leads.nearest)) if (token(lead.kind)) {
      const details = fields(lead, "block eye needsRecheck previouslySeenStill");
      this.place(String(lead.kind), lead, "remembered", Object.keys(details).length ? details : undefined);
    }
    this.place("masonry_clear_above", masonry.clearAbove);
    this.place("masonry_highest", masonry.highest);
    this.place("masonry_lowest", masonry.lowest);
    for (const bank of list(leads.waterBanks)) this.place("water_bank", { ...data(bank.stand), ageTicks: bank.ageTicks });
    this.place("still_lava", data(s.nearbyFluids).nearestStillLava);
    this.place("still_water", data(s.nearbyFluids).nearestStillWater);
    const caves = data(s.caves);
    this.place("cave_entrance", caves.nearestEntrance);
    for (const stair of list(caves.dugStaircases)) this.fact({ view: "passages", kind: "staircase",
      subject: "staircase", from: point(stair.entry), pos: point(stair.deepest), outcome: "dug" }, true);
    if (s.dimension === "minecraft:overworld") for (const kind of ["bed", "chest", "furnace"])
      this.place("camp_" + kind, data(s.camp)[kind]);
    const env = data(s.environment);
    this.place("log", env.logLead);
    if (!s.diagnosticOreReveal) for (const ore of ["coal", "iron", "diamond"]) {
      const group = data(data(env.oreDeposits)[ore]);
      for (const site of list(group.sites)) {
        const details = fields(site, "access seen steps");
        const lead = this.place(ore, site.pos, "remembered", details, site.ageTicks);
        if (!lead) continue;
        this.fact({ view: "options", kind: "ore", subject: ore, pos: lead.pos,
          details: { ...details, ...fields(group, "pickUses") } }, true);
      }
    }
    for (const method of ["frame", "casting"]) {
      const quote = data(data(s.portal)[method]);
      if (typeof quote.ready === "boolean") this.fact({ view: "options", kind: "quote", subject: method,
        pos: point(quote.anchor), details: { ...fields(s.portal, "assessedAt"),
          ...fields(quote, "ready canPrepare validSite inProgress needSupports needSources needObsidian") } }, true);
    }
  }

  private contacts(s: Snapshot) {
    const env = data(s.environment);
    const add = (d: ObjectData, name: unknown, type: string) => {
      const subject = token(name);
      if (!subject || !number(d.distance ?? d.dist)) return;
      const outcome = d.occluded === true ? "estimated" : "visible";
      const e = { view: "encounters", kind: "contact", subject, pos: point(d), outcome,
        details: { ...fields(d, "count melee reachable equippedToTrade"), type, dist: Number(d.distance ?? d.dist) } } as const;
      this.fact(e, true);
      if (!s.facts) this.fact(e);
    };
    for (const d of list(s.targets)) add(d, d.target, "target");
    for (const d of list(data(s.combat).threats)) add(d, d.kind, "hostile");
    add(data(env.calmEnderman), "enderman", "calm");
    for (const d of list(env.nearbyPiglins)) add(d, "piglin", "trader");
    for (const d of list(env.nearbyFletchers)) add(d, "fletcher", "trader");
    for (const d of list(env.nearbyDrops)) add(d, d.item, "drop");
    for (const d of list(env.audioCues)) if (token(d.kind)) this.fact({ view: "encounters", kind: "sound",
      subject: String(d.kind), outcome: "heard", details: fields(d, "dir proximity ageSec") }, true);
    const combat = data(s.encounter), subject = token(combat.target);
    if (subject) {
      const details = fields(combat, "job boundAt baseline melee challenge sawDrop released shotsLeft");
      const entry = { view: "encounters", kind: "encounter", subject, workId: token(combat.id),
        from: point(combat), outcome: token(combat.status), details } as const;
      this.fact({ ...entry, details: { ...details, ...fields(combat, "ticksLeft lastSeen") } }, true);
      const key = JSON.stringify(entry);
      if (key !== this.lastEncounter) this.fact(entry);
      this.lastEncounter = key;
    }
  }

  private current(s: Snapshot) {
    const pos = where(s), live = this.frame!;
    this.stamp(s, s.tick, live.revision, "snapshot");
    this.enter(s, pos);
    this.departed = pos;
    const body = { health: s.health, food: s.food, stable: live.stable, ...fields(s.spatial, "onFire inLava inWater"),
      ...fields(s.tools, "pickUses pickaxes hasShovel hasAxe woodPlanks"), ...fields(s.inventorySpace, "freeSlots"),
      ...fields(s.combat, "shieldBlocks openEscapeBearings incomingArrow foodCount rawMeat") };
    this.fact({ view: "self", kind: "body", subject: "health", pos, details: body }, true);
    if (!s.facts && this.lastBody !== JSON.stringify(body)) {
      this.fact({ view: "self", kind: "body", subject: "health", pos, details: body });
      this.lastBody = JSON.stringify(body);
    }
    const stock = new Map<string, number>();
    for (const [item, count] of Object.entries(s.inventory).slice(0, 96)) if (token(item) && number(count)) {
      stock.set(item, count);
      this.fact({ view: "self", kind: "carried", subject: item, details: { count, stable: live.stable } }, true);
    }
    if (!s.facts && live.stable) {
      if (this.stable) for (const item of new Set([...this.stable.keys(), ...stock.keys()]))
        this.change(item, (stock.get(item) ?? 0) - (this.stable.get(item) ?? 0));
      this.stable = stock;
    }
    for (const area of ["inventory", "meal", "camp", "furnace"]) {
      const effect = data(s.effects)[area];
      if (effect) this.effect(area, data(effect), true);
    }
    if (s.activeFurnace) this.fact({ view: "effects", kind: "cooking", subject: "furnace",
      pos: point(s.activeFurnace), details: fields(s.activeFurnace, "remainingSec") }, true);
    this.owner(data(s.effort), pos, true);
    this.dispositions(s.modelOrders, true);
    for (const option of [...list(s.fieldWork), ...list(s.onEnd)]) {
      const task = option.next ? data(option.next) : option;
      const subject = token(task.kind);
      if (subject) this.fact({ view: "options", kind: "alternative", subject, workId: token(task.id),
        details: { ...fields(option, "when job after eligible ready"), ...fields(task, "count target") } }, true);
    }
    const active = data(s.activeTask), id = token(active.id);
    if (id && !this.starts.has(id)) this.starts.set(id, pos);
    while (this.starts.size > 64) this.starts.delete(this.starts.keys().next().value!);
    for (const task of [active, ...list(s.queuedTasks)]) {
      const subject = token(task.kind);
      if (!subject) continue;
      if (subject === "interact_block" && task.knownEmpty === true) this.place("chest", task.pos, "empty");
      const work = { view: "work", kind: task === active ? "active" : "queued", subject, workId: token(task.id),
        pos: point(task.pos), details: fields(task, "target count source endingSoon knownEmpty") } as const;
      this.fact(work, true);
      if (task === active && id !== this.lastTask) this.fact(work);
    }
    if (!s.facts) {
      for (const r of list(s.recentReceipts)) this.receipt(r, pos);
      if (this.lastTask && this.lastTask !== id && this.starts.has(this.lastTask))
        this.fact({ view: "work", kind: "switch", subject: "work", workId: this.lastTask, outcome: "no_longer_active" });
    }
    this.lastTask = id;
    if (s.resourceExpedition) {
      const details = fields(s.resourceExpedition, routeKeys);
      const key = JSON.stringify([id, details]);
      const e = { view: "passages", kind: "progress", subject: "expedition", workId: id, pos, details } as const;
      this.fact(e, true);
      if (key !== this.lastRoute) this.fact(e);
      this.lastRoute = key;
    }
    this.sites(s);
    this.contacts(s);
  }

  append(s: Snapshot, facts: ActorFact[] = []) {
    const { life, visit = 0, dimension, tick } = s;
    const revision = (this.frame?.revision ?? 0) + 1;
    const frame: Frame = { revision, life, visit, dimension, tick, pos: where(s), health: s.health,
      through: Number(data(s.facts).through ?? 0), stable: s.tools?.stable === true, live: [], events: [] };
    this.frame = frame;
    for (const f of facts) this.actor(f);
    this.current(s);
    this.trim();
    return frame;
  }

  finish(facts: ActorFact[], tick: number) {
    if (!this.frame) return;
    this.frame = { ...this.frame, tick, events: [], revision: this.frame.revision + 1 };
    for (const f of facts) this.actor(f);
    this.trim();
  }

  restore(history: ObservationHistory) {
    for (const p of history.places) {
      this.stamp({ ...p, life: 0 }, 0, 0, "parent");
      this.place(p.kind, p, "historical");
    }
    for (const p of history.passages) {
      this.stamp({ ...p, life: 0 }, 0, 0, "parent");
      this.fact({ view: "passages", kind: "attempt", subject: p.kind, from: [...p.from], pos: [...p.to], outcome: p.outcome });
    }
  }

  portable(): ObservationHistory {
    const places: ObservationHistory["places"] = [], passages: ObservationHistory["passages"] = [];
    const sites = [...this.places.values()].reverse().filter(p => p.outcome !== "removed" && p.outcome !== "empty");
    const first = new Set<string>();
    const distinct = sites.filter(p => {
      if (first.has(group(p))) return false;
      first.add(group(p));
      return true;
    });
    for (const p of new Set([...distinct, ...sites])) {
      if (!p.pos) continue;
      const [x, y, z] = p.pos.map(Math.floor);
      const parsed = historicalPlace.safeParse({ dimension: p.dimension, kind: p.subject, x, y, z, tick: p.tick });
      if (parsed.success) places.push(parsed.data);
      if (places.length === 64) break;
    }
    const links = [...this.passages, ...(this.frame?.live ?? []).filter(e => e.kind === "staircase")].reverse();
    for (const p of links.sort((a, b) => Number(a.outcome === "sampled") - Number(b.outcome === "sampled"))) {
      if (p.kind === "transfer") continue;
      const parsed = historicalPassage.safeParse({ dimension: p.dimension, kind: p.subject,
        from: p.from?.map(Math.floor), to: p.pos?.map(Math.floor), tick: p.tick,
        outcome: p.outcome === "completed" ? "sampled" : p.outcome });
      if (parsed.success) passages.push(parsed.data);
      if (passages.length === 32) break;
    }
    return { v: 1, places, passages };
  }
}
