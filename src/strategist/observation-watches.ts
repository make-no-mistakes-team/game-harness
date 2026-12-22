import { sameVisit, type Fact, type Frame } from "./observation-index.ts";
import type { ObservationRequest, Watch } from "./observation-schema.ts";

interface Subscription {
  rule: Watch;
  expires: number;
  latched: Set<number>;
  fired?: number;
}

interface Notice {
  id: string;
  when: Watch["when"];
  subject: string;
  version: number;
  firstTick: number;
  latestTick: number;
  firstRef: string;
  latestRef: string;
  count: number;
  closest?: number;
  lowestHealth?: number;
  outcome?: string;
}
const levels = new Set(["body", "owner", "contact"]);
const changes = new Set([...levels, "stock", "receipt", "landmark", "gap", "coverage"]);

function missing(frame: Frame, rule: Watch) {
  return frame.events.some(e => e.kind === "gap" || e.kind === "coverage" &&
    (e.subject === "contacts" && rule.when === "sighted" || e.subject === "landmarks" && rule.when === "place_changed"));
}

/** Watches express interest only. Prepare before admission, replay after
 * admission, and acknowledge just the notice versions in the accepted basis.
 */
export class ObservationWatches {
  private readonly history: Frame[] = [];
  private retained = 0;
  private readonly active = new Map<string, Subscription>();
  private readonly pending = new Map<string, Notice>();
  private readonly episodes = new Map<number, Fact>();
  private version = 0;

  clear() {
    this.history.length = this.retained = 0;
    this.active.clear();
    this.pending.clear();
    this.episodes.clear();
  }

  waiting() { return this.pending.size > 0; }
  watches() {
    return [...this.active.values()].filter(w => w.fired === undefined || w.rule.rearm)
      .map(w => ({ ...w.rule, expires: w.expires }));
  }
  notices(frame: Frame) {
    return [...this.pending.values()].map(n => {
      const current = n.when === "sighted"
        ? frame.live.some(e => e.kind === "contact" && e.subject === n.subject && e.outcome === "visible")
          ? "visible" : n.outcome === "lost" ? "contact_lost" : "unknown"
        : undefined;
      return { ...n, current };
    });
  }

  observe(frame: Frame) {
    const sample = { ...frame, events: frame.events.filter(e => sameVisit(e, frame) && changes.has(e.kind)),
      live: frame.live.filter(e => levels.has(e.kind)) };
    // The actor reports every range crossing even when a visible entity
    // is missing from the shorter target list. Keep the last measured
    // band, never relabel its old position as currently visible.
    const gap = sample.events.some(e => e.kind === "gap" || e.kind === "coverage" && e.subject === "contacts");
    if (gap) this.episodes.clear();
    else for (const e of sample.events) {
      if (e.kind !== "contact" || typeof e.details?.episode !== "number") continue;
      const id = e.details.episode;
      if (e.outcome === "lost") this.episodes.delete(id);
      else this.episodes.set(id, e);
      if (this.episodes.size > 48) this.episodes.delete(this.episodes.keys().next().value!);
    }
    sample.live.push(...this.episodes.values());
    this.history.push(sample);
    this.retained += sample.events.length;
    while (this.history.length > 128 || this.retained > 4096 && this.history.length > 1)
      this.retained -= this.history.shift()!.events.length;
    for (const w of this.active.values()) {
      if (gap && w.rule.when === "sighted") w.latched.clear();
      this.evaluate(w, sample, missing(sample, w.rule));
      if (frame.tick >= w.expires) this.active.delete(w.rule.id);
    }
  }

