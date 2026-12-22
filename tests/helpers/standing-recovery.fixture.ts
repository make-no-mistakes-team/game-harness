// The mock supplies transport replies and observations. Production code
// owns the retry policy, decision basis, parsing, mailbox and acknowledgments.
import { mock } from "bun:test";
import { strict as assert } from "node:assert";
import { mkdir, mkdtemp, rename, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { submission } from "./strategy-fixture.ts";

const real = process.argv.includes("--realtime");
const streaming = process.argv.includes("--streaming");
const exhausted = process.argv.includes("--exhausted");
const root = await mkdtemp(join(tmpdir(), "deferred-goal-"));
const run = "walk";
const dir = join(root, run);
const mailbox = join(dir, "strategist");
await mkdir(mailbox, { recursive: true });
await mkdir(join(root, "auth"));
await writeFile(join(root, "auth/gameharness.sqlite"), "");
let now = 100_000;
if (!real) Date.now = () => now;
const elapse = async (ms: number) => {
  if (real) await Bun.sleep(ms);
  else now += ms;
};
const state: Record<string, unknown> = {
  v: 2, run, tick: 20, life: 1, visit: 1, dimension: "minecraft:overworld", goal: "custom",
  health: 20, food: 20, x: 2, y: 64, z: 3, status: "ready", inventory: {}, activeTask: null,
  tools: { stable: true, pickaxes: 1, pickUses: 150, woodPlanks: 4 }, queuedTasks: [], recentReceipts: [],
};
const update = async (patch: Record<string, unknown>) => {
  await writeFile(join(mailbox, "next.json"), JSON.stringify(Object.assign(state, patch)));
  await rename(join(mailbox, "next.json"), join(mailbox, "state.json"));
};
const readPlan = () => Bun.file(join(mailbox, "plan.json")).json();
const model = { provider: "fixture", modelId: "standing" };
let calls = 0, slowStart = 0, retryAt = 0, job = "";
let prompt = "";
const waypoint = {kind: "navigate", target: "return", count: 2, x: 22, y: 64, z: 3};
const recovery = (ticksLeft: number, attempts: number, phase: string, reason: string) =>
  ({ job, ticksLeft, radius: 16, attempts, phase, reason });
const controller = new AbortController();
mock.module("../../src/auth/manager.ts", () => ({
  AuthManager: { create: async () => ({
    snapshot: () => ({ status: "ready", authenticated: true, provider: model.provider,
      models: [{ id: model.modelId, provider: model.provider }] }),
    createInferenceSession: () => ({
      signal: controller.signal, model, getApiKey: () => "", sessionId: "fixture",
      streamFn: (_model: unknown, context: { messages: { content: string }[] }, opts: { signal: AbortSignal }) => ({
        async *[Symbol.asyncIterator]() {
          if (streaming && calls === 1) yield {type:"start"};
        },
        result: async () => {
          ++calls;
          prompt = context.messages.at(-1)!.content;
          if (calls === 2) {
            slowStart = Date.now();
            const timeout = real ? new Promise<void>(resolve =>
              opts.signal.addEventListener("abort", () => resolve(), { once: true })) : null;
            if (streaming) {
              await elapse(8000);
              await update({tick:360,activeTask:null,standby:undefined,recentReceipts:[{
                id:job,kind:"gather_wood",target:"logs",tick:359,outcome:"partial",detail:"no safe continuation"
              }]});
              await Bun.sleep(460);
              assert(!opts.signal.aborted, "a streamed successor must still reach admission");
            } else if (exhausted) {
              await elapse(500);
              await update({tick:210, standby:recovery(890,1,"evaluating","north refused")});
              await elapse(500);
              await update({tick:220, standby:recovery(880,2,"evaluating","west refused")});
              await elapse(1_000);
              assert(!opts.signal.aborted, "changing method alone cannot cancel a valid reply");
              await update({tick:240, activeTask:null, standby:undefined, recentReceipts:[{
                id:job, kind:"gather_wood", target:"logs", tick:240, outcome:"partial", detail:"no fresh supported approach",
              }]});
              // No answer from the outstanding provider. Only a sampled
              // terminal receipt can release this turn before its deadline.
              if (!opts.signal.aborted) await new Promise<void>((resolve, reject) => {
                const stop = setTimeout(() => reject(Error("did not release exhausted turn")), 2500);
                opts.signal.addEventListener("abort", () => { clearTimeout(stop); resolve(); }, { once:true });
              });
              return {stopReason:"aborted",content:[]};
            } else {
              await elapse(5_000);
              await update({ tick: 300, standby: recovery(800, 1, "evaluating", "north refused") });
              await elapse(10_000);
              await update({ tick: 500, standby: recovery(600, 2, "evaluating", "west refused") });
              await elapse(10_000);
              await update({ tick: 700, x: 5, standby: recovery(400, 3, "moving", "dry east passage"),
                inventory: { oak_log: 2 }, spatial: { directions: { E: "open", W: "drop" } } });
              if (timeout) await timeout;
              else await elapse(15_000);
              await update({ tick: 1_000, x: 9, standby: recovery(100, 3, "moving", "dry east passage") });
              return { stopReason: "error", errorStatus: 503, content: [] };
            }
          }
          if (calls === 3) {
            retryAt = Date.now();
            if (exhausted) {
              assert(prompt.includes("no fresh supported approach"));
              await elapse(1_500);
            } else {
              assert(prompt.includes("dry east passage") && prompt.includes('"oak_log":2'));
              assert(prompt.includes('"attempts":3') && prompt.includes('"ticksLeft":30'));
              await elapse(1_500);
              await update({ tick: 1_100, x: 11, activeTask: null, standby: undefined,
                recentReceipts: [{ id:job, kind:"gather_wood", target:"logs", tick:1_100,
                  outcome:"partial", detail:"no additional logs" }] });
            }
          }
          const args: Record<string, unknown> = submission({ rationale: "Use observed ground",
            replaceQueue: calls > 1, tasks: [calls === 1 ? {kind:"gather_wood",target:"logs",count:5} : waypoint] });
          if (calls === 1) delete args.standing;
          else args.standing = "off";
          return { stopReason: "toolUse", content: [{ type:"toolCall", name:"submit_survival_plan", arguments:args }] };
        },
      }),
    }),
    close: async () => {},
  }) },
}));

const { composeMacroStrategist } = await import("../../src/strategist/strategist.ts");
let poll = Promise.withResolvers<() => void>();
const strategy = composeMacroStrategist({ model, dir, goal:"custom", objective:"Gather wood",
  immediateWork:true, authDirectory:root, signal:controller.signal, assertDisplay() {} },
  () => new Promise<void>(resolve => poll.resolve(resolve)));
async function advance(ms: number, patch: Record<string, unknown>) {
  const resume = await poll.promise;
  poll = Promise.withResolvers<() => void>();
  await elapse(ms);
  await update(patch);
  resume();
  await poll.promise;
}
try {
  await update({});
  await strategy.start();
  await poll.promise;
  const first = await readPlan();
  job = first.planId + "-1";
  assert.deepEqual(first.intents, [{ job, radius:16, ticks:900, cuts:0, placements:0 }]);
  const appliedPlan = { planId:first.planId, tick:21, accepted:true };
  await advance(8_100, { tick:200, appliedPlan, activeTask:{ ...first.tasks[0], id:job, source:"model" },
    standby:recovery(900, 0, "evaluating", "trail blocked") });
  assert.equal(calls, 2);
  if (streaming) {
    const next = await readPlan();
    assert.equal(next.tasks[0].target,"return");
    assert.equal(next.basisTick,200);
    assert.deepEqual(next.intents,[]);
    assert.equal(strategy.outcome().providerErrors,0);
    console.log("streamed successor");
  } else {
    assert.equal(strategy.outcome().providerErrors, exhausted ? 0 : 1);
    assert.deepEqual(await readPlan(), first, "neither timeout nor a refusal changes physical authority");
    if (exhausted) await advance(180, {tick:244});
    else await advance(3_510, { tick:1_070, standby:recovery(30, 3, "moving", "dry east passage") });
    const next = await readPlan();
    assert.equal(calls, 3);
    assert.equal(next.basisTick, exhausted ? 244 : 1_070);
    assert.deepEqual(next.intents, []);
    assert.equal(next.tasks[0].target, "return");
    assert.equal(next.replaceQueue, true);
    const elapsed = Date.now() - slowStart;
    if (exhausted) {
      assert(elapsed - 2000 < 3000, "expired work must wake the planner without a routine cooldown");
      const events = (await Bun.file(join(mailbox,"events.jsonl")).text()).trim().split("\n").map(line => JSON.parse(line));
      assert(events.some(e => e.reason === "goal_exhausted"));
      assert(events.filter(e => e.event === "decision_started").length === 3);
      assert(events.filter(e => e.event === "decision_returned").length === 3);
    } else {
      assert(retryAt - slowStart >= 43_500);
      assert(elapsed >= 45_000);
    }
    console.log(JSON.stringify({ elapsed, retryMs:retryAt - slowStart, calls, completion:"fresh replacement" }));
  }
} finally {
  const done = strategy.stop();
  (await poll.promise)();
  await done;
  await rm(root,{recursive:true,force:true});
}
