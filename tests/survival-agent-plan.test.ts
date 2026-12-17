import { expect, test } from "bun:test";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { planRevisionSchema } from "../src/shared/plan.ts";
import { PlanTimeline, unseenWork } from "../src/strategist/plan-timeline.ts";

const idle = { life: 1, dimension: "minecraft:overworld", tick: 10, queuedTasks: [], recentReceipts: [] };
const dig = { id: "route-1", source: "model" };
const light = { id: "route-2", source: "model" };

test("an idle reply can't replace a journey it never saw; advancing the same queue isn't a conflict", () => {
  const working = { ...idle, activeTask: dig, queuedTasks: [light] };
  expect(unseenWork(idle, working)).toBe(true);
  expect(unseenWork(working, { ...idle, activeTask: light })).toBe(false);
  expect(unseenWork(idle, { ...idle, activeTask: { id: "loc", source: "local" } })).toBe(false);
  expect(unseenWork(idle, { ...idle, queuedTasks: [dig] })).toBe(true);
});

test("a side trip pauses a queued action; an actual replacement cancels it without inventing success", async () => {
  const dir = await mkdtemp(join(tmpdir(), "plan-"));
  try {
    const log = new PlanTimeline(dir, 1000);
    log.published("route", [{ label: "Cut steps", path: ["Search", "Reach a ledge"] },
      { label: "Place a torch", path: ["Search", "Light the return path"] }]);
    expect(log.observe(idle, 1000)).toBeUndefined();
    const start = { ...idle, appliedPlan: { planId: "route" }, activeTask: dig, queuedTasks: [light] };
    const first = log.observe(start, 1100)!;
    expect(first.nodes.filter(n => n.kind === "stage").map(n => n.status)).toEqual(["active", "active", "planned"]);
    const side = { ...start, tick: 20, activeTask: { id: "lunch", source: "local" }, queuedTasks: [dig, light],
      recentReceipts: [{ id: dig.id, outcome: "replaced" }] };
    expect(log.observe(side, 1200)!.nodes.find(n => n.id === dig.id)?.status).toBe("planned");
    expect(log.observe(start, 1300)).toBeUndefined();
    log.published("fresh", [{ label: "Open a passage", path: ["Search", "New bank"] }]);
    const last = log.observe({ ...idle, tick: 30, appliedPlan: { planId: "fresh" }, activeTask: { id: "fresh-1", source: "model" },
      recentReceipts: [{ id: dig.id, outcome: "replaced" }, { id: dig.id, outcome: "completed" }] }, 1400)!;
    expect(last.nodes.filter(n => n.kind === "step").map(n => n.status)).toEqual(["completed", "cancelled", "active"]);
    expect(last.nodes[0]!.id).toBe(first.nodes[0]!.id);
    expect(log.observe({ ...idle, tick: 31, life: 2 }, 1500)!.nodes).toEqual([]);
    expect(await log.drain()).toBe(true);
    const saved = (await readFile(join(dir, "plan-events.jsonl"), "utf8")).trim().split("\n").map(line => planRevisionSchema.parse(JSON.parse(line)));
    expect(saved.map(rev => rev.atMs)).toEqual([100, 200, 400, 500]);
    expect(saved[0]!.nodes.find(n => n.id === dig.id)!.status).toBe("active");
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("public trees cannot contain cycles, excessive nesting, hidden notes or edges to an action", () => {
  const base = { seq: 1, atMs: 0, life: 1 };
  const step = { id: "step", parentId: null, kind: "step", label: "Start", status: "active" };
  const child = { ...step, id: "other", parentId: "step" };
  for (const nodes of [[step, child], [{ ...step, parentId: "step" }], [{ ...step, memoryNotes: "private" }],
    Array.from({ length: 6 }, (_, i) => ({ ...step, id: `s${i}`, kind: "stage", parentId: i ? `s${i-1}` : null }))]) {
    expect(planRevisionSchema.safeParse({ ...base, nodes }).success).toBe(false);
  }
});
