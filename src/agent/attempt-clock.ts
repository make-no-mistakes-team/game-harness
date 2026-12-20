import { osMonotonicNs } from "./paths.ts";

type LiveSample = {
  tick: number;
  life?: number;
  dimension?: string;
  health: number;
  frame_blocks?: number;
  ignited?: boolean;
};

// Round up so an observation just beyond a whole-ms cutoff is never backdated.
const ms = (ns: bigint) => Number((ns + 999_999n) / 1_000_000n);

/** Time live host observations, independently of the actor's ticks and wall clock.
 * A witnessed dimension change alone does not establish construction or a win. */
export class AttemptClock {
  readonly startedNs: bigint;
  private readyNs?: bigint;
  private stoppedNs?: bigint;
  private shutdownNs?: bigint;
  private overworld?: { tick: number; life: number };
  private firstNetherTransfer: {
    tick: number; priorTick: number; life: number; readyElapsedMs: number;
    frame_blocks: number | null; ignited: boolean | null;
  } | null = null;

  constructor(private readonly now = osMonotonicNs) {
    this.startedNs = now();
  }

  stamp(now = this.now()) {
    return {
      monotonicNs: now.toString(),
      elapsedMs: ms(now - this.startedNs),
      readyElapsedMs: this.readyNs === undefined ? null : ms(now - this.readyNs),
    };
  }

  ready() {
    this.readyNs ??= this.now();
    return this.stamp(this.readyNs);
  }

  acceptOperatorStop() { this.stoppedNs ??= this.now(); }
  get operatorStop() { return this.stoppedNs === undefined ? null : this.stamp(this.stoppedNs); }
  beginShutdown() { this.shutdownNs ??= this.now(); }

  /** Supply only current-playing, receipt-reconciled samples. A gap breaks the pair. */
  observe(sample: LiveSample | null) {
    if (this.readyNs === undefined || this.stoppedNs !== undefined ||
        this.shutdownNs !== undefined || this.firstNetherTransfer) return;
    const prior = this.overworld;
    this.overworld = undefined;
    if (!sample || !(sample.health > 0)) return;
    const { tick, life = 1, dimension, frame_blocks, ignited } = sample;
    if (dimension === "minecraft:overworld") this.overworld = { tick, life };
    if (dimension !== "minecraft:the_nether" || !prior || life !== prior.life || tick <= prior.tick) return;
    const now = this.now();
    this.firstNetherTransfer = {
      tick, priorTick: prior.tick, life, readyElapsedMs: ms(now - this.readyNs),
      frame_blocks: frame_blocks !== undefined && Number.isSafeInteger(frame_blocks) ? frame_blocks : null,
      ignited: typeof ignited === "boolean" ? ignited : null,
    };
    return { ...this.stamp(now), ...this.firstNetherTransfer };
  }

  summary() {
    const now = this.now();
    return {
      startupMs: this.readyNs === undefined ? null : ms(this.readyNs - this.startedNs),
      firstNetherTransfer: this.firstNetherTransfer,
      operatorStopReadyElapsedMs: this.operatorStop?.readyElapsedMs ?? null,
      shutdownReadyElapsedMs: this.shutdownNs === undefined ? null : this.stamp(this.shutdownNs).readyElapsedMs,
      shutdownMs: this.shutdownNs === undefined ? null : ms(now - this.shutdownNs),
    };
  }
}
