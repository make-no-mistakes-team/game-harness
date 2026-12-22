import { expect, test } from "bun:test";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { readStrategy } from "../src/agent/strategy-options.ts";
import { applyClosedResult, projectSurvivalResult, SurvivalAgent, survivalArguments } from "../src/server/survival-agent.ts";
const MODEL_IDENTITY = "openai-codex/fixture-strategy-a";

const goal = { status: "won", verification: { verified: true } };
const local = { strategy: "model", model: MODEL_IDENTITY, control: "local" };

test("a verified victory clears the pending model stop only after a successful runner exit", () => {
  const modelStop = { kind: "network", stage: "saving", serverSaved: false, reconnectable: false, hasContext: false } as const;
  const view = { model: MODEL_IDENTITY, strategyOutcome: null, won: null, modelStop };
  const outcome = { ...goal, strategy: { ...local, failureKind: "network", outcome: "no_advice_applied" } };
  applyClosedResult(view, outcome, "model", 1);
  expect(view).toMatchObject({ modelStop, won: false, result: "unverified" });
  applyClosedResult(view, { ...outcome, verification: null }, "model", 0);
  expect(view).toMatchObject({ modelStop, won: false, result: "unverified" });
  applyClosedResult(view, outcome, "model", 0);
  expect(view).toMatchObject({ result: "won", won: true });
  expect(view.modelStop).toBeUndefined();
});

test("legacy outcomes remain readable but legacy desktop launches cannot start a run", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-legacy-"));
  const agent = new SurvivalAgent(root, root);
  try {
    expect(projectSurvivalResult(goal, "deterministic", 0, null)).toEqual({ won: true, strategyOutcome: null, local: false });
    const model = { provider: "openai-codex", modelId: "fixture-strategy-a" };
    for (const raw of [{ strategy: "deterministic" }, { strategy: "deterministic", model }, { model },
      { strategy: "model" }, { strategy: "model", model, rememberWorld: "true" }, { strategy: "model", model, wiki: "yes" }]) {
      const stale = JSON.parse(JSON.stringify({ goal: "diamond", ...raw }));
      expect(() => survivalArguments(stale)).toThrow();
      expect(() => agent.start(stale)).toThrow();
      expect(agent.snapshot().phase).toBe("idle");
    }
  } finally { await agent.close(); await rm(root, { recursive: true, force: true }); }
});

test("world history and Wiki each need their own opt-in for a fresh or continued desktop launch", () => {
  const model = { provider: "openai-codex", modelId: "fixture-strategy-a" };
  for (const continueFrom of [undefined, "2026-11-20T12-00-00.000Z-diamond-abcdef"]) {
    const input = { goal: "diamond", strategy: "model", model, continueFrom } as const;
    const args = ["--strategy", "model", "--model", MODEL_IDENTITY, input.goal];
    if (continueFrom) args.push("--continue-from", continueFrom);
    expect(survivalArguments(input)).toEqual(args);
    expect(survivalArguments({ ...input, rememberWorld: false })).toEqual(args);
    expect(survivalArguments({ ...input, rememberWorld: true })).toEqual([...args, "--remember-world"]);
    expect(survivalArguments({ ...input, wiki: false })).toEqual(args);
    expect(survivalArguments({ ...input, wiki: true })).toEqual([...args, "--wiki"]);
    expect(survivalArguments({ ...input, rememberWorld: true, wiki: true })).toEqual([...args, "--remember-world", "--wiki"]);
  }
});

test("an independently verified local goal survives an unavailable Model account", () => {
  const run = { ...goal, strategy: { ...local, admission: "unavailable", outcome: "provider_unavailable" } };
  expect(projectSurvivalResult(run, "model", 0, MODEL_IDENTITY)).toMatchObject({ won: true, strategyOutcome: "provider_unavailable" });
  expect(projectSurvivalResult({ ...run, verification: null }, "model", 0, MODEL_IDENTITY).won).toBe(false);
  expect(projectSurvivalResult(run, "model", 0, "openai-codex/fixture-strategy-b"))
    .toEqual({ strategyOutcome: null, won: false, local: false });
});

