import { expect, test } from "bun:test";
import type { Context, Tool } from "@oh-my-pi/pi-ai";
import type { SelectedAccountInferenceSession } from "../src/auth/session.ts";
import type { CompactionResult } from "../src/auth/compaction.ts";
import { Conversation, UsageTotals, type Exchange, type PreparedTurn } from "../src/strategist/conversation.ts";
import { ContextMaintenance, type nativeCompactor } from "../src/strategist/maintenance.ts";
import { parsePlan, planTool, wikiPlanTool } from "../src/strategist/outcomes.ts";
import { submission } from "./helpers/strategy-fixture.ts";

const player = { model:{ provider:"fixture" }, signal: new AbortController().signal } as SelectedAccountInferenceSession;
const tools: Tool[] = [{name:"submit_survival_plan", description:"decide", parameters:{}}];
const basis = (tick: number, life = 1) => ({
  at:{tick,life,visit:1,dimension:"minecraft:overworld"}, actorThrough: tick+5, hostThrough: tick+7, revision: tick,
});
function exchange(turn: PreparedTurn): Exchange {
  const call = { type: "toolCall" as const, id:"action-" + turn.at.tick, name:tools[0]!.name, arguments:{} };
  const message = {role:"assistant", content:[call], stopReason:"toolUse"} as Exchange["message"];
  return {turn,call,message};
}
function revision(memoryNotes = "keep the furnace") {
  const parsed = parsePlan(submission({memoryNotes, tasks:[{kind:"craft",target:"furnace",count:1}]}),false,false);
  if (typeof parsed === "string") throw new Error(parsed);
  return parsed;
}

test("only the opted-in schema and parser allow reference requests", () => {
  const args = submission({tasks:[{kind:"craft",target:"furnace",count:1}]});
  const lookup = {topic:"blaze",focus:"fighting"};
  expect(JSON.stringify(planTool.parameters)).not.toContain('"reference"');
  expect(JSON.stringify(wikiPlanTool.parameters)).toContain('"reference"');
  expect(typeof parsePlan({...args,reference:lookup},false,false)).toBe("string");
  expect(typeof parsePlan({...args,reference:{...lookup,topic:"blaze?x=3"}},false,false,true)).toBe("string");
  expect(parsePlan({...args,reference:lookup},false,false,true)).toMatchObject({reference:lookup});
});

test("refused, stale and invalid offers preserve the last accepted exchange until a visit change", () => {
  const c = new Conversation(player,"instructions");
  const a = exchange(c.prepare(basis(1),"first",tools));
  c.decided(a,"first",revision(),true,{accepted:true,job:"c1"});
  const b = exchange(c.prepare(basis(2),"inventory changed",tools));
  expect(b.turn.context.messages[1]).toBe(a.message);
  expect(b.turn.context.messages[2]).toMatchObject({role:"toolResult",toolCallId:a.call.id,toolName:a.call.name});
  c.decided(b,"second",revision("never commit this"),false,{accepted:false});
  const next = c.prepare(basis(3),"now",tools);
  expect(next.span).toBe(a.turn.span);
  expect(next.context.messages[1]).toBe(a.message);
  expect(next.context.messages).toHaveLength(4);
  expect(next.context.messages[3]?.content).toContain("refused");
  expect(JSON.stringify(next.context)).not.toContain("never commit this");
  c.recover("stale");
  c.recover("invalid");
  const retry = c.prepare(basis(4),"resampled",tools);
  expect(retry.context.messages[1]).toBe(a.message);
  expect(retry.context.messages).not.toContain(b.message);
  expect(retry.context.messages[3]?.content).toContain("invalid");
  c.inspected(exchange(retry),{unpaid:"one more rod"});
  const closed = c.prepare(basis(4,2),"respawned",tools);
  expect(closed.context.messages).toHaveLength(1);
  expect(JSON.stringify(closed.context)).not.toContain("one more rod");
  expect(JSON.stringify(closed.context)).toContain("keep the furnace");
  const checkpoint = c.checkpoint([{kind:"navigate",target:"bank",count:2}]);
  const child = new Conversation(player,"instructions");
  child.restore(checkpoint);
  const reopened = JSON.stringify(child.prepare(basis(1),"new instance",tools).context);
  expect(reopened).toContain("no authority");
  expect(reopened).toContain("bank");
  expect(reopened).not.toContain("action-1");
  expect(reopened).not.toContain("never commit this");
});

test("a forced local turnover preserves the outstanding inspection and both evidence positions", () => {
  const c = new Conversation(player,"instructions",100);
  const a = exchange(c.prepare(basis(1),"first",tools));
  c.inspected(a,{latePickup:"seen but unpaid"});
  const next = c.prepare(basis(2),"updated",tools);
  expect(next.handoff).toBe("budget");
  const text = JSON.stringify(next.context.messages[0]!.content);
  expect(text).toContain("seen but unpaid");
  expect(text).toContain('actorThrough\\":7');
  expect(text).toContain('hostThrough\\":9');
});

