import { expect, test } from "bun:test";
import type { PlanNode, PlanRevision } from "../../src/shared/plan.ts";
import { planRows } from "./plan-view.ts";

function node(id: string, parentId: string | null, kind: PlanNode["kind"], status: PlanNode["status"]): PlanNode {
  return { id, parentId, kind, status, label: id };
}

const plan: PlanRevision = {
  seq: 1, life: 1, atMs: 200,
  nodes: [
    node("Camp", null, "stage", "active"),
    node("Tools", "Camp", "stage", "active"),
    node("Axe", "Tools", "step", "active"),
    node("Explore", null, "stage", "planned"),
    node("Climb", "Explore", "step", "planned"),
    node("Food", "Camp", "step", "planned"),
    node("Pick", "Tools", "step", "planned"),
  ],
};

test("queue interleaving does not put steps under the wrong stage or cut off the next fork", () => {
  const rows = planRows(plan, undefined, new Set());
  expect(rows.map(r => [r.node.label, r.guides, r.span])).toEqual([
    ["Camp", [], 4], ["Tools", ["fork"], 2], ["Axe", ["through", "fork"], 1],
    ["Pick", ["through", "end"], 1], ["Food", ["end"], 1], ["Explore", [], 1], ["Climb", ["end"], 1],
  ]);
  expect(rows.some(r => r.change)).toBe(false);
});

test("folding one branch preserves its siblings and closes only its own connections", () => {
  const rows = planRows(plan, undefined, new Set(["Tools"]));
  expect(rows.map(r => r.node.label)).toEqual(["Camp", "Tools", "Food", "Explore", "Climb"]);
  expect(rows[0]?.span).toBe(2);
  expect(rows[1]?.expanded).toBe(false);
  expect(rows[2]?.guides).toEqual(["end"]);
});

test("diffs follow IDs, not matching labels or positions, and do not claim absent orders were cancelled", () => {
  const next = { ...plan, seq: 2, nodes: [
    node("Camp", null, "stage", "blocked"),
    node("Food", "Camp", "step", "cancelled"),
    { ...node("new", "Camp", "step", "planned"), label: "Food" },
    node("Pick", "Camp", "step", "planned"),
  ] };
  const rows = planRows(next, plan, new Set());
  expect(rows.map(r => [r.node.label, r.node.status, r.change])).toEqual([
    ["Camp", "blocked", "Was active"], ["Food", "cancelled", "Was planned"],
    ["Food", "planned", "Added"], ["Pick", "planned", "Moved"],
  ]);
  expect(planRows({ ...next, life: 2 }, plan, new Set()).some(r => r.change)).toBe(false);
  expect(planRows({ ...next, nodes: [] }, plan, new Set())).toEqual([]);
});
