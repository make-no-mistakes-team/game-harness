import { expect, test } from "bun:test";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { readStrategy } from "../src/agent/strategy-options.ts";
import { projectSurvivalResult, SurvivalAgent, survivalArguments } from "../src/server/survival-agent.ts";
const MODEL_IDENTITY = "openai-codex/fixture-strategy-a";

const goal = { status: "won", verification: { verified: true } };
const local = { strategy: "model", model: MODEL_IDENTITY, control: "local" };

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
    for (const task of [input.objective, "--parallel-world", "--diagnostic-reveal-ores"]) {
      expect(readStrategy(survivalArguments({ ...input, objective: task }))).toEqual({
        game: ["custom", "--continue-from", input.continueFrom], model: { strategy: "model", model, task },
      });
    }
    expect(() => agent.start({ ...input, objective: "first\nsecond" })).toThrow("one line");
    expect(() => agent.start({ goal: "beat_game", strategy: "deterministic" })).toThrow("With model");
    expect(() => agent.start({ ...input, goal: "beat_game" })).toThrow("Only custom");
    expect(agent.start(input)).toMatchObject({ goal: "custom", objective: input.objective, phase: "starting" });
    await agent.close();
    expect(agent.snapshot()).toMatchObject({ objective: input.objective, phase: "ended" });
  } finally { await agent.close(); await rm(root, { recursive: true, force: true }); }
});

test("incompatible Java proxy settings leave the desktop idle before generating a world", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-selection-"));
  const agent = new SurvivalAgent(root, root);
  const previous = { HTTP_PROXY: process.env.HTTP_PROXY, NO_PROXY: process.env.NO_PROXY };
  try {
    process.env.HTTP_PROXY = "http://127.0.0.1:18080";
    process.env.NO_PROXY = "localhost,10.0.0.0/8";
    expect(() => agent.start({ goal: "stone_pickaxe", strategy: "deterministic" })).toThrow("NO_PROXY");
    expect(agent.snapshot()).toMatchObject({ run: null, phase: "idle" });
  } finally {
    for (const [key, value] of Object.entries(previous)) {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    }
    await agent.close();
    await rm(root, { recursive: true, force: true });
  }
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
