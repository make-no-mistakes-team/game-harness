import { expect, test } from "bun:test";
import { goalMilestones, goalSignal } from "../src/agent/run.ts";

const base = { alive: true as const, won: false, tick: 20, goal: "nether_portal", status: "exploring",
  x: 0, y: 67, z: 0, health: 20, inventory: {} };

test("portal arrival is progress, not the end of a campaign", () => {
  const seen = new Map<string, number>();
  const nether = { ...base, goal: "beat_game" as const, won: true, dimension: "minecraft:the_nether",
    ignited: true, frame_blocks: 10, inventory: { "minecraft:beat_game": 1 } };
  expect(goalMilestones("beat_game", nether, seen)).toMatchObject({ portalFrame: 10, netherEntered: 1 });
  expect(goalSignal("beat_game", nether)).toBeNull();
  const end = { ...nether, dimension: "minecraft:the_end", end_visited: true };
  expect(goalMilestones("beat_game", end, seen)).toEqual({ endVisited: 1 });
  expect(goalSignal("beat_game", end)).toBeNull();
  expect(goalSignal("beat_game", { ...end, credits_seen: true })).toBe("won");
  expect(goalSignal("beat_game", { ...end, credits_seen: true, won: false })).toBeNull();
});

test("only custom can stop on the model's completion signal, without claiming a win", () => {
  const custom = { ...base, goal: "custom" as const, inventory: { "minecraft:custom": 1, "minecraft:diamond": 1 } };
  expect(goalSignal("custom", custom)).toBeNull();
  expect(goalSignal("custom", { ...custom, won: true })).toBeNull();
  expect(goalSignal("custom", { ...custom, custom_complete: true })).toBe("unverified");
  expect(goalSignal("diamond", { ...custom, goal: "diamond", custom_complete: true })).toBeNull();
  expect(goalSignal("diamond", { ...custom, goal: "diamond", won: true })).toBe("won");
  expect(goalMilestones("custom", custom, new Map())).toEqual({});
});

test("water, shield and equipped armor are new progress after the empty bucket", () => {
  const seen = new Map<string, number>();
  const observe = (inventory: Record<string, number>, armor_points: number) =>
    goalMilestones("nether_portal", { ...base, inventory, armor_points }, seen);
  expect(observe({ "minecraft:bucket": 1 }, 0)).toEqual({ bucket: 1 });
  expect(observe({ "minecraft:water_bucket": 1, "minecraft:shield": 1 }, 2))
    .toEqual({ waterBucket: 1, shield: 1, armor: 2 });
  expect(observe({ "minecraft:bucket": 1 }, 0)).toEqual({});
  expect(observe({ "minecraft:water_bucket": 1 }, 2)).toEqual({});
  expect(observe({}, 4)).toEqual({ armor: 4 });
});

test("new staircase depths count once; a fall, sideways motion and revisiting stairs do not", () => {
  const seen = new Map<string, number>();
  const descend = (y: number, status: string) => goalMilestones("nether_portal", { ...base, status, y }, seen);
  const descent = "descending to y=-54 for lava";
  expect(descend(66, descent)).toEqual({});
  expect(descend(55, "surfacing for air")).toEqual({});
  expect(descend(55, descent)).toEqual({ minedDepthY: 48 });
  expect(descend(53, descent)).toEqual({});
  expect(descend(66, "climbing out of pit")).toEqual({});
  expect(descend(55, descent)).toEqual({});
  expect(descend(-4, "digging staircase to y=-54")).toEqual({ minedDepthY: -8 });
});
