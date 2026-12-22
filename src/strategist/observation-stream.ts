import { constants } from "node:fs";
import { open } from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { z } from "zod";
import { dimensions } from "./observation-schema.ts";

const natural = z.int().nonnegative();
const identity = { v: z.literal(1), actor: z.string().min(1).max(100) };
const point = { life: natural, visit: natural, dimension: dimensions, tick: natural };
const watermark = z.object({
  ...identity, through: natural, lost: natural, criticalLost: natural, failed: z.boolean(),
});
const marker = z.object({
  ...identity, ...point, run: z.string(), segment: z.int().positive(), bytes: natural.max(8 << 20),
  through: natural, closed: z.boolean(), x: z.number(), y: z.number(), z: z.number(),
});
const record = z.object({
  ...identity, ...point, run: z.string(), seq: z.int().positive(), critical: z.boolean(),
  kind: z.enum(["visit", "death", "admission", "receipt", "owner", "body", "inventory", "contact",
    "landmark", "movement", "effect", "coverage", "gap"]),
  x: z.number(), y: z.number(), z: z.number(),
  source: z.enum(["client", "inventory", "execution", "visible", "observed", "movement", "journal", "perception"]),
  data: z.record(z.string(), z.unknown()),
});
export type ActorFact = z.output<typeof record>;
const label = z.string().regex(/^[A-Za-z0-9_][A-Za-z0-9_:-]{0,95}$/);
const position = { x: z.number(), y: z.number(), z: z.number() };
// A committed sequence cannot quietly turn a damaged payment or receipt
// into a successful read of an empty change. Optional details are projected
// separately in ObservationIndex and never replayed from the raw payload.
const requiredData: Record<ActorFact["kind"], z.ZodType> = {
  visit: z.object({ reason: z.enum(["spawn", "respawn", "transfer"]) }),
  death: z.object({}),
  admission: z.object({ planId: label, accepted: z.boolean() }),
  receipt: z.object({ id: label, kind: label, outcome: label, tick: natural }),
  owner: z.object({ owner: z.enum(["work", "settlement", "idle", "safety"]) }),
  body: z.object({ health: z.number() }),
  inventory: z.object({ baseline: z.boolean(), stable: z.boolean(), delta: z.record(label, z.int()) }),
  effect: z.object({ area: z.enum(["meal", "camp", "inventory", "furnace"]) }),
  contact: z.object({ ...position, subject: label, episode: natural, dist: z.number().nonnegative(),
    change: z.enum(["seen", "range", "lost", "sample"]) }),
  landmark: z.object({ ...position, subject: label, change: z.enum(["seen", "removed"]) }),
  movement: z.object({ fromTick: natural, fromX: z.number(), fromY: z.number(), fromZ: z.number() }),
  coverage: z.object({ subject: z.enum(["contacts", "landmarks"]), omitted: natural }),
  gap: z.object({ from: natural, to: natural, critical: natural }),
};
export interface ObservationStatus {
  ready: boolean;
  failed: boolean;
  through: number;
  closed: boolean;
  gaps: number;
  reason?: string;
  actor?: string;
  tick?: number;
  life?: number;
  visit?: number;
  dimension?: string;
  x?: number;
  y?: number;
  z?: number;
}

interface Snapshot {
  run: string;
  tick: number;
  life: number;
  visit?: number;
  dimension: string;
  x: number;
  y: number;
  z: number;
  facts?: unknown;
}
type Commit = z.output<typeof marker>;
class JournalError extends Error {}

/** No caller-supplied path components other than the host's attempt directory.
 * The marker commits a byte prefix. Uncommitted JSONL tails are never parsed.
 */
async function readPrefix(path: string, offset: number, committed?: number) {
  const replaceable = path.endsWith(".json");
  for (let attempt = 0; attempt < 3; attempt++) {
    const file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    try {
      const stat = await file.stat();
      // ActorJournal atomically replaces facts.json. An open descriptor
      // on the retired inode can have zero links before either stat.
      // Reopen the current marker without consuming the retired prefix.
      if (replaceable && stat.nlink === 0) continue;
      const end = committed ?? stat.size;
      if (!stat.isFile() || stat.nlink !== 1 || stat.uid !== process.getuid?.() || stat.mode & 0o077
        || end > stat.size || end < offset || end > (replaceable ? 4096 : 8 << 20))
        throw new JournalError("unsafe_or_short_journal");
      const bytes = Buffer.alloc(end - offset);
      for (let i = 0; i < bytes.length;) {
        const { bytesRead } = await file.read(bytes, i, bytes.length - i, offset + i);
        if (!bytesRead) throw new JournalError("short_journal");
        i += bytesRead;
      }
      if (replaceable) {
        const after = await file.stat();
        if (after.nlink === 0) continue;
        if (after.nlink !== 1 || after.size !== stat.size) throw new JournalError("unsafe_or_short_journal");
      }
      return bytes;
    } finally {
      await file.close();
    }
  }
  throw new JournalError("marker_replaced");
}

/** Single reader. Keep committed changes newer than a snapshot separate from
 * its pose and stock. A decision must wait for a new basis after critical news.
 */
export class ObservationStream {
  private segment = 1;
  private offset = 0;
  private actor?: string;
  private run?: string;
  private last?: ActorFact;
  private pending: ActorFact[] = [];
  private through = 0;
  private gaps = 0;
  private failure?: string;
  private waiting?: { through: number; since: number };
  constructor(private readonly now = () => performance.now()) {}

