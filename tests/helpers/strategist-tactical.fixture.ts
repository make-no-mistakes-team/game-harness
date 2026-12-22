import { submission } from "./strategy-fixture.ts";
import { mock } from "bun:test";
import { strict as assert } from "node:assert";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

// Run in a child so neither the module overrides nor the controlled clock affect other tests.
let now = 100_000;
Date.now = () => now;
Object.defineProperty(performance, "now", { value: () => now });
let poll = Promise.withResolvers<() => void>();
const waitForPoll = () => new Promise<void>(resume => poll.resolve(resume));
async function advance(ms: number) {
  const resume = await poll.promise;
  poll = Promise.withResolvers<() => void>();
  now += ms;
  resume();
  await poll.promise;
}

const dir = await mkdtemp(join(tmpdir(), "strategist-tactical-"));
const state = { v: 2, run: "run", life: 1, visit: 1, tick: 20, goal: "diamond", dimension: "minecraft:overworld",
  health: 9, food: 20, x: 0, y: 64, z: 0, status: "playing", inventory: {}, activeTask: null,
  queuedTasks: [], recentReceipts: [] };
const mailbox = join(dir, "run/strategist");
const save = () => writeFile(join(mailbox, "state.json"), JSON.stringify(state));
const model = { provider: "fixture", modelId: "advice" };
const signal = new AbortController().signal;
const prompts: string[] = [];
let tacticalCalls = 0;
let interrupted = false;
const slow = Promise.withResolvers<Response>();
const reply = () => Response.json({ answers: { combatStance: { choice: "flee", confidence: 0.9 }, shouldInterrupt: { noul: 1 } } });
globalThis.fetch = (async () => ++tacticalCalls === 1 ? slow.promise : reply()) as unknown as typeof fetch;
mock.module("../../src/auth/manager.ts", () => ({
  AuthManager: { create: async () => ({
    snapshot: () => ({ status: "ready", authenticated: true, provider: model.provider,
      models: [{ id: model.modelId, provider: model.provider }] }),
    createInferenceSession: () => ({
      signal, model, getApiKey: () => "", sessionId: "test",
      streamFn: (_model: unknown, ctx: { messages: { content: string }[] }, options: { signal: AbortSignal }) => {
        const call = prompts.push(ctx.messages.at(-1)!.content);
        return {
          async *[Symbol.asyncIterator]() {
            if (call !== 7) return;
            // A new life starts while the provider still holds the old request.
            state.life++;
            state.visit++;
            state.tick += 15;
            await save();
            await new Promise<void>((resolve, reject) => {
              const timeout = setTimeout(() => reject(new Error("still waiting on the old life")), 1800);
              options.signal.addEventListener("abort", () => {
                interrupted = true;
                clearTimeout(timeout);
                resolve();
              }, { once: true });
            });
            throw new Error("cancelled transport");
          },
          result: async () => {
            if (call === 3) return { stopReason: "stop", content: [] };
            if (call === 2) return { stopReason: "error", errorStatus: 503,
              errorMessage: "do not log this payload", content: [] };
            if (call === 4) {
              state.visit += 2; // Left and returned through the same gate in this life.
              state.tick += 25;
              await save();
            }
            if (call === 5) now += 13_000; // request cooldown elapsed before publication
            if (call === 6) {
              // The work the model wanted to preserve ended during inference.
              state.tick += 10;
              await save();
              return { stopReason: "toolUse", content: [{ type: "toolCall", name: "submit_survival_plan", arguments: submission({
                rationale: "keep mining", replaceQueue: false, excavationMode: "safe_staircase", tasks: [],
              }) }] };
            }
            return { stopReason: "toolUse", content: [{ type: "toolCall", name: "submit_survival_plan", arguments: submission({
              rationale: "gather", replaceQueue: true, excavationMode: "safe_staircase",
              memoryNotes: call === 4 ? "stale memory" : "",
              waitStyle: call === 4 ? "admire" : "still",
              tasks: [{ kind: "gather_wood", target: "logs", count: 4, x: null, y: null, z: null }],
            }) }] };
          },
        };
      },
    }),
    close: async () => {},
  }) },
}));

const { composeMacroStrategist } = await import("../../src/strategist/strategist.ts");
const strategist = composeMacroStrategist({ model, dir: join(dir, "run"), goal: "diamond", objective: "",
  authDirectory: dir, signal, assertDisplay() {} }, waitForPoll);
