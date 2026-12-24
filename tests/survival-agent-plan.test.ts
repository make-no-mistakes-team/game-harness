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

test("returning to the same dimension or gaining an unseen alias invalidates a destructive reply", () => {
  const basis = { ...idle, visit: 1, activeTask: dig, modelOrders: [] };
  expect(unseenWork(basis, { ...basis, visit: 3 })).toBe(true);
  expect(unseenWork(basis, { ...basis, modelOrders: [
    { id: "new-1", workId: dig.id, status: "retained", reason: "" },
  ] })).toBe(true);
});

test("shared furnace orders follow the physical pause and settle by their individual receipts", async () => {
  const dir = await mkdtemp(join(tmpdir(), "plan-"));
  try {
    const log = new PlanTimeline(dir, 1000);
    log.published("fire", [{ label: "Three ingots", path: ["Smelt"] }, { label: "Five ingots", path: ["Smelt"] }]);
    const work = { id: "fire-1", source: "model" };
    const modelOrders = [
      { id: "fire-1", status: "waiting", workId: work.id, reason: "" },
      { id: "fire-2", status: "retained", workId: work.id, reason: "" },
    ];
    const start = { ...idle, modelOrders, activeTask: work,
      appliedPlan: { planId: "fire", accepted: true, dispositions: modelOrders } };
    expect(log.observe(start)!.nodes.map(n => n.status)).toEqual(["active", "active", "active"]);
    const paused = { ...idle, tick: 20, modelOrders, queuedTasks: [work],
      recentReceipts: [{ id: work.id, outcome: "interrupted" }] };
    expect(log.observe(paused)!.nodes.map(n => n.status)).toEqual(["planned", "planned", "planned"]);
    const settled = log.observe({ ...idle, tick: 30, modelOrders: [], recentReceipts: [
      { id: "fire-1", outcome: "completed" }, { id: "fire-2", outcome: "partial" },
    ] })!;
    expect(settled.nodes.map(n => n.status)).toEqual(["blocked", "completed", "blocked"]);
    expect(await log.drain()).toBe(true);
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("a refusal does not install orders and a missing receipt does not prove cancellation", async () => {
  const dir = await mkdtemp(join(tmpdir(), "plan-"));
  try {
    const log = new PlanTimeline(dir, 1000);
    const batch = [{ label: "Dig", path: ["Search"] }];
    log.published("route", batch);
    const live = { ...idle, activeTask: dig, modelOrders: [
      { id: dig.id, workId: dig.id, status: "waiting", reason: "" },
    ] };
    log.observe({ ...live, appliedPlan: { planId: "route", accepted: true } });
    log.published("bad", batch);
    expect(log.observe({ ...live, tick: 20, appliedPlan: { planId: "bad", accepted: false },
      recentReceipts: [{ id: "bad-1", outcome: "blocked" }] })).toBeUndefined();
    expect(log.observe({ ...idle, tick: 30, modelOrders: [] })!.nodes).toEqual([]);
    expect(await log.drain()).toBe(true);
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("supersession is visible even while an old physical action is settling", async () => {
  const dir = await mkdtemp(join(tmpdir(), "plan-"));
  try {
    const log = new PlanTimeline(dir, 1000);
    log.published("route", [{ label: "Cut steps", path: ["Search"] }]);
    const live = { ...idle, activeTask: dig };
    log.observe({ ...live, appliedPlan: { planId: "route", accepted: true } });
    log.published("new", [{ label: "Look", path: ["Search"] }]);
    const next = { ...live, tick: 20, modelOrders: [], appliedPlan: { planId: "new", accepted: true, dispositions: [
      { id: "route-1", status: "superseded", workId: dig.id, reason: "" },
      { id: "new-1", status: "satisfied", workId: "", reason: "" },
    ] } };
    const rev = log.observe(next)!;
    expect(rev.nodes.filter(n => n.kind === "step").map(n => n.status)).toEqual(["cancelled", "completed"]);
    expect(rev.nodes.filter(n => n.kind === "stage").map(n => n.status)).toEqual(["completed"]);
    expect(await log.drain()).toBe(true);
  } finally { await rm(dir, { recursive: true, force: true }); }
});
