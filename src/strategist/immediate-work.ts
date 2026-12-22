import { randomUUID } from "node:crypto";
import { rename, unlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { z } from "zod";
import type { SystemOneDecider, SystemOneInputState } from "./system-one.ts";

const offer = z.strictObject({
  id: z.string().regex(/^[a-zA-Z0-9_-]{1,96}$/).refine(v => v !== "wait"),
  kind: z.enum(["mine_stone","gather_wood","collect_drops","gather_food","explore"]), target: z.string().regex(/^[a-zA-Z0-9_:-]{1,48}$/), count: z.int().min(0).max(64),
  pos: z.tuple([z.int(),z.int(),z.int()]), maxTicks: z.int().positive().max(600),
  reason: z.string().min(1).max(96).regex(/^[a-zA-Z0-9 ,.'()-]+$/),
});
const options = z.array(offer).min(1).max(8);
type Option = z.infer<typeof offer>;
interface Snapshot extends SystemOneInputState {
  run: string;
  visit?: number;
  fastOptions?: unknown;
}
type RecordEvent = (type: string, fields: Record<string, unknown>) => Promise<void>;
type Context = { run: string; life: number; visit: number; dimension: string; basisTick: number };

export function describeOption({kind,target,pos,maxTicks,reason}: Option) {
  const action = kind === "gather_food" ? "Harvest ripe berries to replenish food"
    : kind === "mine_stone" ? "Mine stone to obtain needed cobblestone with the equipped pickaxe"
    : kind === "gather_wood" ? "Gather a needed log from a tree"
    : kind === "collect_drops" ? "Pick up the visible " + target.replaceAll("_"," ")
    : target === "dry_flank" ? "Take the short dry bypass without spending supplies"
    : target === "footing" ? "Stay in place and check a possible exit"
    : "If supplies are covered, inspect a fresh viewpoint";
  return `${action}. ${reason}. Site ${pos.join(", ")}. Limit ${Math.ceil(maxTicks/20)}s.`;
}

// The actor offers the operations. This object cannot invent a task, spend
// from the macro queue, overwrite its mailbox or extend an expired offer.
export class ImmediateWork {
  private latest?: { st: Snapshot; options: Option[] };
  private pending?: Promise<void>;
  private cancel?: AbortController;
  private reviewed = new Set<string>();
  private readonly offeredAt = new Map<string, number>();
  private scope = "";
  private lastTick = -Infinity;
  private retryAfter = 0;
  private sequence = 0;

  constructor(private readonly system: SystemOneDecider, private readonly dir: string,
              private readonly signal: AbortSignal, private readonly event: RecordEvent) {}

  busy() { return !!this.pending; }

  stop() {
    this.latest = undefined;
    this.cancel?.abort();
  }

  async drain() {
    this.stop();
    await this.pending;
  }

  observe(st: Snapshot, allowed: boolean, beforeFirstPlan = false) {
    if (!allowed || this.signal.aborted || !this.system.chooseWork || !this.system.enabled ||
        !st.visit || !st.fastOptions || st.queuedTasks.length ||
        st.activeTask && !(st.activeTask.source === "local" && st.activeTask.kind === "explore")) {
      this.stop();
      return;
    }
    const result = options.safeParse(st.fastOptions);
    if (!result.success || new Set(result.data.map(x => x.id)).size !== result.data.length) {
      this.stop();
      return;
    }
    // A free-form objective is private to the strategist. Never infer
    // permission to walk, gather or interrupt work from the goal label.
    if (beforeFirstPlan && (st.activeTask || result.data.some(o =>
        o.kind !== "explore" || o.target !== "footing" || o.maxTicks > 24 || o.count !== 1))) {
      this.stop();
      return;
    }
    const scope = JSON.stringify([st.run, st.life, st.visit, st.dimension]);
    if (this.scope !== scope) {
      this.stop();
      this.scope = scope;
      this.reviewed.clear();
      this.offeredAt.clear();
      this.lastTick = -Infinity;
    }
    this.latest = {st,options:result.data};
    if (this.pending || st.tick - this.lastTick < 10 || performance.now() < this.retryAfter) return;
    // Atomic delivery does not imply consumption. A slow reply can pass
    // the host's age check and expire between the two mailbox polls.
    // Java retires every accepted ID. Only a still-offered ID is retryable.
    for (const [id, basis] of this.offeredAt)
      if (st.tick - basis > 35) this.offeredAt.delete(id);
    const remaining = result.data.filter(c => !this.reviewed.has(c.id) && !this.offeredAt.has(c.id));
    // The actor only offers items that address a concrete shortfall.
    // Present another look only when there is no such gain to choose.
    const gains = remaining.filter(c => c.kind !== "explore");
    const fresh = gains.length ? gains : remaining;
    if (!fresh.length) return;
    this.cancel = new AbortController();
    this.lastTick = st.tick;

    const context: Context = { run: st.run, life: st.life, visit: st.visit, dimension: st.dimension, basisTick: st.tick };
    const signal = AbortSignal.any([this.cancel.signal, this.signal, AbortSignal.timeout(1050)]);
    this.pending = this.request(st, fresh, context, signal).catch(async () => {
      this.retryAfter = performance.now() + 2500;
      await this.event("system1_work_error", { tick: st.tick });
    }).finally(() => { this.pending = undefined; this.cancel = undefined; });
  }

  private same(c: Context, selected: Option) {
    const current = this.latest;
    if (!current) return false;
    const {st,options} = current;
    return c.run === st.run && c.life === st.life && c.visit === st.visit && c.dimension === st.dimension
      && c.basisTick <= st.tick && st.tick <= c.basisTick + 35
      && options.some(v => v.id === selected.id && v.kind === selected.kind && v.target === selected.target
        && v.count === selected.count && v.pos.every((n,i) => n === selected.pos[i]));
  }

  private remember(offered: Option[]) {
    for (const o of offered) this.reviewed.add(o.id);
    while (this.reviewed.size > 64) this.reviewed.delete(this.reviewed.values().next().value!);
  }

  private async request(st: Snapshot, offered: Option[], context: Context, signal: AbortSignal) {
    const request = ++this.sequence;
    const choices = offered.map(o => ({id:o.id,description:describeOption(o)}));
    const details = { request, basisTick: st.tick, life: st.life, visit: st.visit,
      candidates: offered.map(o => ({id:o.id,kind:o.kind,target:o.target})) };
    const result = await this.system.chooseWork!(st, choices, signal);

    const selected = offered.find(o => o.id === result?.id);
    const record = (status:string) => this.event("system1_work", { ...details, status,
      choice: selected?.id, latencyMs:result?.latencyMs, confidence:result?.confidence });
    if (signal.aborted) {
      if (signal.reason?.name === "TimeoutError") this.retryAfter = performance.now() + 3000;
      return record("expired");
    }
    if (result && (result.id === "wait" || !Number.isFinite(result.confidence) || result.confidence < .5)) {
      this.remember(offered);
      return record("abstained");
    }
    if (!selected) {
      this.retryAfter = performance.now() + 3000;
      return record("unavailable");
    }
    if (!this.same(context, selected)) return record("stale");
    const tmp = join(this.dir, ".fast-" + randomUUID());
    try {
      await writeFile(tmp, JSON.stringify({v:1,...context,id:selected.id}) + "\n", {mode:0o600,flag:"wx"});
      if (signal.aborted || !this.same(context, selected)) return record("stale");
      await rename(tmp, join(this.dir,"fast-work.json"));
      this.offeredAt.set(selected.id, context.basisTick);
      return record("offered");
    } finally {
      await unlink(tmp).catch(() => {});
    }
  }
}
