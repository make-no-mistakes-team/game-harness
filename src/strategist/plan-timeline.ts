import { appendFile } from "node:fs/promises";
import { join } from "node:path";
import type { PlanNode, PlanRevision } from "../shared/plan.ts";
import { displayThought } from "./thought-text.ts";

type Work = { id: string; source: string };
interface Snapshot {
  life: number;
  tick: number;
  dimension: string;
  appliedPlan?: { planId: string };
  activeTask?: Work | null;
  queuedTasks: Work[];
  recentReceipts: { id: string; outcome: string }[];
}
interface Description { path: string[]; label: string }
interface Entry extends Description { id: string; status: PlanNode["status"] }

function clean(label: string) {
  return displayThought(label).replace(/\p{Cc}/gu, " ").trim().slice(0, 100) || "Task";
}

// A decision made on an idle sample must not cancel a new expedition whose
// acknowledgement arrived in flight. Finishing an earlier task in the *same*
// queue is expected: the actor already skips a completed prefix in that case.
export function unseenWork(basis: Snapshot, current: Snapshot) {
  const known = (w: Work) => w.id === basis.activeTask?.id || basis.queuedTasks.some(t => t.id === w.id);
  return (current.activeTask?.source === "model" && !known(current.activeTask)) ||
    current.queuedTasks.some(t => t.source === "model" && !known(t));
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
  private tick = -1;
  private seq = 0;
  private lastMs = 0;
  private writes = Promise.resolve();
  private failed = false;

  constructor(private readonly dir: string, private readonly startMs: number) {}

  published(planId: string, tasks: readonly Description[]) {
    if (this.pending.size >= 4) this.pending.delete(this.pending.keys().next().value!);
    this.pending.set(planId, tasks);
  }

  observe(s: Snapshot, now = Date.now()): PlanRevision | undefined {
    if (s.tick < this.tick || s.life < this.life) return;
    this.tick = s.tick;
    let changed = false;
    if (this.life !== s.life || this.dimension !== s.dimension) {
      if (this.life !== s.life) {
        changed = this.entries.length > 0;
        this.entries = [];
      }
      this.life = s.life;
      this.dimension = s.dimension;
    }
    const planId = s.appliedPlan?.planId;
    const batch = planId && this.pending.get(planId);
    const liveStatus = (id: string): Entry["status"] | undefined => {
      if (s.activeTask?.id === id) return "active";
      if (s.queuedTasks.some(t => t.id === id)) return "planned";
      let receipt;
      for (let i = s.recentReceipts.length - 1; i >= 0; i--) {
        if (s.recentReceipts[i]!.id === id) { receipt = s.recentReceipts[i]!; break; }
      }
      return !receipt ? undefined : receipt.outcome === "completed" ? "completed" : receipt.outcome === "replaced" ? "cancelled" : "blocked";
    };
    for (const entry of this.entries) {
      if (entry.status !== "active" && entry.status !== "planned") continue;
      const status = liveStatus(entry.id) ?? "cancelled";
      if (entry.status !== status) { entry.status = status; changed = true; }
    }
    if (batch && planId) {
      this.pending.delete(planId);
      batch.forEach((task, i) => {
        const id = `${planId}-${i + 1}`;
        const status = liveStatus(id);
        if (!status) return; // merged, skipped or already satisfied; no execution receipt
        this.entries.push({ id, status, label: clean(task.label), path: task.path.map(clean) });
        changed = true;
      });
    }
    if (!changed) return;
    while (this.entries.length > 18) {
      const done = this.entries.findIndex(e => e.status !== "planned" && e.status !== "active");
      this.entries.splice(Math.max(done, 0), 1);
    }
    this.lastMs = Math.max(this.lastMs, now - this.startMs);
    const revision = { seq: ++this.seq, life: s.life, atMs: this.lastMs, nodes: tree(this.entries, s.life) };
    const line = JSON.stringify(revision) + "\n";
    this.writes = this.writes.then(() => appendFile(join(this.dir, "plan-events.jsonl"), line, { mode: 0o600 }))
      .catch(() => { this.failed = true; });
    return revision;
  }

  async drain() { await this.writes; return !this.failed; }
}
