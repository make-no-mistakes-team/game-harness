import { appendFile } from "node:fs/promises";
import { join } from "node:path";
import type { PlanNode, PlanRevision } from "../shared/plan.ts";
import { displayThought } from "./thought-text.ts";

type Work = { id: string; source: string };
export interface OrderDisposition { id: string; status: string; workId: string; reason: string }
interface Snapshot {
  life: number;
  tick: number;
  dimension: string;
  visit?: number;
  appliedPlan?: { planId: string; accepted?: boolean; reason?: string; dispositions?: OrderDisposition[] };
  modelOrders?: OrderDisposition[];
  fieldWork?: { id?: string; when?: string }[];
  fieldDepartureTick?: number;
  activeTask?: Work | null;
  queuedTasks: Work[];
  recentReceipts: { id: string; outcome: string }[];
}
interface Description { path: string[]; label: string }
interface Entry extends Description { id: string; status: PlanNode["status"] }

function clean(label: string) {
  return displayThought(label).replace(/\p{Cc}/gu, " ").trim().slice(0, 100) || "Task";
}

// The actor marks a departure even if the whole trip fits between two
// snapshots. A nearby detour during travel does not change this tick.
export function switchedField(basisTick: number, current: Pick<Snapshot, "tick" | "fieldDepartureTick">) {
  const tick = current.fieldDepartureTick;
  return tick !== undefined && Number.isSafeInteger(tick) && tick > basisTick && tick <= current.tick;
}

// A decision made on an idle sample must not cancel a new expedition whose
// acknowledgement arrived in flight. Finishing an earlier task in the *same*
// queue is expected: the actor already skips a completed prefix in that case.
export function unseenWork(basis: Snapshot, current: Snapshot, appendOnly = false) {
  if (basis.life !== current.life || basis.dimension !== current.dimension || basis.visit !== current.visit) return true;
  if (switchedField(basis.tick, current)) return true;
  if (current.modelOrders?.some(order => !basis.modelOrders?.some(t => t.id === order.id))) return true;
  // Only a nearby detour can resume the same route.
  const known = (w: Work) => w.id === basis.activeTask?.id || basis.queuedTasks.some(t => t.id === w.id)
    || (appendOnly && w.source === "field" && basis.fieldWork?.some(t => t.id === w.id && t.when === "nearby"));
  const unseen = (w: Work) => (w.source === "model" || w.source === "field") && !known(w);
  return Boolean(current.activeTask && unseen(current.activeTask)) || current.queuedTasks.some(unseen);
}

// A retained order follows a physical job while running. Only its own receipt
// can settle it: collecting four ingots may meet one quota and miss another.
function orderStatus(s: Snapshot, id: string): Entry["status"] | undefined {
  const live = s.modelOrders?.find(t => t.id === id);
  const decision = s.appliedPlan?.dispositions?.find(t => t.id === id);
  if (decision?.status === "superseded") return "cancelled";
  if (decision?.status === "satisfied") return "completed";
  if (decision?.status === "blocked") return "blocked";
  if (live || !s.modelOrders) {
    const workId = live?.workId ?? decision?.workId ?? id;
    if (s.activeTask?.id === workId) return "active";
    if (s.queuedTasks.some(t => t.id === workId)) return "planned";
  }
  for (let i = s.recentReceipts.length - 1; i >= 0; i--) {
    const receipt = s.recentReceipts[i]!;
    if (receipt.id !== id || receipt.outcome === "interrupted") continue;
    return receipt.outcome === "completed" ? "completed" : receipt.outcome === "replaced" ? "cancelled" : "blocked";
  }
  return undefined;
}

