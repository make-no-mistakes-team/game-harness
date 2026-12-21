import { mock } from "bun:test";
import assert from "node:assert/strict";
import { mkdir, mkdtemp, readFile, rm, rename, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as wait } from "node:timers/promises";

const dir = await mkdtemp(join(tmpdir(), "chat-live-"));
const files = join(dir, "run", "strategist");
const account = { provider: "fixture", modelId: "dialogue" };
const stop = new AbortController();
const calls: { name: string; input: string }[] = [];
const started = Promise.withResolvers<void>();
let inflight = 0;
let max = 0;
let aborted = false;
let failure: number | undefined;
const interrupted = Promise.withResolvers<void>();

mock.module("../../src/auth/manager.ts", () => ({
  AuthManager: { create: async () => ({
    snapshot: () => ({ status: "ready", authenticated: true, provider: account.provider,
      models: [{ id: account.modelId, provider: account.provider }] }),
    createInferenceSession: () => ({
      signal: stop.signal, model: account, getApiKey: () => "", sessionId: "fixture",
      streamFn: (_: unknown, ctx: { tools: { name: string }[]; messages: { content: string }[] }, opts: { signal: AbortSignal }) => {
        const name = ctx.tools[0]!.name;
        calls.push({ name, input: ctx.messages[0]!.content });
        const first = calls.length === 1;
        max = Math.max(max, ++inflight);
        return { async *[Symbol.asyncIterator]() {},
          result: async () => {
            try {
              if (first) {
                started.resolve();
                await new Promise<void>(resolve => opts.signal.addEventListener("abort", () => {
                  aborted = true;
                  resolve();
                }, { once: true }));
                return { stopReason: "aborted", content: [] };
              }
              if (failure !== undefined) {
                const errorStatus = failure;
                failure = undefined;
                if (errorStatus === 502) interrupted.resolve();
                return { stopReason: "error", errorStatus, content: [] };
              }
              return { stopReason: "toolUse", content: [{ type: "toolCall", name, arguments: {
                action: "say", reply: "An answer from the provider", onComplete: "", job: "none", count: 1,
                after: "resume", steps: [],
              } }] };
            } finally { inflight--; }
          },
        };
      },
    }),
    close: async () => {},
  }) },
}));

const { composeMacroStrategist } = await import("../../src/strategist/strategist.ts");
const strategist = composeMacroStrategist({ model: account, dir: join(dir, "run"), goal: "diamond", objective: "",
  authDirectory: dir, signal: stop.signal, assertDisplay() {} });
const state = { v: 2, run: "run", life: 1, tick: 20, goal: "diamond", dimension: "minecraft:overworld",
  health: 19, food: 20, x: 0, y: 64, z: 0, status: "playing", inventory: { apple: 1 }, queuedTasks: [],
  workRevision: 0, recentReceipts: [], combat: { threats: [{ kind: "zombie", dist: 4, occluded: false }] } };
async function publish(extra = {}) {
  await writeFile(join(files, "new-state"), JSON.stringify({ ...state, ...extra }));
  await rename(join(files, "new-state"), join(files, "state.json"));
}
async function replyFor(id: number) {
  for (let i = 0; i < 120; i++) {
    const raw = await readFile(join(files, "chat-reply.json"), "utf8").catch(() => "");
    if (raw && JSON.parse(raw).id === id) return JSON.parse(raw);
    await wait(25);
  }
  throw new Error("Chat did not preempt a background call");
}
try {
  await mkdir(join(dir, "auth")); await writeFile(join(dir, "auth/gameharness.sqlite"), "");
  await mkdir(files, { recursive: true });
  await publish(); await strategist.start(); await started.promise;
  const lines = ["come to me", "забудь про дерево и займись чем-нибудь ещё", "kill zo,bies", "helo ther", "cancel request"];
  for (const [index, text] of lines.entries()) {
    const id = index + 1;
    await publish({ playerChat: { id, text, speaker: "secret-identity", ownsRequest: true,
      visibleCreatures: [{ kind: "zombie", distance: 4, hostile: true, name: "secret-label" }],
      speakerContact: { distance: 2, source: "label", ageTicks: 1, heightDifference: 0, uuid: "secret-uuid" },
      previousReply: "a turn", previousMessage: "context" } });
    const answer = await replyFor(id);
    assert.equal(answer.action, "say");
    assert.equal(answer.reply, "An answer from the provider");
    const { name, input } = calls[id]!;
    assert.equal(name, "answer_player");
    assert.equal(JSON.parse(input).message, text);
    assert.equal(JSON.parse(input).visibleCreatures[0].kind, "zombie");
    assert.equal(JSON.parse(input).combat.threats[0].kind, "zombie");
    assert.equal(JSON.parse(input).previousMessage, "context");
    assert.ok(!input.includes("secret-"));
  }
  assert.equal(aborted, true);
  assert.equal(max, 1);
  assert.equal(calls.length, 1 + lines.length);
  assert.equal(strategist.outcome().providerErrors, 0);
  assert.equal(strategist.outcome().requests, calls.length);
  const before = calls.length;
  failure = 503;
  await publish({ playerChat: { id: 6, text: "Still there?" } });
  assert.equal((await replyFor(6)).action, "say");
  assert.equal(calls.length, before + 2);
  assert.equal(strategist.outcome().providerErrors, 1);
  failure = 502;
  await publish({ playerChat: { id: 7, text: "Old task" } });
  await interrupted.promise;
  await publish({ life: 2, playerChat: { id: 8, text: "New task" } });
  assert.equal((await replyFor(8)).action, "say");
  assert.equal(calls.length, before + 4, "a new life invalidates the paused retry");
  failure = 401;
  await publish({ life: 2, playerChat: { id: 9, text: "One more" } });
  assert.equal((await replyFor(9)).action, "unavailable");
  assert.equal(calls.length, before + 5, "a failed login must not retry");
  assert.equal(strategist.outcome().requests, calls.length);
  assert.equal(max, 1);
  const events = await readFile(join(files, "events.jsonl"), "utf8");
  assert.equal(events.match(/"event":"chat_retry"/g)?.length, 1);
  assert.ok(!lines.some(line => events.includes(line)));
  assert.match(events, /chat_pending/);
  console.log("one provider call per turn on success, bounded recovery, no overlapping calls, no keyword shortcuts");
} finally {
  stop.abort();
  await strategist.stop();
  await rm(dir, { recursive: true, force: true });
}
