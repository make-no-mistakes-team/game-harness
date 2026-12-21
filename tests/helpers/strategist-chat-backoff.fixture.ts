import { mock } from "bun:test";
import assert from "node:assert/strict";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
let now = 100_000;
Date.now = () => now;
let poll = Promise.withResolvers<() => void>();
const waitForPoll = () => new Promise<void>(resume => poll.resolve(resume));
const advance = async (ms: number) => {
  const resume = await poll.promise;
  poll = Promise.withResolvers<() => void>();
  now += ms; resume(); await poll.promise;
};
const root = await mkdtemp(join(tmpdir(), "chat-backoff-")), directory = join(root, "run");
const model = { provider: "fixture", modelId: "chat" };
const controller = new AbortController();
const calls: string[] = [];
mock.module("../../src/auth/manager.ts", () => ({
  AuthManager: { create: async () => ({
    snapshot: () => ({ status: "ready", authenticated: true, provider: model.provider, models: [{ id: model.modelId, provider: model.provider }] }),
    createInferenceSession: () => ({
      signal: controller.signal, model, getApiKey: () => "", sessionId: "fixture",
      streamFn: (_: unknown, context: { tools: { name: string }[] }) => {
        calls.push(context.tools[0]!.name);
        return { async *[Symbol.asyncIterator]() {},
          result: async () => ({ stopReason: "error", content: [], errorStatus: 429 }) };
      },
    }),
    close: async () => {},
  }) },
}));
const { composeMacroStrategist } = await import("../../src/strategist/strategist.ts");
const strategist = composeMacroStrategist({ model, dir: directory, goal: "diamond", objective: "", authDirectory: root,
  signal: controller.signal, assertDisplay() {} }, waitForPoll);
const state = { v: 2, run: "run", life: 1, tick: 20, goal: "diamond", dimension: "minecraft:overworld",
  workRevision: 0, health: 20, food: 20, x: 0, y: 64, z: 0, status: "playing", inventory: {}, queuedTasks: [], recentReceipts: [] };
const save = (extra = {}) => writeFile(join(directory, "strategist/state.json"), JSON.stringify({ ...state, ...extra }));
try {
  await mkdir(join(root, "auth")); await writeFile(join(root, "auth/gameharness.sqlite"), "");
  await mkdir(join(directory, "strategist"), { recursive: true });
  await save(); await strategist.start(); await poll.promise;
  assert.equal(calls.length, 1);
  const reply = async () => JSON.parse(await readFile(join(directory, "strategist/chat-reply.json"), "utf8"));
  const text = "Where should I go?";
  await save({ playerChat: { id: 1, text } });
  await advance(1000);
  assert.equal(calls.length, 1);
  assert.equal((await reply()).reason, "rate_limit");
  // A second message should receive a distinct receipt even if the quota is still exhausted.
  await save({ playerChat: { id: 2, text: "Hello?" } });
  await advance(1000);
  assert.equal((await reply()).id, 2);
  assert.equal((await reply()).action, "unavailable");
  assert.equal(calls.length, 1);
  await advance(6000);
  assert.equal(calls.length, 1, "an expired message must never run later");
  await save({ playerChat: { id: 3, text } });
  await advance(1);
  assert.deepEqual(calls, ["submit_survival_plan", "answer_player"]);
  await save({ playerChat: { id: 4, text: "And now?" } });
  await advance(7999);
  assert.equal(calls.length, 2);
  assert.equal((await reply()).id, 4);
  await save({ playerChat: { id: 5, text } });
  await advance(1);
  assert.equal(calls.length, 3);
  assert.equal((await reply()).id, 5);
  const events = (await readFile(join(directory, "strategist/events.jsonl"), "utf8")).trim().split("\n").map(line => JSON.parse(line));
  assert.deepEqual(events.filter(e => e.backoffMs).map(e => e.backoffMs), [8000,8000,16000]);
  assert.deepEqual(events.filter(e => e.event === "chat_reply_invalid").map(e => e.httpStatus), [429, 429]);
  assert.deepEqual(events.filter(e => e.event === "chat_unavailable").map(e => e.id), [1,2,3,4,5]);
  assert.equal(strategist.outcome().requests, 3);
  assert.ok(!JSON.stringify(events).includes(text));
  console.log("chat observes shared backoff");
} finally {
  controller.abort();
  const stopped = strategist.stop(); (await poll.promise)(); await stopped;
  await rm(root, { recursive: true, force: true });
}
