import { submission } from "./strategy-fixture.ts";
import { mock } from "bun:test";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";

const root = await mkdtemp(join(tmpdir(), "gameharness-strategist-"));
const signal = new AbortController();
const model = { provider: "fixture", modelId: "accounting" };
const desktop = process.env.GAMEHARNESS_GUI_TELEMETRY === "1";
let now = 100_000;
let calls = 0;
let correctionSeen = false;
Date.now = () => now;
mock.module("../../src/auth/manager.ts", () => ({
  AuthManager: { create: async (_dir: string, _onChange: unknown, config: { reasoning?: string }) => ({
    snapshot: () => ({ status: "ready", authenticated: true, provider: model.provider,
      models: [{ id: model.modelId, provider: model.provider, reasoning_levels: ["high"] }] }),
    createInferenceSession: () => ({
      signal: signal.signal, model, getApiKey: () => "", sessionId: "test", thinkingLevel: config.reasoning,
      streamFn: (_model: unknown, context: { messages: { content: string }[] }, options: { hideThinkingSummary: boolean; reasoning?: string }) => {
        if (options.reasoning !== (desktop ? "high" : undefined)) throw new Error("Wrong reasoning level");
        if (options.hideThinkingSummary !== !desktop) throw new Error("Wrong provider summary mode");
        const call = ++calls;
        if (call === 2 && context.messages.at(-1)!.content.includes("declined-memory")) {
          throw new Error("Unadmitted notebook reached the next decision");
        }
        if (call === 5) correctionSeen = context.messages.at(-1)!.content.includes("Invalid tasks.1.result.stock (expected an integer).")
          && !JSON.stringify(context.messages).includes("invalid-private-value")
          && context.messages.at(-1)!.content.includes("idle fieldWork alternative");
        return {
          async *[Symbol.asyncIterator]() {
            if (call !== 2) yield { type: "thinking_delta", delta: call === 1 ? "Look for reachable timber." : "This call will fail." };
          },
          result: async () => {
            if (call === 3) throw new Error("provider failure");
            if (call >= 7) return { content: [{ type: "toolCall", name: "submit_survival_plan", arguments: submission({
              rationale: "Observed the requested food stock.", goalComplete: true,
              tasks: [], replaceQueue: false, excavationMode: "safe_staircase",
            }) }] };
            return { content: [{ type: "toolCall", name: "submit_survival_plan", arguments: submission({
              rationale: "gather", replaceQueue: call !== 5, excavationMode: "safe_staircase",
              memoryNotes: call === 1 ? "declined-memory" : "working",
              tasks: call >= 5 ? [] : [
                { kind: "gather_wood", target: "logs", count: 4, x: null, y: null, z: null },
                ...(call === 4 ? [{ kind: "craft", target: "stick", count: "invalid-private-value" }] : []),
              ],
            }) }] };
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
  const state = { v: 2, run: basename(dir), life: 1, dimension: "minecraft:overworld", visit: 3, tick: 1, goal: "diamond", health: 20,
    food: 20, y: 64, status: "playing", inventory: {}, queuedTasks: [], recentReceipts: [] };
  const strategist = composeMacroStrategist({ model: desktop ? { ...model, reasoning: "high" } : model,
    dir, goal: "diamond", objective: "", authDirectory: root, elapsedMs: () => 12_000,
    signal: signal.signal, assertDisplay() {} });
  await mkdir(join(dir, "strategist"), { recursive: true });
  const save = (value: unknown) => writeFile(join(dir, "strategist/state.json"), JSON.stringify(value));
  await save(state);
  await strategist.start();
  await until(async () => strategist.outcome().plansPublished, n => n === 1);
  const first = JSON.parse(await readFile(join(dir, "strategist/plan.json"), "utf8"));
  now += 30_000;
  await save({ ...state, tick: 2, inventory: { raw_iron: 3 } });
  await delay(500);
  if (strategist.outcome().plansPublished !== 1 || calls !== 1) throw new Error("Overwrote unacknowledged plan");
  await save({ ...state, tick: 3, appliedPlan: { planId: first.planId, tick: 2, accepted: false, reason: "visit changed" },
    modelOrders: [{ id: "request", status: "retained", workId: "physical", reason: "" }] });
  await until(async () => strategist.outcome().plansPublished, n => n === 2);
  const second = JSON.parse(await readFile(join(dir, "strategist/plan.json"), "utf8"));
  if (second.basisVisit !== 3 || !["request", "physical"].every(id => second.basisWorkIds.includes(id)) ||
      strategist.outcome().plansApplied !== 0) throw new Error("Lost visit, work identities or refusal");
  if (first.planId === second.planId) throw new Error("Expected two distinct published plans");
  await save({ ...state, tick: 3, appliedPlan: { planId: second.planId, tick: 3 } });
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
  if (published.length !== 2 || published.some(row => row.elapsedMs !== 12_000) || published[0].buffer.state !== "empty" ||
      published[0].summary !== (desktop ? "Look for reachable timber." : undefined) ||
      published[1].summary !== undefined || published[1].rationale !== "gather") {
    throw new Error("Published thoughts must prefer summaries, retain rationale fallback, and omit failed calls.");
  }
  now += 30_000;
  await save({ ...state, tick: 5, inventory: { raw_iron: 1 } });
  await until(async () => strategist.outcome().providerErrors, n => n === 2);
  const logged = await until(() => readFile(join(dir, "strategist/events.jsonl"), "utf8"),
    text => text.includes('"event":"plan_invalid"'));
  if (!logged.includes("Invalid tasks.1.result.stock (expected an integer).") || logged.includes("invalid-private-value"))
    throw new Error("Missing sanitized telemetry on rejected task");
  if ((await Bun.file(join(dir, "strategist/plan.json")).json()).planId !== second.planId)
    throw new Error("An invalid count replaced the pending plan");
  const activeTask = { id: "in-progress", kind: "gather_wood", target: "logs", count: 4, source: "model" };
  await save({ ...state, tick: 6, activeTask, appliedPlan: { planId: second.planId, tick: 3 } });
  now += 30_000;
  await until(async () => strategist.outcome().plansPublished, n => n === 3);
  if (!correctionSeen) throw new Error("Missing sanitized feedback on rejected task");
  const preserve = await Bun.file(join(dir, "strategist/plan.json")).json();
  if (preserve.replaceQueue || preserve.tasks.length || preserve.planId === second.planId)
    throw new Error("Continue decision must leave the existing work alone");
  await save({ ...state, tick: 7, appliedPlan: { planId: preserve.planId, tick: 7, accepted: false } });
  now += 30_000;
  await until(async () => strategist.outcome().providerErrors, n => n === 3);
  if ((await Bun.file(join(dir, "strategist/plan.json")).json()).planId !== preserve.planId)
    throw new Error("Empty replacement must not erase a valid plan");
  now += 30_000;
  await until(async () => strategist.outcome().providerErrors, n => n === 4);
  if (strategist.completionReport() !== null || strategist.outcome().plansPublished !== 3)
    throw new Error("A completion declaration must not end a benchmark.");
  await strategist.stop();
  await strategist.stop();
  const result = strategist.outcome();
  if (result.plansApplied !== 1 || result.plansPublished !== 3) throw new Error(JSON.stringify(result));
  if (result.selection.reasoning !== (desktop ? "high" : undefined)) throw new Error("Incorrect recorded reasoning level");
  const customDir = join(root, "custom");
  const customState = { ...state, run: "custom", goal: "custom", inventory: { bread: 2 } };
  await mkdir(join(customDir, "strategist"), { recursive: true });
  const statePath = join(customDir, "strategist/state.json");
  await writeFile(statePath, JSON.stringify(customState));
  const custom = composeMacroStrategist({ model: desktop ? { ...model, reasoning: "high" } : model,
    dir: customDir, goal: "custom", objective: "Collect two loaves", authDirectory: root,
    signal: signal.signal, assertDisplay() {} });
  await custom.start();
  await until(async () => custom.outcome().plansPublished, n => n === 1);
  const report = await Bun.file(join(customDir, "strategist/plan.json")).json();
  if (!report.goalComplete || custom.completionReport() !== null) throw new Error("Unacknowledged completion");
  await writeFile(statePath, JSON.stringify({ ...customState, appliedPlan: { planId: report.planId, tick: 2 } }));
  await custom.stop();
  if (custom.completionReport() !== "Observed the requested food stock.") throw new Error("Missing custom report");
  const unavailable = composeMacroStrategist({ model: { ...model, modelId: "removed", reasoning: "high" },
    dir: join(root, "unavailable"), goal: "diamond", objective: "", authDirectory: root,
    signal: signal.signal, assertDisplay() {} });
  let rejected = false;
  try { await unavailable.start(); } catch { rejected = true; }
  await unavailable.stop();
  if (!rejected || unavailable.outcome().admission !== "unavailable" || unavailable.outcome().requests !== 0)
    throw new Error("An unavailable explicit choice must fail before play");
  console.log("one applied plan, two published plans before errors, repeated stop: counted once; summary, rationale and failed-call cleanup verified");
} finally {
  signal.abort();
  await rm(root, { recursive: true, force: true });
}