try {
  await mkdir(join(dir, "auth"));
  await writeFile(join(dir, "auth/gameharness.sqlite"), "");
  await mkdir(mailbox, { recursive: true });
  await save();
  await strategist.start();
  await poll.promise;
  assert.equal(prompts.length, 1);
  await advance(500);
  assert.equal(tacticalCalls, 1);
  const first = await Bun.file(join(mailbox, "plan.json")).json();
  await writeFile(join(mailbox, "state.json"), JSON.stringify({ ...state,
    appliedPlan: { planId: first.planId, tick: state.tick, accepted: false, reason: "unseen work" } }));
  await advance(3000); // Pending evaluation cannot hold request 2.
  assert.equal(prompts.length, 2);
  assert(!prompts[1]!.includes("shouldInterruptProb"));
  slow.resolve(reply());
  // Keep the game clock fixed while the first call drains and the next sample arrives.
  await advance(500);
  for (let i = 0; i < 100; i++) {
    if (tacticalCalls >= 2 && (await readFile(join(mailbox, "events.jsonl"), "utf8")).includes('"decisionId":2')) break;
    await advance(0);
  }
  await advance(3000); // First error uses the ordinary cooldown.
  assert.equal(prompts.length, 3);
  assert(prompts[2]!.includes("shouldInterruptProb"));
  await advance(3000);
  assert.equal(prompts.length, 3);
  await advance(500); // The reachable provider needs a correction. Visit changes during request 4.
  assert.equal(prompts.length, 4);
  assert.equal(strategist.outcome().plansPublished, 1);
  await advance(3500); // Valid transport reset backoff, even though its plan was stale.
  assert.equal(prompts.length, 5);
  assert(!prompts[4]!.includes("stale memory"));
  const plan = JSON.parse(await readFile(join(mailbox, "plan.json"), "utf8"));
  assert.equal(plan.basisLife, 1);
  assert.equal(plan.basisVisit, 3);
  assert.equal(plan.basisDimension, state.dimension);
  assert.equal(plan.waitStyle, "still");
  await advance(500);
  assert.equal(prompts.length, 5, "old idle sample cannot immediately supersede a slow new order");
  const activeTask = { id: "batch", kind: "smelt", target: "iron_ingot", count: 8, source: "model" };
  await writeFile(join(mailbox, "state.json"), JSON.stringify({
    ...state, activeTask, appliedPlan: { planId: plan.planId, tick: 50 },
    queuedTasks: [{ ...activeTask, kind: "craft", target: "iron_chestplate", id: "armor" },
      { ...activeTask, kind: "explore_cave", target: "lava", id: "trip" }],
    recentReceipts: [{ id: "ore", kind: "mine_ore", outcome: "partial", tick: 41 },
      { id: "table", kind: "collect_drops", outcome: "completed", tick: 42 }],
  }));
  await advance(8000);
  assert.equal(prompts.length, 6, "a short ore batch needs review even with more queued work");
  assert.equal(JSON.parse(await readFile(join(mailbox, "plan.json"), "utf8")).planId, plan.planId);
  await advance(8000);
  assert(interrupted, "cancel a superseded request while the stream is still pending");
  assert.equal(strategist.outcome().providerErrors, 2);
  assert.equal(strategist.outcome().plansPublished, 2);
  await advance(3500);
  assert.equal(prompts.length, 8, "skip transport backoff for cancelled work");
  assert.equal(JSON.parse(await readFile(join(mailbox, "plan.json"), "utf8")).basisLife, 2);
  const closing = strategist.stop();
  (await poll.promise)();
  await closing;
  await strategist.stop();
  const log = await readFile(join(mailbox, "events.jsonl"), "utf8");
  assert(!log.includes("do not log this payload"));
  const events = log.trim().split("\n").map(line => JSON.parse(line));
  const errors = events.filter(row => row.event === "plan_invalid");
  assert.equal(errors[0].systemOne.status, "pending");
  assert.equal(errors[1].systemOne.status, "included");
  assert.equal(errors[0].httpStatus, 503);
  assert.equal(errors[1].category, "missing_tool");
  assert(events.some(row => row.event === "system1_decision" && row.decisionId === errors[1].systemOne.decisionId));
  assert(events.some(row => row.event === "plan_discarded" && row.request === 4));
  assert(events.some(row => row.event === "plan_discarded" && row.category === "work_changed" && row.request === 6));
  assert.deepEqual(events.filter(row => row.event === "plan_applied").map(row => row.planId), [plan.planId]);
  assert.deepEqual(events.filter(row => row.event === "plan_declined").map(row => row.planId), [first.planId]);
  assert.equal(strategist.outcome().providerErrors, 2);
  assert(events.some(row => row.event === "plan_discarded" && row.category === "context_changed" && row.request === 7));
  assert.equal(strategist.outcome().requests, 8);
  assert.equal(strategist.providerTimeline().length, 8);
  console.log("macro receipts reconciled");
} finally {
  await rm(dir, { recursive: true, force: true });
}