  accept(basis: Frame, versions: { id: string; version: number }[], request?: ObservationRequest | null) {
    for (const { id, version } of versions) if (this.pending.get(id)?.version === version) this.pending.delete(id);
    const incomplete: string[] = [];
    if (request?.watches) {
      const retained = new Map(this.active);
      this.active.clear();
      const frames = this.history.filter(s => s.revision >= basis.revision);
      const latest = frames.at(-1)!;
      for (const rule of request.watches) {
        const old = retained.get(rule.id);
        const expires = basis.tick + rule.ticks;
        const same = old && (old.fired === undefined || old.rule.rearm) && JSON.stringify(old.rule) === JSON.stringify(rule);
        const w: Subscription = same ? { ...old, expires } : { rule: { ...rule }, expires, latched: new Set() };
        if (!same) {
          if (frames[0]?.revision !== basis.revision || frames.some(s => s.revision > basis.revision && missing(s, rule))) {
            incomplete.push(rule.id);
            this.evaluate(w, latest, true);
          } else {
            // Only the level at the original decision, then every change
            // through admission. A fleeting encounter is still evidence.
            for (const sample of frames) this.evaluate(w, sample, sample.revision === basis.revision);
          }
        }
        if (latest.tick < expires) this.active.set(rule.id, w);
      }
    }
    for (const id of request?.remove ?? []) this.active.delete(id);
    return { admitted: true, watches: this.watches(), incomplete };
  }

  private evaluate(w: Subscription, sample: Frame, onlyCurrent: boolean) {
    const { rule } = w;
    if (!onlyCurrent) for (const e of sample.events) this.check(w, e);
    if (sample.tick >= w.expires) return;
    if (rule.when === "sighted") {
      const seen = sample.live.filter(e => e.kind === "contact" && e.subject === rule.subject);
      const recorded = seen.filter(e => e.source === "visible");
      const visible = recorded.length ? recorded : seen.filter(e => e.outcome === "visible");
      if (!sample.through && !visible.length) w.latched.clear();
      if (onlyCurrent || !sample.through) for (const e of visible) this.check(w, e);
    } else for (const e of sample.live) this.check(w, e);
  }

  private check(w: Subscription, e: Fact) {
    if (e.tick >= w.expires) return;
    const { id, subject, when, threshold, rearm } = w.rule;
    if (subject && e.subject !== subject && e.workId !== subject) return;
    const previous = this.pending.get(id);
    let active = true, reset = false, episode = 0;
    let closest = previous?.closest, lowestHealth = previous?.lowestHealth;
    switch (when) {
      case "stock_changed": if (e.kind !== "stock") return; break;
      case "place_changed": if (e.kind !== "landmark") return; break;
      case "receipt": if (e.kind !== "receipt") return; break;
      case "health_below": {
        if (e.kind !== "body" || typeof e.details?.health !== "number") return;
        active = e.details.health < threshold!;
        reset = e.details.health >= threshold!;
        if (active) lowestHealth = Math.min(e.details.health, lowestHealth ?? Infinity);
        break;
      }
      case "stalled": {
        if (e.kind !== "owner" || e.subject !== "work" || typeof e.details?.workStallTicks !== "number") return;
        active = e.details.workStallTicks >= threshold!;
        reset = !active;
        break;
      }
      case "sighted": {
        if (e.kind !== "contact" || e.outcome === "estimated" || typeof e.details?.dist !== "number") return;
        const d = e.details.dist;
        episode = Number(e.details.episode ?? 0);
        active = e.outcome !== "lost" && d <= threshold!;
        reset = e.outcome === "lost" || d > threshold! + 1;
        if (active) closest = Math.min(d, closest ?? Infinity);
        if (previous && w.latched.has(episode) && typeof e.details.closest === "number")
          closest = Math.min(e.details.closest, closest ?? Infinity);
        break;
      }
    }
    const edge = active && !w.latched.has(episode) && (w.fired === undefined || rearm);
    if (reset) {
      w.latched.delete(episode);
      w.latched.delete(0);
    }
    if (active && levels.has(e.kind)) w.latched.add(episode);
    if (w.latched.size > 48) w.latched.delete(w.latched.values().next().value!);
    if (!edge && (!previous || previous.closest === closest && previous.lowestHealth === lowestHealth
        && !(e.outcome === "lost" && previous.outcome !== "lost"))) return;
    if (edge) w.fired = e.tick;
    this.pending.set(id, { id, when, subject: e.subject, version: ++this.version, firstTick: previous?.firstTick ?? e.tick,
      firstRef: previous?.firstRef ?? e.ref, latestTick: e.tick, latestRef: e.ref,
      count: (previous?.count ?? 0) + Number(edge), closest, lowestHealth, outcome: e.outcome });
  }
}
