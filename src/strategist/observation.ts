import { distance, ObservationIndex, sameVisit, type Fact, type Frame, type Snapshot } from "./observation-index.ts";
import { evidence, ObservationQueries } from "./observation-query.ts";
import { isObservationHistory, parseInspection, type Inspection, type ObservationRequest } from "./observation-schema.ts";
import { ObservationStream, type ActorFact, type ObservationStatus } from "./observation-stream.ts";
import { ObservationWatches } from "./observation-watches.ts";

export { inspectWorldTool, isObservationHistory, observationParameter, observationPrompt, parseInspection, parseObservation,
  type Inspection, type ObservationHistory, type ObservationRequest } from "./observation-schema.ts";
export type { ObservationStatus } from "./observation-stream.ts";
export type ObservationView = ReturnType<ObservationMemory["view"]>;

function immutable<T>(value: T): T {
  if (value && typeof value === "object" && !Object.isFrozen(value)) {
    for (const field of Object.values(value)) immutable(field);
    Object.freeze(value);
  }
  return value;
}

const consequential = new Set(["death", "visit", "body", "owner", "switch", "receipt", "stock", "effect", "gap", "coverage"]);
const anchors = new Set(["arrival", "nether_portal", "end_portal", "end_exit", "camp_bed", "camp_chest", "camp_furnace"]);

function brief(index: ObservationIndex, delivered: Set<string>) {
  const frame = index.frame!;
  const unseen = index.events.filter(f => (sameVisit(frame, f) || f.kind === "death")
    && !delivered.has(f.ref) && consequential.has(f.kind));
  const latest = [...unseen].reverse();
  const body = unseen.filter(e => typeof e.details?.health === "number");
  const low = body.reduce<Fact | undefined>((a, b) => !a || Number(b.details!.health) < Number(a.details!.health) ? b : a, undefined);
  const important = [low, body.at(-1), latest.find(e => e.kind === "death"), latest.find(e => e.kind === "receipt"),
    latest.find(e => e.outcome === "interrupted"), latest.find(e => e.details?.fire || e.details?.onFire || e.details?.lava),
    latest.find(e => e.kind === "owner" && e.subject === "safety"), latest.find(e => e.kind === "stock" && e.outcome === "gain"),
    latest.find(e => e.kind === "stock" && e.outcome === "decrease"), latest.find(e => e.kind === "effect")];
  const selected = new Set(important.filter((e): e is Fact => !!e));
  for (const f of latest) {
    if (selected.size >= 8) break;
    if (f.kind !== "body") selected.add(f);
  }
  const compact = (f: Fact) => ({ ref: f.ref, tick: f.tick, kind: f.kind, subject: f.subject, workId: f.workId,
    ...(sameVisit(f, frame) ? {} : { life: f.life, dimension: f.dimension, visit: f.visit }),
    outcome: f.outcome, details: f.details, site: f.site, pos: f.pos, from: f.from });
  const changes = unseen.filter(f => selected.has(f)).map(compact);
  const sites = [...index.places.values()].filter(f => f.dimension === frame.dimension && f.outcome !== "removed" && f.outcome !== "empty")
    .sort((a, b) => distance(a.pos!, frame.pos) - distance(b.pos!, frame.pos));
  const leads = new Map<string, Fact>();
  for (const f of sites) if (!leads.has(f.subject)) leads.set(f.subject, f);
  const anchor = sites.find(f => anchors.has(f.subject));
  const outcome = [...index.events].reverse().find(e => e.kind === "receipt" && sameVisit(e, frame));
  const route = frame.live.find(e => e.kind === "progress");
  const owner = frame.live.find(e => e.kind === "owner");
  const passage = [...index.passages].reverse().find(e => e.dimension === frame.dimension && e.kind !== "movement");
  return {
    healthLow: low?.details?.health, changes, omitted: unseen.length - changes.length,
    owner: owner && compact(owner), progress: route && compact(route), lastOutcome: outcome && compact(outcome),
    unsettled: frame.live.filter(f => f.kind === "outstanding" || f.kind === "cooking").slice(0, 4).map(compact),
    returnAnchor: anchor && evidence(anchor, frame), passage: passage && evidence(passage, frame),
    leads: [...leads.values()].filter(f => f !== anchor).slice(0, 3).map(f => evidence(f, frame)),
    sites: sites.length,
  };
}

/** One instance belongs to one run. Sampling is independent of model calls,
 * tool reads and Java admission. Only accepting an issued basis acknowledges
 * the facts and watch versions actually presented in it.
 */
export class ObservationMemory {
  private readonly stream = new ObservationStream();
  private readonly index = new ObservationIndex();
  private readonly queries = new ObservationQueries();
  private readonly subscriptions = new ObservationWatches();
  private readonly issued = new WeakMap<object, Frame>();
  private readonly delivered = new Set<string>();
  private reading: Inspection | null = null;
  private accepted = 0;
  private run?: string;
  private restored = false;
  private streaming = false;
  private closed = false;
  private chain = Promise.resolve();

