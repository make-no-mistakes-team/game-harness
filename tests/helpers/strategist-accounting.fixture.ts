import { mock } from "bun:test";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";

const root = await mkdtemp(join(tmpdir(), "gameharness-strategist-"));
const signal = new AbortController();
const model = { provider: "fixture", modelId: "accounting" };
const desktop = process.env.GAMEHARNESS_GUI_TELEMETRY === "1";
let hold: { entered: () => void; release: Promise<void> } | undefined;
const dispatches: { tool: string; input: string }[] = [];
let noToolReply = false;
let now = 100_000;
let calls = 0;
Date.now = () => now;
mock.module("../../src/auth/manager.ts", () => ({
  AuthManager: { create: async () => ({
    snapshot: () => ({ status: "ready", authenticated: true, provider: model.provider,
      models: [{ id: model.modelId, provider: model.provider }] }),
    createInferenceSession: () => ({
      signal: signal.signal, model, getApiKey: () => "", sessionId: "test",
      streamFn: (_: unknown, context: { tools: { name: string }[]; messages: { content: string }[] }, options: { hideThinkingSummary: boolean }) => {
        const tool = context.tools[0]!.name;
        dispatches.push({ tool, input: context.messages[0]!.content });
        if (options.hideThinkingSummary !== (!desktop || tool === "answer_player")) throw new Error("Wrong provider summary mode");
        const call = ++calls;
        return {
          async *[Symbol.asyncIterator]() {
            if (call !== 2) yield { type: "thinking_delta", delta: call === 1 ? "Look for reachable timber." : "This call will fail." };
          },
          result: async () => {
            const wait = hold;
            if (wait) {
              hold = undefined;
              wait.entered();
              await wait.release;
            }
            if (call === 3) throw new Error("provider failure");
            if (noToolReply) return { content: [] };
            if (tool === "answer_player") return { content: [{ type: "toolCall", name: tool, arguments: {
              action: "say", reply: "Hello!", job: "none", count: 1, after: "resume",
            } }] };
            return { content: [{ type: "toolCall", name: "submit_survival_plan", arguments: {
              rationale: "gather", replaceQueue: true, excavationMode: "safe_staircase",
              tasks: [{ kind: "gather_wood", target: "logs", count: 4, x: null, y: null, z: null }],
            } }] };
          },
        };
      },
    }),
    close: async () => {},
  }) },
}));
const { composeMacroStrategist } = await import("../../src/strategist/strategist.ts");
async function until<T>(read: () => Promise<T>, accept: (value: T) => boolean) {
  for (let i = 0; i < 150; i++) {
    const value = await read().catch(() => null);
    if (value !== null && accept(value)) return value;
    await delay(20);
  }
  throw new Error("Strategist did not reach expected state");
}
try {
  await mkdir(join(root, "auth"));
  await writeFile(join(root, "auth/gameharness.sqlite"), "");
  const dir = join(root, "run");
  const state = { v: 2, run: basename(dir), life: 1, tick: 1, goal: "diamond", health: 20,
    food: 20, y: 64, status: "playing", inventory: {}, queuedTasks: [], recentReceipts: [] };
  const strategist = composeMacroStrategist({ model, dir, goal: "diamond", objective: "", authDirectory: root,
    signal: signal.signal, assertDisplay() {} });
  await mkdir(join(dir, "strategist"), { recursive: true });
  const save = (value: unknown) => writeFile(join(dir, "strategist/state.json"), JSON.stringify(value));
  await save(state);
  await strategist.start();
  await until(async () => strategist.outcome().plansPublished, n => n === 1);
  const first = JSON.parse(await readFile(join(dir, "strategist/plan.json"), "utf8"));
  now += 30_000;
  await save({ ...state, tick: 2, inventory: { raw_iron: 3 } });
  await until(async () => strategist.outcome().plansPublished, n => n === 2);
  const second = JSON.parse(await readFile(join(dir, "strategist/plan.json"), "utf8"));
  if (first.planId === second.planId) throw new Error("Expected two distinct published plans");
  await save({ ...state, appliedPlan: { planId: second.planId, tick: 3 } });
  await until(async () => strategist.outcome().plansApplied, n => n === 1);
  now += 30_000;
  await save({ ...state, tick: 4, inventory: { raw_iron: 5 }, appliedPlan: { planId: second.planId, tick: 3 } });
  await until(async () => strategist.outcome().providerErrors, n => n === 1);
  const preview = join(dir, "strategist/thinking.json");
  if (desktop) {
    await until(async () => JSON.parse(await readFile(preview, "utf8")), value => value.done === true && value.text === "");
  } else if (await Bun.file(preview).exists()) {
    throw new Error("CLI runs must not write desktop previews");
  }
  const events = (await readFile(join(dir, "strategist/events.jsonl"), "utf8")).trim().split("\n").map(line => JSON.parse(line));
  const published = events.filter(event => event.event === "plan_published");
  if (published.length !== 2 || published[0].summary !== (desktop ? "Look for reachable timber." : undefined) ||
      published[1].summary !== undefined || published[1].rationale !== "gather") {
    throw new Error("Published thoughts must prefer summaries, retain rationale fallback, and omit failed calls.");
  }
  await strategist.stop();
  await strategist.stop();
  const result = strategist.outcome();
  if (result.plansApplied !== 1 || result.plansPublished !== 2) throw new Error(JSON.stringify(result));
  console.log("one applied plan, two published plans, repeated stop: counted once; summary, rationale and failed-call cleanup verified");

  const nextDir = join(root, "changed");
  const changed = composeMacroStrategist({ model, dir: nextDir, goal: "diamond", objective: "", authDirectory: root,
    signal: signal.signal, assertDisplay() {} });
  await mkdir(join(nextDir, "strategist"), { recursive: true });
  const changeState = (goal: string, revision: number) => writeFile(join(nextDir, "strategist/state.json"),
    JSON.stringify({ ...state, run: basename(nextDir), goal, goalRevision: revision, tick: revision + 1 }));
  const entered = Promise.withResolvers<void>(), release = Promise.withResolvers<void>();
  hold = { entered: entered.resolve, release: release.promise };
  await changeState("diamond", 0);
  await changed.start();
  await entered.promise;
  changed.changeGoal("iron_pickaxe", 1);
  await changeState("iron_pickaxe", 1);
  changed.changeGoal("diamond", 2);
  await changeState("diamond", 2);
  release.resolve();
  await until(async () => changed.outcome().plansPublished, count => count === 1);
  const latest = JSON.parse(await readFile(join(nextDir, "strategist/plan.json"), "utf8"));
  if (latest.goal !== "diamond" || latest.goalRevision !== 2) throw new Error("A superseded response was published");
  await writeFile(join(nextDir, "strategist/state.json"), JSON.stringify({
    ...state, run: basename(nextDir), goal: "diamond", goalRevision: 2, tick: 4,
    appliedPlan: { planId: latest.planId, tick: 4 },
  }));
  changed.changeGoal("nether_portal", 3);
  await until(async () => changed.outcome().plansApplied, count => count === 1);
  await changeState("nether_portal", 3);
  await until(async () => changed.outcome().plansPublished, count => count === 2);
  await writeFile(join(nextDir, "strategist/state.json"), JSON.stringify({
    ...state, run: basename(nextDir), goal: "nether_portal", goalRevision: 3, tick: 5,
    appliedPlan: { planId: latest.planId, tick: 4 },
  }));
  await changed.stop();
  if (changed.outcome().plansApplied !== 1) throw new Error("Goal switch lost or duplicated the applied receipt");
  if (changed.outcome().requests !== 3 || changed.outcome().plansPublished !== 2) throw new Error("Goal changes lost cumulative request accounting");
  console.log("superseded reply discarded, request accounting preserved");

  const chatDir = join(root, "chat");
  const chat = composeMacroStrategist({ model, dir: chatDir, goal: "diamond", objective: "", authDirectory: root,
    signal: signal.signal, assertDisplay() {} });
  const dirPath = join(chatDir, "strategist");
  await mkdir(dirPath, { recursive: true });
  const writeState = (fields: object) => writeFile(join(dirPath, "state.json"),
    JSON.stringify({ ...state, run: "chat", ...fields }));
  const file = (name: string) => readFile(join(dirPath, name), "utf8").then(text => JSON.parse(text));
  dispatches.length = 0;
  await writeState({ playerChat: { id: 1, text: "question-only-in-chat", sender: "unused-player-identity" } });
  await chat.start();
  try {
    await until(() => file("chat-reply.json"), r => r.id === 1 && r.action === "say" && r.goalRevision === 0);
    await delay(800); // The actor hasn't consumed the reply yet.
    if (dispatches.length !== 1 || dispatches[0]!.tool !== "answer_player" ||
        !dispatches[0]!.input.includes("question-only-in-chat") || dispatches[0]!.input.includes("unused-player-identity"))
      throw new Error("Chat was forwarded or charged incorrectly");
    await writeState({ playerTask: "logs × 1", workRevision: 1 });
    await delay(800);
    if (chat.outcome().requests !== 1) throw new Error("A macro plan interrupted a player task");
    await writeState({ workRevision: 2 });
    await until(() => file("plan.json"), p => p.workRevision === 2);
    if (dispatches[1]?.tool !== "submit_survival_plan" || dispatches[1].input.includes("question-only-in-chat"))
      throw new Error("The resumed objective did not get a clean macro prompt");
    await writeState({ workRevision: 2, playerChat: { id: 2, text: "another question" } });
    await until(() => file("chat-reply.json"), r => r.id === 2 && r.action === "say");
    if (chat.outcome().requests !== 3) throw new Error("Chat lost cumulative request accounting");
    noToolReply = true;
    await writeState({ workRevision: 2, playerChat: { id: 3, text: "one more question" } });
    await until(() => file("chat-reply.json"), r => r.id === 3 && r.action === "unavailable");
    if (chat.outcome().requests !== 4) throw new Error("An unavailable chat reply was not counted");
  } finally { await chat.stop(); }
  console.log("chat answered once, request accounting preserved");
} finally {
  signal.abort();
  await rm(root, { recursive: true, force: true });
}
