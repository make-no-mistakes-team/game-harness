import type { Context, Message } from "@oh-my-pi/pi-ai";
import type { SelectedAccountInferenceSession } from "../auth/session.ts";
import { compactConversation, rebaseCompaction, supportsNativeCompaction,
  type CompactionResult } from "../auth/compaction.ts";
import type { InferenceUsage } from "../auth/usage.ts";

export interface MaintenanceHooks {
  signal: AbortSignal;
  record(event: string, fields: Record<string, unknown>): Promise<void>;
  observe(usage: InferenceUsage, dispatched: boolean): void;
  unavailable(kind:"quota"|"authorization"): void;
}
type Background = {
  span: number;
  sequence: number;
  cancel: AbortController;
  ready?: CompactionResult;
};

export const nativeCompactor = {
  supports: supportsNativeCompaction,
  compact: compactConversation,
  rebase: rebaseCompaction,
};

// Exactly one optional speculative lane. It cannot issue work, block a new
// decision or mutate its input. Consume the prefix only between complete
// pairs, once, and only if the adapter verifies the whole unchanged branch.
export class ContextMaintenance {
  private current?: Background;
  private running?: Promise<void>;
  private sequence = 0;
  private suspended = false;
  private applied = 0;
  private charged = 0;
  private missed = 0;
  private readonly available: boolean;

  constructor(private session: SelectedAccountInferenceSession, private hooks: MaintenanceHooks,
              private adapter = nativeCompactor) {
    this.available = adapter.supports(session);
  }

  status() {
    return { supported: this.available, attempts: this.sequence, dispatched: this.charged,
      applied: this.applied, missed: this.missed, suspended: this.suspended };
  }

  consider(span: number, snapshot: Context, estimate: number, limit: number, recentGrowth: number) {
    if (!this.available || this.suspended || this.hooks.signal.aborted || this.running ||
        this.current || snapshot.messages.at(-1)?.role !== "toolResult") return;
    // Leave time for three complete decisions. An unexpectedly large
    // exchange can still jump the band, in which case local rollover wins.
    const lead = Math.min(limit / 2, 32_000, Math.max(8192, Math.floor(limit / 8), recentGrowth * 3 + 4096));
    if (estimate < limit - lead || estimate >= limit || limit < 16_000) return;
    const job: Background = { span, sequence: ++this.sequence, cancel: new AbortController() };
    this.current = job;
    const start = performance.now();
    const signal = AbortSignal.any([this.hooks.signal, this.session.signal, job.cancel.signal, AbortSignal.timeout(45_000)]);
    this.running = (async () => {
      await this.hooks.record("compaction_started", {
        sequence: job.sequence, span, estimate, limit, lead, messages: snapshot.messages.length,
      });
      if (signal.aborted) return;
      const result = await this.adapter.compact(this.session, snapshot, { signal, hideThinkingSummary: true });
      if (result.dispatched) this.charged++;
      this.hooks.observe(result.usage, result.dispatched);
      if (result.accessFailure) this.hooks.unavailable(result.accessFailure);
      const current = this.current === job && !signal.aborted;
      if (current && !result.refusal) job.ready = result;
      // Do not repeatedly submit unsupported background work. The foreground
      // still has its own verified grant and decides connectivity separately.
      if (current && result.refusal && result.refusal !== "aborted") this.suspended = true;
      await this.hooks.record("compaction_finished", {
        sequence: job.sequence, span, latencyMs: Math.round(performance.now()-start),
        status: result.refusal ?? (current ? "ready" : "obsolete"),
        dispatched: result.dispatched, httpStatus: result.httpStatus, usage: result.usage,
      });
    })().catch(async () => {
      if (this.current === job) this.suspended = true;
      await this.hooks.record("compaction_unavailable", { sequence: job.sequence, span });
    }).finally(() => { this.running = undefined; });
  }

  take(span: number, live: Context): Message[] | undefined {
    const job = this.current;
    if (!job?.ready || job.span !== span || this.hooks.signal.aborted) return;
    this.current = undefined;
    try {
      return this.adapter.rebase(this.session, job.ready, live);
    } catch { return; }
  }

  committed(span: number, remote: boolean) {
    if (remote) this.applied++;
    else this.missed++;
    void this.hooks.record("compaction_applied", { span, method: remote ? "native" : "local" });
    this.invalidate();
  }

  invalidate() {
    const job = this.current;
    this.current = undefined;
    job?.cancel.abort();
  }

  async drain() {
    this.invalidate();
    await this.running;
  }
}