  private status(reason?: string): ObservationStatus {
    return { ready: !reason && !this.failure, failed: !!this.failure, reason: this.failure ?? reason,
      actor: this.actor, through: this.through, gaps: this.gaps, closed: false };
  }

  private append(line: string) {
    if (line.length > 65536) throw new JournalError("oversize_record");
    const fact = record.parse(JSON.parse(line));
    if (!requiredData[fact.kind].safeParse(fact.data).success) throw new JournalError("invalid_actor_change");
    if (fact.actor !== this.actor || fact.run !== this.run) throw new JournalError("foreign_record");
    const prev = this.last;
    if (prev && fact.seq === prev.seq && JSON.stringify(prev) === JSON.stringify(fact)) return;
    const next = (prev?.seq ?? 0) + 1;
    if (fact.seq < next || (prev && fact.tick < prev.tick)) throw new JournalError("contradictory_sequence");
    if (fact.kind === "gap") {
      if (fact.data.from !== next || fact.data.to !== fact.seq || fact.data.critical !== 0)
        throw new JournalError("critical_or_invalid_gap");
    } else if (fact.seq !== next) throw new JournalError("missing_sequence");
    this.last = fact;
    this.pending.push(fact);
    if (this.pending.length > 16384) throw new JournalError("unmatched_journal_overflow");
  }

  private async ingest(dir: string, commit: Commit) {
    if (this.segment > commit.segment || commit.segment - this.segment > 4)
      throw new JournalError("invalid_segment");
    for (; this.segment <= commit.segment; this.segment++) {
      const current = this.segment === commit.segment;
      const bytes = await readPrefix(join(dir, "facts-" + this.segment + ".jsonl"), this.offset,
        current ? commit.bytes : undefined);
      if (bytes.length && bytes.at(-1) !== 10) throw new JournalError("unfinished_committed_record");
      for (const line of bytes.toString("utf8").split("\n").slice(0, -1)) this.append(line);
      if (current) {
        this.offset += bytes.length;
        break;
      }
      this.offset = 0;
    }
    if ((this.last?.seq ?? 0) !== commit.through) throw new JournalError("inconsistent_marker");
  }

  private async commit(dir: string) {
    const raw = await readPrefix(join(dir, "facts.json"), 0);
    const commit = marker.parse(JSON.parse(raw.toString("utf8")));
    if (commit.run !== this.run || commit.actor !== this.actor) throw new JournalError("foreign_journal");
    return commit;
  }

  async read(dir: string, s?: Snapshot): Promise<{ status: ObservationStatus; facts: ActorFact[] }> {
    const wait = (reason: string, through?: number) => {
      if (through !== undefined) {
        if (this.waiting?.through !== through) this.waiting = { through, since: this.now() };
        else if (this.now() - this.waiting.since > (this.last ? 5000 : 10000)) this.failure = "journal_stalled";
      }
      return { status: this.status(reason), facts: [] };
    };
    if (this.failure) return wait(this.failure);
    try {
      const basis = s && watermark.parse(s.facts);
      if (basis?.criticalLost || basis?.failed) throw new JournalError("critical_actor_evidence_lost");
      if (s && basis) {
        this.actor ??= basis.actor;
        this.run ??= s.run;
        if (basis.actor !== this.actor || s.run !== this.run) throw new JournalError("foreign_actor");
        if (basis.through < this.through) return wait("older_snapshot");
      }
      let commit;
      try {
        commit = await this.commit(dir);
      } catch (error) {
        if ((error as NodeJS.ErrnoException).code === "ENOENT" && !this.last) return wait("awaiting_journal", -1);
        throw error;
      }
      if (!basis && !commit.closed) return wait("awaiting_close");
      const target = basis?.through ?? commit.through;
      // The state mailbox and the actor's 100 ms writer are independent.
      // Give a lagging writer one flush interval before asking for a new pose.
      if (commit.through < target && !commit.closed) {
        await delay(105);
        commit = await this.commit(dir);
      }
      if (commit.through < target) {
        if (commit.closed) throw new JournalError("incomplete_closure");
        return wait("awaiting_commit", commit.through);
      }
      await this.ingest(dir, commit);
      this.waiting = undefined;
      if (this.pending.some(f => f.seq > target && f.critical)) return wait("newer_critical_evidence");
      const count = this.pending.findIndex(f => f.seq > target);
      const facts = this.pending.slice(0, count < 0 ? this.pending.length : count);
      const head = facts.at(-1);
      if ((head?.seq ?? this.through) !== target) return wait("awaiting_snapshot");
      this.pending.splice(0, facts.length);
      const { tick, life, dimension, visit = 0, x, y, z } = s ?? commit;
      if (head && head.kind !== "gap" && (head.tick > tick || head.life !== life
          || head.dimension !== dimension || head.visit !== visit)) throw new JournalError("inconsistent_scope");
      for (const f of facts) {
        if (f.kind === "gap") this.gaps += f.seq - Number(f.data.from) + 1;
        this.through = f.seq;
      }
      if (basis && basis.lost !== this.gaps) throw new JournalError("unaccounted_losses");
      return { facts, status: { ...this.status(), tick, life, dimension, visit, x, y, z, closed: commit.closed && target === commit.through } };
    } catch (error) {
      if (error instanceof JournalError && error.message === "marker_replaced") return wait(error.message, this.through);
      this.failure = error instanceof JournalError ? error.message : "invalid_or_incomplete_actor_evidence";
      return wait(this.failure);
    }
  }
}
