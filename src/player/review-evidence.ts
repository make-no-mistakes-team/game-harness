import { z } from "zod";

// Project only reviewable fields. In particular do not carry the incoming
// prompt, provider body, environment or arbitrary maps into the HTML.
const label = z.string().transform(value => {
  if (/(?:https?:|file:|\/(?:home|Users|root|tmp)\/|[a-z]:\\|@|bearer\s|password|credential|sk-|api[_ -]?key|token[=:]|[A-Za-z0-9+/_-]{64})/i.test(value))
    return "[private]";
  return value.trim();
});
const point = z.object({ x:z.number(), y:z.number(), z:z.number() });
const natural = z.int().nonnegative();
const clock = z.number().nonnegative().max(Number.MAX_SAFE_INTEGER);
const tickSchema = point.extend({
  ms:clock, tick:natural, life:natural, visit:natural, dimension:label, revision:natural,
  yaw:z.number(), pitch:z.number(), method:label, goal:label, reason:label, effect:label, hold:label,
  health:z.number().optional(), food:z.number().optional(),
  choices:z.array(z.object({id:label, score:z.number(), reason:label})),
  rejected:z.array(label),
  target:point.nullish(),
  inputs:z.object({
    forward:z.number(), right:z.number(), jump:z.boolean(), sprint:z.boolean(),
    sneak:z.boolean(), action:label, result:label,
  }).nullish(),
  seen:z.array(z.object({x:z.int(), y:z.int(), z:z.int(), id:label})).optional(),
});
export const recordSchema = z.union([z.object({end:z.literal(true), ms:clock}), tickSchema]);
export type Tick = z.infer<typeof tickSchema>;
type RecordLine = z.infer<typeof recordSchema>;
export interface Interval {
  start:number;
  end:number;
  index:number;
  kind:"unconfirmed" | "hold" | "unknown" | "effect";
}
export interface Region {
  start:number;
  end:number;
  index:number;
  path:number;
  net:number;
}
export function distribution(intervals: Interval[], minMs=0) {
  const values = intervals.map(i => i.end-i.start).filter(ms => ms >= minMs).sort((a,b)=>a-b);
  const totalMs = values.reduce((a,b)=>a+b,0);
  return {
    count:values.length,
    totalMs,
    meanMs:values.length ? totalMs / values.length : null,
    p95Ms:values[Math.ceil(.95 * values.length)-1] ?? null,
    maxMs:values.at(-1) ?? null,
    overLimit:values.filter(ms => ms > 10_000).length,
  };
}

// A hold describes the following tick. An observed effect belongs to the
// preceding one. A new task, spent input or fresh aim cannot end a gap.
export class Evidence {
  readonly spans: Interval[] = [];
  readonly pockets:Region[] = [];
  private anchor?:Tick;
  private region?:Region;
  private prior?: Tick;
  private closed = false;
  private count = 0;
  private elapsed = 0;

  private account(end:number, kind:Interval["kind"]) {
    if (end < this.elapsed) throw new Error("Trace clock reversed");
    if (end === this.elapsed) return;
    const tail = this.spans.at(-1);
    if (tail && tail.kind === kind) tail.end = end;
    else this.spans.push({ start:this.elapsed, end, kind, index:Math.max(0,this.count-1) });
    this.elapsed = end;
  }

  add(line:RecordLine) {
    if (this.closed) throw new Error("Unexpected data after closure");
    const a = this.prior;
    if ("end" in line) {
      this.closed = true;
      this.account(line.ms, a && line.ms - this.elapsed <= 250 ? a.hold ? "hold" : "unconfirmed" : "unknown");
      return;
    }
    if (a && line.tick <= a.tick) throw new Error("Trace ticks out of order");
    const gap = !a || line.tick !== a.tick + 1 || line.ms-a.ms > 250 ||
      line.life !== a.life || line.visit !== a.visit || line.dimension !== a.dimension;
    // Independent of the actor's stated effects, highlight repeated
    // motion in a small area. This can be legitimate work or combat.
    const distance = (t:Tick)=>Math.hypot(line.x-t.x,line.y-t.y,line.z-t.z);
    if (gap || !this.anchor || !this.region || distance(this.anchor)>5) {
      this.region = {start:line.ms,end:line.ms,index:this.count,path:0,net:0};
      this.anchor = line;
    } else {
      const r=this.region;
      r.path+=distance(a);
      r.net=distance(this.anchor);
      r.end=line.ms;
      if (r.end-r.start>10_000 && r.path>=10 && this.pockets.at(-1)!==r)
        this.pockets.push(r);
    }
    this.account(line.ms, gap ? "unknown" : line.effect ? "effect" : a.hold ? "hold" : "unconfirmed");
    this.prior = line;
    this.count++;
  }

  report() {
    if (!this.count) throw new Error("Missing decision trace");
    const gaps = this.spans.filter(i=>i.kind === "unconfirmed");
    const stalls = distribution(gaps);
    const halfSecond = distribution(gaps,500);
    const oneSecond = distribution(gaps,1000);
    const holds = distribution(this.spans.filter(i=>i.kind === "hold"));
    const unknown = distribution(this.spans.filter(i=>i.kind === "unknown"));
    const sustained:Interval[] = [];
    // An unsupported series of alternating holds and ordinary pauses
    // should stay obvious even when each individual segment looks short.
    for (const i of this.spans) {
      if (i.kind !== "unconfirmed" && i.kind !== "hold") continue;
      const prev = sustained.at(-1);
      if (prev && prev.end === i.start) prev.end = i.end;
      else sustained.push({...i});
    }
    const noEffect = distribution(sustained);
    return {
      ticks:this.count, elapsedMs:this.elapsed, closed:this.closed, pocketChecks:this.pockets.length,
      stalls, halfSecond, oneSecond, holds, unknown, noEffect,
      fraction:this.elapsed ? stalls.totalMs/this.elapsed : null,
      blocked:stalls.overLimit > 0 || (stalls.meanMs ?? 0) > 3000,
      incomplete:!this.closed || !!unknown.count || !this.elapsed,
      dilution:[halfSecond,oneSecond].some(d=>(d.meanMs ?? 0)>3000),
      requiresHumanReview:true,
    };
  }
}
export type Summary = ReturnType<Evidence["report"]>;