test("an applied strategic decision is not an item pickup or victory", () => {
  const reported = { ...local, admission: "admitted", outcome: "strategy_applied" };
  const run = { status: "interrupted", strategy: { ...reported, plansPublished: 2, plansApplied: 1 } };
  expect(projectSurvivalResult(run, "model", 1, MODEL_IDENTITY)).toMatchObject({ won: false, strategyOutcome: "strategy_applied" });
  expect(projectSurvivalResult({ ...goal, strategy: { ...reported, plansPublished: 1, plansApplied: 0 } },
    "model", 0, MODEL_IDENTITY)).toMatchObject({ won: true, strategyOutcome: null });

});

test("custom reports and continued campaigns cannot earn a verified win", () => {
  const campaign = { ...goal, goal: "beat_game", strategy: local, claimScope: "fresh-attempt",
    verification: { verified: true, scope: "fresh-attempt", endEntered: true, dragonKilled: true, dragonKills: 1 },
    world: { fresh: true }, progress: { won: true, end_visited: true, credits_seen: true } };
  const win = (changes: object) => projectSurvivalResult({ ...campaign, ...changes }, "model", 0, MODEL_IDENTITY).won;
  expect(win({})).toBe(true);
  expect(win({ world: { fresh: false } })).toBe(false);
  expect(win({ claimScope: "continuation-chain" })).toBe(false);
  expect(win({ campaignProof: false })).toBe(false);
  expect(win({ benchmark: { practice: true } })).toBe(false);
  expect(win({ verification: { ...campaign.verification, dragonKills: 0 } })).toBe(false);
  expect(win({ verification: { ...campaign.verification, endEntered: false } })).toBe(false);
  expect(win({ progress: { ...campaign.progress, credits_seen: false } })).toBe(false);
  expect(win({ goal: "custom", completionReport: { completed: true } })).toBe(false);
  expect(win({ goal: "custom", status: "unverified" })).toBe(false);
});

test("custom desktop goals stay one CLI argument through model selection and continuation", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-objective-"));
  const agent = new SurvivalAgent(root, root);
  try {
    const model = { provider: "openai-codex", modelId: "fixture-strategy-a", reasoning: "high" } as const;
    const input = { goal: "custom", strategy: "model", model, objective: "Gather flint & steel; leave 'camp' intact.",
      continueFrom: "2026-11-20T12-00-00.000Z-custom-abcdef" } as const;
    for (const task of [input.objective, "--parallel-world", "--diagnostic-reveal-ores", "--diagnostic-order", "--remember-world",
        "--reconnect-from", "--wiki"]) {
      expect(readStrategy(survivalArguments({ ...input, objective: task }))).toEqual({
        game: ["custom", "--continue-from", input.continueFrom], model: { strategy: "model", model, task },
      });
    }
    expect(() => agent.start({ ...input, objective: "first\nsecond" })).toThrow("one line");
    expect(() => agent.start({ ...input, goal: "beat_game" })).toThrow("Only custom");
    expect(agent.start(input)).toMatchObject({ goal: "custom", objective: input.objective, phase: "starting" });
    await agent.close();
    expect(agent.snapshot()).toMatchObject({ objective: input.objective, phase: "ended" });
  } finally { await agent.close(); await rm(root, { recursive: true, force: true }); }
});

test("the desktop keeps explicit reasoning separate from the model identity across startup and shutdown", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-selection-"));
  const agent = new SurvivalAgent(root, root);
  try {
    const model = { provider: "openai-codex", modelId: "fixture-strategy-a", reasoning: "high" } as const;
    const snapshot = agent.start({ goal: "diamond", strategy: "model", model,
      continueFrom: "2026-11-20T12-00-00.000Z-diamond-abcdef" });
    expect(snapshot).toMatchObject({ model: MODEL_IDENTITY, reasoning: "high", phase: "starting" });
    await agent.close();
    expect(agent.snapshot()).toMatchObject({ model: MODEL_IDENTITY, reasoning: "high", phase: "ended" });
  } finally { await rm(root, { recursive: true, force: true }); }
});
