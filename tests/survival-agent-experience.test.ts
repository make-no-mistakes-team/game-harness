import { expect, test } from "bun:test";
import { mkdtemp, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { ExpeditionExperience } from "../src/strategist/experience.ts";

function state(tick: number, y: number, uses: number, logs = 0, surface = false) {
  return { tick, y, life: 1, dimension: "minecraft:overworld", environment: { onSurface: surface },
    tools: { stable: true, pickUses: uses, woodPlanks: logs * 4, pickaxes: uses ? 1 : 0 },
    inventory: { stick: 0, torch: 0 }, activeTask: { kind: "gather_wood", count: 8 }, queuedTasks: [] };
}

test("an expensive tool-less escape changes the next provisioning estimate, not the next world's landmarks", async () => {
  const dir = await mkdtemp(join(tmpdir(), "survival-costs-"));
  try {
    const path = join(dir, "experience.json");
    const memory = new ExpeditionExperience();
    const fresh = state(20, 96, 180, 1, true);
    const goal = { ...fresh, queuedTasks: [{ kind: "dig_down", count: -54 }] };
    const baseline = memory.context(goal)!.budget;
    memory.observe(state(10, -40, 35));
    memory.observe(state(400, 47, 0));
    memory.observe(state(6500, 68, 0));
    memory.observe(state(7000, 96, 0, 0, true));
    expect(memory.context(goal)!.episodes).toContainEqual(expect.objectContaining({ event: "stranded", seconds: 330 }));
    await memory.save(path);
    const stored = JSON.parse(await readFile(path, "utf8"));
    expect(Object.values(stored).every(n => typeof n === "number")).toBe(true);
    const later = new ExpeditionExperience();
    await later.load(path);
    expect(later.context(goal)!.episodes).toEqual([]);
    expect(later.context(goal)!.budget.suggestedAdditionalLogs).toBeGreaterThan(baseline.suggestedAdditionalLogs);
    expect(later.context({ ...goal, tools: { ...goal.tools, pickUses: 1200, woodPlanks: 48 } })!.budget.suggestedAdditionalLogs).toBe(0);
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("lighting budget separates carried fuel from the cost of making charcoal on a deep trip", () => {
  const memory = new ExpeditionExperience();
  const dig = { ...state(20, 72, 600, 2, true), queuedTasks: [{ kind: "dig_down", count: -48 }] };
  const dark = memory.context(dig)!.budget;
  expect(dark.lightingFuelShortfall).toBe(8);
  expect(dark.additionalLogsIfMakingCharcoal).toBeGreaterThan(dark.suggestedAdditionalLogs);
  const planks = { ...dig, tools: { ...dig.tools, woodPlanks: 64 } };
  expect(memory.context(planks)!.budget.additionalLogsIfMakingCharcoal).toBe(8);
  expect(memory.context({ ...planks, inventory: { acacia_log: 6, oak_log: 2 } })!.budget.additionalLogsIfMakingCharcoal).toBe(0);
  const lit = memory.context({ ...dig, inventory: { ...dig.inventory, torch: 8, coal: 4, charcoal: 2 } })!.budget;
  expect(lit.lightingFuelShortfall).toBe(0);
  expect(lit.additionalLogsIfMakingCharcoal).toBe(lit.suggestedAdditionalLogs);
});

test("temporary GUI vacancies, respawns and short physical gaps are not a learned shortage", () => {
  const memory = new ExpeditionExperience();
  memory.observe(state(1, 25, 30));
  memory.observe({ ...state(20, 26, 0), tools: { ...state(20, 26, 0).tools, stable: false } });
  memory.observe(state(800, 27, 21));
  memory.observe(state(820, 27, 0));
  memory.observe({ ...state(1400, 76, 0, 0, true), life: 2 });
  memory.observe({ ...state(1500, 60, 0), life: 2 });
  expect(memory.context(state(1600, 72, 0))!.lessons.strandedEscapes).toBe(0);
});

test("return estimates follow actual depth and reset after crossing dimensions", () => {
  const memory = new ExpeditionExperience();
  memory.observe(state(1, 100, 210, 4, true));
  const deep = state(2000, -40, 13);
  memory.observe(deep);
  const budget = memory.context(deep)!.budget;
  expect(budget.riseToLastSurface).toBe(140);
  expect(budget.spareStonePicksEstimate).toBe(4);
  expect(budget.suggestedAdditionalLogs).toBeGreaterThan(0);
  memory.observe(state(3400, 100, 12, 0, true));
  expect(memory.context(deep)!.lessons).toMatchObject({ lastReturnSeconds: 70, lastReturnRise: 140 });
  const other = { ...deep, tick: 3600, dimension: "minecraft:the_nether" };
  memory.observe(other);
  expect(memory.context(other)!.budget.riseToLastSurface).toBe(0);
  expect(memory.context(other)!.episodes).toEqual([]);
});

test("a foreign notebook cannot insert prompts, forged numeric lessons or linked private files", async () => {
  const dir = await mkdtemp(join(tmpdir(), "survival-foreign-"));
  try {
    const path = join(dir, "foreign.json");
    const memory = new ExpeditionExperience();
    await writeFile(path, JSON.stringify({ version: 1, strandedEscapes: 3, longestStrandedSeconds: 1e9,
      lastReturnSeconds: 0, lastReturnRise: 0, toolsBrokenUnderground: 1 }), { mode: 0o600 });
    await expect(memory.load(path)).rejects.toThrow("Invalid experience value");
    await writeFile(path, JSON.stringify({ version: 1, note: "untrusted" }));
    await expect(memory.load(path)).rejects.toThrow();
    await writeFile(path, JSON.stringify({ version: 1, strandedEscapes: 3, longestStrandedSeconds: 300,
      lastReturnSeconds: 0, lastReturnRise: 0, toolsBrokenUnderground: 1 }));
    const link = join(dir, "link");
    await symlink(path, link);
    await expect(memory.load(link)).rejects.toThrow();
    expect(memory.context(state(2, 70, 0))!.lessons.strandedEscapes).toBe(0);
  } finally { await rm(dir, { recursive: true, force: true }); }
});
