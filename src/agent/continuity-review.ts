import { createReadStream } from "node:fs";
import { createInterface } from "node:readline";
import { join } from "node:path";

type Event = Record<string, unknown> & { monoNs: string };
type Gap = { start: bigint; end: bigint; tick: number; lastTick: number; unsampled: bigint };
const ms = (ns: bigint) => Number(ns) / 1e6;

// Input edges, camera gestures, plan acceptance and new job IDs are not
// evidence of useful play. Keep defense and repeated movement under review
// separately, even when the native inactivity timer reports zero.
export class ContinuityReview {
  private state = "";
  private start?: bigint;
  private now = 0n;
  private sealed = false;
  private lastTick = 0;
  private open?: Gap;
  private gaps: Gap[] = [];
  private events: Event[] = [];
  private pending = new Map<number, bigint>();
  private calls: { id: number; start: bigint; end: bigint }[] = [];
  private region?: {tick: number; endTick: number; ms: number; safety: boolean};
  private regions: NonNullable<ContinuityReview["region"]>[] = [];

  native(line: string) {
    const [tag, stamp, index, state] = line.split("\t");
    if (tag === "v1" || !tag) return;
    if (!stamp || !index || !["state","pulse","input","end"].includes(tag)) throw Error("Invalid actor record");
    if (tag === "input") return;
    const at = BigInt(stamp);
    const tick = Number(index);
    if (at < this.now || !Number.isSafeInteger(tick) || this.sealed) throw Error("Invalid actor clock");
    this.start ??= at;
    if (this.open) {
      this.open.end = at;
      this.open.lastTick = tick;
      if (this.state === "unsampled") this.open.unsampled += at - this.now;
    }
    this.now = at;
    this.lastTick = tick;
    if (tag === "pulse") return;
    if (tag === "end") this.sealed = true;
    this.state = state ?? "";
    if (!this.sealed && ["idle","input_unverified","aim_unverified","blocked","unsampled"].includes(this.state)) {
      this.open ??= {start:at, end:at, tick, lastTick:tick, unsampled:0n};
    } else if (this.open) {
      this.gaps.push(this.open);
      this.open = undefined;
    }
  }

  event(row: Record<string, unknown>) {
    if (typeof row.monoNs !== "string") return;
    const time = BigInt(row.monoNs);
    if (row.event === "decision_started") this.pending.set(Number(row.request), time);
    if (row.event === "decision_returned") {
      const id = Number(row.request), start = this.pending.get(id);
      if (start !== undefined) this.calls.push({ id, start, end:time });
      this.pending.delete(id);
    }
    if (row.t === "continuity") {
      const age = Number(row.sameRegionMs);
      if (age > 10_000) {
        this.region ??= {tick:Number(row.tick), endTick:Number(row.tick), ms:age, safety:false};
        this.region.endTick = Number(row.tick);
        this.region.ms = Math.max(age, this.region.ms);
        this.region.safety ||= !!row.safety;
      } else if (this.region) {
        this.regions.push(this.region);
        this.region = undefined;
      }
    }
    this.events.push(row as Event);
  }

  report() {
    const samples = [...this.gaps, ...(this.open ? [this.open] : [])];
    const calls = [...this.calls, ...Array.from(this.pending, ([id,start]) => ({id,start,end:this.now}))];
    const events = this.events.slice().sort((a,b) => Number(BigInt(a.monoNs) - BigInt(b.monoNs)));
    let cursor = 0, choice: Event | undefined;
    const episodes = samples.filter(gap => gap.end - gap.start >= 500_000_000n).map(gap => {
      const timeline: Record<string,unknown>[] = [];
      while (cursor < events.length && BigInt(events[cursor]!.monoNs) < gap.start) {
        const event = events[cursor++]!;
        if (event.t === "dispatch_options") choice = event;
      }
      const initialChoices = choice;
      while (cursor < events.length && BigInt(events[cursor]!.monoNs) <= gap.end) {
        const event = events[cursor++]!;
        const { monoNs, tick, t, dispatch, owner, event:kind, reason, request, standby, lastBranch,
          localEvaluation, safetyProgress, motionProgress, selectedBy, fastChoices, fieldPending, branchReady,
          onEnd, fieldWork, fastOptions } = event;
        if (t === "dispatch_options") choice = event;
        timeline.push({ atMs:ms(BigInt(monoNs)-gap.start), tick, kind:t ?? kind, dispatch, owner,
          reason, request, standby, lastBranch, localEvaluation, safetyProgress, motionProgress, selectedBy,
          fastChoices, fieldPending, branchReady, onEnd, fieldWork, fastOptions });
      }
      return { tick:gap.tick, lastTick:gap.lastTick, onsetMs:ms(gap.start-this.start!), durationMs:ms(gap.end-gap.start),
        overLimit:gap.end-gap.start > 10_000_000_000n, unsampledMs:ms(gap.unsampled), open:this.open === gap,
        overlaps:calls.filter(c => c.start < gap.end && c.end > gap.start).map(c => ({request:c.id,
          ms:ms((c.end < gap.end ? c.end : gap.end) - (c.start > gap.start ? c.start : gap.start))})),
        atStart:initialChoices && { tick:initialChoices.tick, onEnd:initialChoices.onEnd, fieldWork:initialChoices.fieldWork,
          fastOptions:initialChoices.fastOptions, lastBranch:initialChoices.lastBranch }, timeline };
    });
    const durations = episodes.map(e => e.durationMs).sort((a,b) => a-b);
    const total = durations.reduce((a,b)=>a+b,0);
    const regions = [...this.regions, ...(this.region ? [this.region] : [])];
    return { sealed:this.sealed, throughTick:this.lastTick, count:episodes.length, totalMs:total,
      meanMs:durations.length ? total/durations.length : null, maxMs:durations.at(-1) ?? null,
      p95Ms:durations[Math.ceil(.95*durations.length)-1] ?? null,
      blockers:episodes.filter(e=>e.overLimit).length, hasActorTrace:events.some(e=>e.t==="continuity"),
      regionsForReview:regions, episodes };
  }
}

export async function inspectContinuity(dir: string) {
  const review = new ContinuityReview();
  for (const file of ["native-pause-timeline.tsv", "behavior-trace.jsonl", "strategist/events.jsonl"]) {
    const input = createInterface({input:createReadStream(join(dir,file)), crlfDelay:Infinity});
    for await (const line of input) {
      if (file.endsWith(".tsv")) review.native(line);
      else if (line.includes('"monoNs"')) review.event(JSON.parse(line));
    }
  }
  return review.report();
}
if (import.meta.main) {
  const dir = process.argv[2];
  if (!dir) throw Error("Supply one private run directory.");
  const report = await inspectContinuity(dir);
  console.log(JSON.stringify(report));
  if (report.blockers) process.exitCode = 1;
  else if (!report.sealed || !report.hasActorTrace || report.regionsForReview.length) process.exitCode = 2;
}
