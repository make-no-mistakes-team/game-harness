import { createHash } from "node:crypto";
import { distance, sameVisit, type Fact, type Frame, type ObservationIndex, type Point } from "./observation-index.ts";
import type { Inspection, Query } from "./observation-schema.ts";

export function evidence(f: Fact, now: Frame, supersededBy?: string) {
  const { unknownAge, ...fact } = f;
  const parent = f.source === "parent";
  const presence = supersededBy ? "superseded" : parent || !sameVisit(f, now) || f.revision !== now.revision ? "historical"
    : f.outcome === "removed" || f.outcome === "lost" || f.outcome === "estimated" || f.outcome === "heard" ? f.outcome
    : f.view === "places" ? "last_known" : now.live.includes(f) ? "current" : "recorded";
  return { ...fact, presence, supersededBy, ageTicks: parent || unknownAge ? null : Math.max(0, now.tick - f.tick),
    dy: f.pos && now.dimension === f.dimension ? Math.round(f.pos[1] - now.pos[1]) : undefined };
}

function matches(f: Fact, q: Query, frame: Frame, accepted: number, anchor?: Point) {
  if (f.dimension !== (q.dimension ?? frame.dimension)) return false;
  if (q.outcome && f.outcome !== q.outcome) return false;
  if (q.since === "last-revision" && f.revision <= accepted) return false;
  if (typeof q.since === "number" && (f.source === "parent" || f.tick < q.since)
    || q.until !== null && (f.source === "parent" || f.tick > q.until)) return false;
  if (q.subject && ![f.kind, f.subject, f.site, f.ref, f.workId, f.details?.item, f.details?.target, f.details?.job]
    .includes(q.subject.replace(/^minecraft:/, ""))) return false;
  if ((q.sort === "highest" || q.sort === "lowest") && !f.pos) return false;
  if (!anchor) return true;
  if (!f.pos) return false;
  return !q.radius || distance(f.pos, anchor) <= q.radius;
}

function ordered(q: Query, anchor?: Point) {
  return (a: Fact, b: Fact) => {
    let order = 0;
    if (q.sort === "nearest" || q.near && !q.sort) order = distance(a.pos!, anchor!) - distance(b.pos!, anchor!);
    if (q.sort === "highest" || q.sort === "lowest") order = (q.sort === "lowest" ? 1 : -1) * (a.pos![1] - b.pos![1]);
    if (order) return order;
    const time = a.revision - b.revision || a.tick - b.tick || Number(a.ref.slice(1)) - Number(b.ref.slice(1));
    return q.sort === "earliest" ? time : -time;
  };
}

function summary(rows: Fact[]) {
  const groups = new Map<string, number>();
  const heights: number[] = [], health: number[] = [], ticks: number[] = [];
  let gained = 0, decreased = 0;
  for (const f of rows) {
    const key = f.outcome ?? f.subject;
    groups.set(key, (groups.get(key) ?? 0) + 1);
    if (f.source !== "parent") ticks.push(f.tick);
    if (f.pos) heights.push(f.pos[1]);
    if (typeof f.details?.health === "number") health.push(f.details.health);
    const delta = Number(f.details?.delta ?? 0);
    if (delta > 0) gained += delta;
    if (delta < 0) decreased -= delta;
  }
  const extrema = (values: number[]) => values.length ? [Math.min(...values), Math.max(...values)] : undefined;
  return { groups: [...groups].sort((a, b) => b[1] - a[1]).slice(0, 6), groupsOmitted: Math.max(0, groups.size - 6),
    y: extrema(heights), hp: extrema(health), ticks: extrema(ticks), gained, decreased };
}

interface Page {
  basis: Frame;
  selection: string;
  rows: Fact[];
  latest: Map<string, string>;
}

/** A page contains references to the original immutable rows in their
 * original order. Updating a site later cannot reorder an outstanding read.
 */
export class ObservationQueries {
  private pages = new Map<string, Page>();
  clear() { this.pages.clear(); }