  importHistory(value: unknown) {
    if (this.restored || this.run || !isObservationHistory(value)) return false;
    this.index.restore(value);
    this.restored = true;
    return true;
  }
  exportHistory() { return this.index.portable(); }
  pending() { return this.subscriptions.waiting(); }

  // Use deltas between settled inventories. The decision snapshot itself
  // can be mid-transfer, when an apparent empty slot is not a baseline.
  stockChange(basis: ObservationView, item: string) {
    const from = this.issued.get(basis), current = this.index.frame;
    if (this.closed || !from || !current?.stable || !sameVisit(from, current)
        || this.index.inventoryEvictedThrough > from.revision || (this.index.lastGap?.revision ?? 0) > from.revision) return;
    let net = 0;
    for (const event of this.index.events) {
      if (event.revision <= from.revision || !sameVisit(event, current)) continue;
      if (event.kind === "inventory" && event.details?.baseline) return;
      if (event.kind === "stock" && event.subject === item && typeof event.details?.delta === "number")
        net += event.details.delta;
    }
    return net;
  }

  observe(s: Snapshot, facts: ActorFact[] = []) {
    if (this.run !== undefined && s.run !== this.run) return false;
    const previous = this.index.frame;
    if (previous && (s.tick < previous.tick || s.tick === previous.tick && sameVisit(previous, s) && !facts.length))
      return false;
    this.run = s.run;
    if (previous && !sameVisit(previous, s)) {
      this.queries.clear();
      this.subscriptions.clear();
      this.reading = null;
    }
    const frame = this.index.append(s, facts);
    this.subscriptions.observe(frame);
    return true;
  }

  private serialized(task: () => Promise<ObservationStatus>) {
    const result = this.chain.then(task);
    this.chain = result.then(() => {}, () => {});
    return result;
  }

  sample(dir: string, s: Snapshot) {
    return this.serialized(async () => {
      if (this.closed || this.run !== undefined && s.run !== this.run || this.streaming && s.facts === undefined)
        return { ready: false, failed: true, reason: "actor_stream_mismatch", closed: this.closed, through: 0, gaps: 0 };
      if (this.index.frame && s.tick < this.index.frame.tick)
        return { ready: false, failed: false, reason: "older_snapshot", closed: false, through: this.index.frame.through, gaps: 0 };
      // Older snapshot-only fixtures have no committed change stream.
      if (s.facts === undefined) {
        this.observe(s);
        return { ready: true, failed: false, closed: false, through: 0, gaps: 0 };
      }
      this.streaming = true;
      const { status, facts } = await this.stream.read(dir, s);
      if (status.ready) this.observe(s, facts);
      return status;
    });
  }

  close(dir: string) {
    return this.serialized(async () => {
      const { status, facts } = await this.stream.read(dir);
      if (status.ready && status.closed && facts.length) this.index.finish(facts, status.tick!);
      if (status.closed) {
        this.closed = true;
        this.subscriptions.clear();
        this.queries.clear();
      }
      return status;
    });
  }

  inspect(request: Inspection) {
    const checked = parseInspection(request);
    if (typeof checked === "string") return immutable({ error: checked });
    if (!this.index.frame) return immutable({ error: "no_observation" });
    return immutable(this.queries.inspect(this.index, checked, this.accepted));
  }

  view() {
    const frame = this.index.frame;
    if (!frame) throw new Error("Missing observation basis.");
    const { revision, tick, life, visit, dimension, through, stable } = frame;
    const result = immutable({ revision, tick, life, visit, dimension, through, stable,
      coverage: this.index.lastGap ? "incomplete" : "sampled", evicted: this.index.evicted,
      lastGap: this.index.lastGap && evidence(this.index.lastGap, frame),
      ...brief(this.index, this.delivered),
      watches: this.subscriptions.watches(), notices: this.subscriptions.notices(frame),
      readings: this.reading && this.inspect(this.reading) });
    this.issued.set(result, frame);
    return result;
  }

  accept(basis: ObservationView, request?: ObservationRequest | null) {
    const frame = this.issued.get(basis), current = this.index.frame;
    if (this.closed || !frame || !current || !sameVisit(frame, current) || frame.revision < this.accepted)
      return { admitted: false, reason: "stale_observation" };
    this.issued.delete(basis);
    this.accepted = frame.revision;
    for (const e of basis.changes) this.delivered.add(e.ref);
    if (this.delivered.size > 2048) {
      const retained = new Set(this.index.events.map(f => f.ref));
      for (const ref of this.delivered) if (!retained.has(ref)) this.delivered.delete(ref);
    }
    if (request?.read) this.reading = request.read.length ? { queries: structuredClone(request.read) } : null;
    return this.subscriptions.accept(frame, basis.notices, request);
  }
}
