import { expect, test } from "bun:test";
import { decideLanExit, modelDecision, projectSurvivalResult, remainingLanRequests } from "../src/server/survival-agent.ts";
const MODEL_IDENTITY = "openai-codex/fixture-strategy-a";

test("LAN exit asks only when needed and a remembered choice applies on the next departure", async () => {
  const controls = new AbortController();
  const pending = Promise.withResolvers<{ id: string; choice: "continue"; remember: boolean }>();
  const saved: string[] = [];
  let asked = 0;
  let settled = false;
  const remember = async (choice: string) => { saved.push(choice); };
  const first = decideLanExit("ask", controls.signal, () => { asked++; return pending.promise; }, remember)
    .then(result => { settled = true; return result; });
  await Promise.resolve();
  expect(settled).toBe(false);
  pending.resolve({ id: "choice", choice: "continue", remember: true });
  const choice = await first;
  expect(choice).toEqual({ proceed: true, policy: "continue" });
  expect(saved).toEqual(["continue"]);
  const ask = async () => { asked++; return null; };
  expect(await decideLanExit(choice.policy, controls.signal, ask, remember)).toEqual({ proceed: true, policy: "continue" });
  expect(await decideLanExit("end", controls.signal, ask, remember)).toEqual({ proceed: false, policy: "end" });
  expect(asked).toBe(1);
  const cancelled = await decideLanExit("ask", controls.signal, async () => {
    controls.abort();
    return { id: "late", choice: "continue", remember: true };
  }, remember);
  expect(cancelled).toEqual({ proceed: false, policy: "ask" });
  expect(saved).toEqual(["continue"]);
});

test("LAN reconnects spend the original model budget only after a matching clean drain", () => {
  const run = (requests: number, drain = "closed", model = MODEL_IDENTITY) => ({ strategy: { model, requests, drain } });
  expect(remainingLanRequests(8, MODEL_IDENTITY, run(5))).toBe(3);
  expect(remainingLanRequests(3, MODEL_IDENTITY, run(3))).toBe(0);
  expect(remainingLanRequests(3, MODEL_IDENTITY, run(8))).toBeNull();
  expect(remainingLanRequests(3, MODEL_IDENTITY, run(1, "failed"))).toBeNull();
  expect(remainingLanRequests(3, MODEL_IDENTITY, run(1, "closed", "other/model"))).toBeNull();
});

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

test("model summaries and application receipts belong to the same run and goal revision", () => {
  const run = "owned-run", id = crypto.randomUUID();
  const plan = { run, goal: "diamond", goalRevision: 2, planId: id, tasks: [{ kind: "mine_ore" }],
    rationale: "Mine iron to upgrade the pickaxe.", thinking: "private", provider: { content: "private" } };
  const progress = { goal: "diamond", goalRevision: 2, appliedPlanId: id };
  expect(modelDecision(plan, null, run, "diamond", 2)).toEqual({ summary: plan.rationale, applied: false });
  expect(modelDecision(plan, progress, run, "diamond", 2)).toEqual({ summary: plan.rationale, applied: true });
  expect(modelDecision(plan, { ...progress, appliedPlanId: crypto.randomUUID() }, run, "diamond", 2)?.applied).toBe(false);
  expect(modelDecision(plan, progress, "later-run", "diamond", 2)).toBeUndefined();
  expect(modelDecision(plan, progress, run, "diamond", 0)).toBeUndefined();
  expect(modelDecision(plan, progress, run, "iron_pickaxe", 2)).toBeUndefined();
  expect(modelDecision({ ...plan, rationale: "  " }, progress, run, "diamond", 2)).toBeUndefined();
  expect(modelDecision({ ...plan, rationale: "Find ore. ".repeat(60) }, progress, run, "diamond", 2)?.summary.length).toBeLessThanOrEqual(200);
});