function background(supported = true) {
  const done = Promise.withResolvers<CompactionResult>();
  const started = Promise.withResolvers<AbortSignal>();
  const finished = Promise.withResolvers<void>();
  let old: Context | undefined;
  const adapter: typeof nativeCompactor = {
    supports: () => supported,
    async compact(_,snapshot,options) {
      started.resolve(options.signal);
      old = snapshot;
      return done.promise;
    },
    rebase(_,result,live) {
      if (!old || result.refusal || old.messages.some((m,i)=>live.messages[i] !== m)) return;
      return [{role:"user",timestamp:1,content:"shortened"}, ...live.messages.slice(old.messages.length)];
    },
  };
  const totals = new UsageTotals();
  const blocked: string[] = [];
  const scheduler = new ContextMaintenance(player,{
    signal: new AbortController().signal,
    async record(event) { if (event === "compaction_finished") finished.resolve(); },
    observe: (meter,dispatched) => totals.add(meter,dispatched,false),
    unavailable: reason => blocked.push(reason),
  },adapter);
  return {scheduler,done,started,finished,totals,blocked};
}

const complete = {usage:{inconsistent:false,input:103},dispatched:true};
function feed(c: Conversation, tick:number, text:string) {
  const a = exchange(c.prepare(basis(tick),text,tools));
  c.decided(a,"p-"+tick,revision(),true,{job:"acquire",paid:tick});
  return a;
}
const large = " oak".repeat(9500);
test("background work neither blocks a foreground order nor removes its newer payment", async () => {
  const b = background();
  const c = new Conversation(player,"instructions",18_000,b.scheduler);
  feed(c,1,large);
  await b.started.promise;
  const second = feed(c,2,"new pickup");
  b.done.resolve(complete);
  await b.finished.promise;
  const turn = c.prepare(basis(3),large,tools);
  expect(turn.handoff).toBe("native");
  expect(turn.context.messages[2]).toBe(second.message);
  expect(JSON.stringify(turn.context)).toContain('paid\\":2');
  expect(JSON.stringify(turn.context)).toContain("keep the furnace");
  expect(b.scheduler.status()).toMatchObject({attempts:1,applied:1,dispatched:1,missed:0});
  expect(b.totals.summary().fields.input?.sum).toBe(103);
  await b.scheduler.drain();
});

test("a late native result cannot overwrite the public handoff", async () => {
  const b = background();
  const c = new Conversation(player,"instructions",18_000,b.scheduler);
  feed(c,1,large);
  const signal = await b.started.promise;
  const next = feed(c,2,large);
  expect(signal.aborted).toBe(true);
  expect(next.turn.handoff).toBe("budget");
  b.done.resolve(complete);
  await b.scheduler.drain();
  expect(b.scheduler.status()).toMatchObject({applied:0,missed:1});
  const continuation = c.prepare(basis(3),"live",tools);
  expect(continuation.context.messages[1]).toBe(next.message);
  expect(JSON.stringify(continuation.context)).not.toContain("shortened");
});

test("an unsupported adapter is local, a real access refusal reaches the run owner", async () => {
  const b = background(false);
  const c = new Conversation(player,"instructions",18_000,b.scheduler);
  feed(c,1,large);
  expect(feed(c,2,large).turn.handoff).toBe("budget");
  expect(b.scheduler.status().attempts).toBe(0);
  const d = background();
  feed(new Conversation(player,"instructions",18_000,d.scheduler),1,large);
  await d.started.promise;
  d.done.resolve({...complete,accessFailure:"quota",refusal:"provider"});
  await d.finished.promise;
  expect(d.blocked).toEqual(["quota"]);
  expect(d.scheduler.status().suspended).toBe(true);
});

test("the ordinary span leaves room for several foreground revisions during a slow compaction", async () => {
  const b = background();
  const c = new Conversation(player,"instructions",undefined,b.scheduler);
  expect(c.budget).toBe(96_000);
  let tick=1;
  while (!b.scheduler.status().attempts && tick<14) feed(c,tick++," oak".repeat(7300));
  expect(b.scheduler.status().attempts).toBe(1);
  const signal = await b.started.promise;
  const first = feed(c,tick++," oak".repeat(7300));
  const second = feed(c,tick++," oak".repeat(7300));
  expect(second.turn.span).toBe(first.turn.span);
  expect(signal.aborted).toBeFalse();
  b.done.resolve(complete);
  await b.finished.promise;
  const next = c.prepare(basis(tick)," oak".repeat(16000),tools);
  expect(next.handoff).toBe("native");
  expect(next.context.messages).toContain(first.message);
  expect(next.context.messages).toContain(second.message);
  await b.scheduler.drain();
});
