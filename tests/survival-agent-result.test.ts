import { expect, test } from "bun:test";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { projectSurvivalResult, SurvivalAgent } from "../src/server/survival-agent.ts";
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