function tree(entries: Entry[], life: number): PlanNode[] {
  const nodes: PlanNode[] = [];
  const children = new Map<string, PlanNode[]>();
  const stages = new Map<string, PlanNode>();
  function insert(node: PlanNode) {
    nodes.push(node);
    if (node.parentId) children.get(node.parentId)!.push(node);
    if (node.kind === "stage") children.set(node.id, []);
  }
  for (const entry of entries) {
    let parentId: string | null = null;
    for (const label of entry.path) {
      const key: string = `${parentId}/${label}`;
      let stage = stages.get(key);
      if (!stage) {
        // Stable across revisions, including when unrelated branches disappear.
        stage = { id: `stage-${life}-${Bun.hash.wyhash(key)}`, parentId, label, kind: "stage", status: "planned" };
        insert(stage);
        stages.set(key, stage);
      }
      parentId = stage.id;
    }
    insert({ id: entry.id, parentId, label: entry.label, kind: "step", status: entry.status });
  }
  for (let i = nodes.length - 1; i >= 0; i--) {
    const n = nodes[i]!;
    if (n.kind !== "stage") continue;
    const group = children.get(n.id)!;
    n.status = group.some(c => c.status === "active") ? "active" : group.some(c => c.status === "planned") ? "planned"
      : group.every(c => c.status === "completed") ? "completed" : group.some(c => c.status === "blocked") ? "blocked" : "cancelled";
  }
  return nodes;
}

/** Only record orders the actor actually accepted. The last few finished
 * branches remain on screen; older ones remain accessible in the replay. */
export class PlanTimeline {
  private entries: Entry[] = [];
  private pending = new Map<string, readonly Description[]>();
  private life = 0;
  private dimension = "";
  private visit?: number;
  private tick = -1;
  private seq = 0;
  private lastMs = 0;
  private writes = Promise.resolve();
  private failed = false;

  constructor(private readonly dir: string, private readonly startMs: number, private readonly elapsedMs?: () => number) {}

  published(planId: string, tasks: readonly Description[]) {
    if (this.pending.size >= 4) this.pending.delete(this.pending.keys().next().value!);
    this.pending.set(planId, tasks);
  }

  observe(s: Snapshot, now = Date.now()): PlanRevision | undefined {
    if (s.tick < this.tick || s.life < this.life
        || (s.life === this.life && s.visit !== undefined && this.visit !== undefined && s.visit < this.visit)) return;
    this.tick = s.tick;
    let changed = false;
    if (this.life !== s.life || this.dimension !== s.dimension || this.visit !== s.visit) {
      if (this.life !== s.life) {
        changed = this.entries.length > 0;
        this.entries = [];
      }
      this.life = s.life;
      this.dimension = s.dimension;
      this.visit = s.visit;
    }
    const planId = s.appliedPlan?.planId;
    const batch = planId && this.pending.get(planId);
    this.entries = this.entries.filter(entry => {
      if (entry.status !== "active" && entry.status !== "planned") return true;
      const observed = orderStatus(s, entry.id);
      // Only legacy snapshots inferred cancellation from absence. A gap in
      // the bounded receipt window has no known terminal outcome.
      if (!observed && s.modelOrders) { changed = true; return false; }
      const status = observed ?? "cancelled";
      if (entry.status !== status) { entry.status = status; changed = true; }
      return true;
    });
    if (batch && planId) {
      this.pending.delete(planId);
      if (s.appliedPlan?.accepted !== false) batch.forEach((task, i) => {
        const id = `${planId}-${i + 1}`;
        const status = orderStatus(s, id);
        if (!status) return;
        this.entries.push({ id, status, label: clean(task.label), path: task.path.map(clean) });
        changed = true;
      });
    }
    if (!changed) return;
    while (this.entries.length > 18) {
      const done = this.entries.findIndex(e => e.status !== "planned" && e.status !== "active");
      this.entries.splice(Math.max(done, 0), 1);
    }
    this.lastMs = Math.max(this.lastMs, this.elapsedMs?.() ?? now - this.startMs);
    const revision = { seq: ++this.seq, life: s.life, atMs: this.lastMs, nodes: tree(this.entries, s.life) };
    const line = JSON.stringify(revision) + "\n";
    this.writes = this.writes.then(() => appendFile(join(this.dir, "plan-events.jsonl"), line, { mode: 0o600 }))
      .catch(() => { this.failed = true; });
    return revision;
  }

  async drain() { await this.writes; return !this.failed; }
}