  private select(index: ObservationIndex, q: Query, accepted: number) {
    const frame = index.frame!;
    const selection = JSON.stringify({ ...q, cursor: null });
    if (q.cursor) {
      const [id, position] = q.cursor.split("-");
      const page = this.pages.get(id!);
      if (!page || page.selection !== selection || !sameVisit(frame, page.basis) || Number(position) >= page.rows.length)
        return { error: "expired_or_mismatched_cursor" } as const;
      return { id: id!, offset: Number(position), ...page };
    }

    const sites = [...index.places.values()];
    const referenced = (id: string) => index.events.find(f => f.ref === id) ?? frame.live.find(f => f.ref === id)
      ?? sites.find(f => f.ref === id) ?? index.passages.find(f => f.ref === id);
    let anchor: Point | undefined;
    if (q.near && q.near !== "here") {
      const f = sites.find(f => f.site === q.near) ?? referenced(q.near);
      if (!f?.pos || f.dimension !== (q.dimension ?? frame.dimension)) return { error: "unknown_site_in_dimension" } as const;
      anchor = f.pos;
    } else if (q.near || q.radius || q.sort === "nearest") {
      if (q.dimension && q.dimension !== frame.dimension) return { error: "no_current_position_in_dimension" } as const;
      anchor = frame.pos;
    }
    let candidates: Fact[];
    if (q.view === "places") candidates = sites;
    else if (q.view === "events") {
      const single = q.subject && /^e\d+$/.test(q.subject) ? referenced(q.subject) : undefined;
      candidates = single ? [single] : index.events;
    }
    else {
      candidates = frame.live.filter(f => f.view === q.view);
      if (q.view !== "options" && (q.view !== "self" || q.since !== null || q.until !== null)) {
        candidates = candidates.concat(index.events.filter(f =>
          (f.view === q.view || q.view === "encounters" && f.kind === "receipt" &&
            ["hunt_entity", "encounter", "collect_drops"].includes(f.subject))
          && !(f.revision === frame.revision && f.source === "snapshot" && f.kind !== "receipt"
            && candidates.some(row => row.kind === f.kind && row.subject === f.subject))));
      }
    }
    const rows = candidates.filter(f => matches(f, q, frame, accepted, anchor)).sort(ordered(q, anchor));
    const id = createHash("sha256").update(JSON.stringify([selection, frame.revision, accepted])).digest("hex").slice(0, 24);
    const latest = new Map(sites.map(f => [f.site!, f.ref]));
    return { id, offset: 0, basis: frame, selection, rows, latest };
  }

  inspect(index: ObservationIndex, request: Inspection, accepted: number) {
    const frame = index.frame!;
    const selections = request.queries.map(q => this.select(index, q, accepted));
    const basis = selections.find(s => "basis" in s)?.basis ?? frame;
    const { revision } = basis;
    const results = selections.map((page, i) => {
      const q = request.queries[i]!;
      if (!("basis" in page)) return { view: q.view, error: page.error };
      if (page.basis.revision !== revision) return { view: q.view, error: "mixed_revisions" };
      const { id, offset, basis, selection, rows, latest } = page;
      const total = rows.length;
      if (!total) return { view: q.view, total, presence: "no_matching_evidence", rows: [] };
      if (q.sort === "summary") return { view: q.view, total, summary: summary(rows) };
      const selected = [];
      let bytes = 0;
      // A caller asking for more rows follows the same cursor as a caller
      // whose result hit the byte limit. Never size a buffer from this hint.
      const limit = Math.min(8, q.limit ?? 4);
      for (const f of rows.slice(offset, offset + limit)) {
        const current = f.site && latest.get(f.site);
        const row = evidence(f, basis, current === f.ref ? undefined : current);
        if (basis.revision !== frame.revision && row.presence === "current") row.presence = "historical";
        bytes += Buffer.byteLength(JSON.stringify(row));
        if (selected.length && bytes > 6000 / selections.length) break;
        selected.push(row);
      }
      const end = offset + selected.length;
      if (end < total) {
        this.pages.set(id, { basis, selection, rows, latest });
        if (this.pages.size > 16) this.pages.delete(this.pages.keys().next().value!);
      }
      return { view: q.view, total, offset, rows: selected, omitted: total - end,
        cursor: end < total ? id + "-" + end : undefined };
    });
    return { revision, latestRevision: frame.revision, tick: basis.tick, life: basis.life, visit: basis.visit,
      dimension: basis.dimension, stable: basis.stable, coverage: index.lastGap ? "incomplete" : "sampled",
      evicted: index.evicted, results };
  }
}
