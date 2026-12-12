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
  health: 20, food: 20, x: 0, y: 64, z: 0, status: "playing", inventory: {}, queuedTasks: [], recentReceipts: [] };
const save = (extra = {}) => writeFile(join(directory, "strategist/state.json"), JSON.stringify({ ...state, ...extra }));
try {
  await mkdir(join(root, "auth")); await writeFile(join(root, "auth/gameharness.sqlite"), "");
  await mkdir(join(directory, "strategist"), { recursive: true });
  await save(); await strategist.start(); await poll.promise;
  assert.equal(calls.length, 1);
  await advance(30000); assert.equal(calls.length, 2);
  await save({ playerChat: { id: 1, text: "Why are we here?" } });
  await advance(1000); assert.equal(calls.length, 2);
  await advance(6999); assert.equal(calls.length, 2);
  await advance(1); assert.equal(calls.length, 3); assert.equal(calls[2], "answer_player");
  await save({ playerChat: { id: 2, text: "And now?" } });
  await advance(15999); assert.equal(calls.length, 3);
  await advance(1); assert.equal(calls.length, 4);
  const events = (await readFile(join(directory, "strategist/events.jsonl"), "utf8")).trim().split("\n").map(line => JSON.parse(line));
  assert.deepEqual(events.filter(e => e.backoffMs).map(e => e.backoffMs), [8000,16000,32000]);
  console.log("chat observes shared backoff");
} finally {
  controller.abort();
  const stopped = strategist.stop(); (await poll.promise)(); await stopped;
  await rm(root, { recursive: true, force: true });
}
