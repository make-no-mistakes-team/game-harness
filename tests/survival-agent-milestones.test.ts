import { expect, test } from "bun:test";
import { goalMilestones } from "../src/agent/run.ts";

const base = { alive: true as const, won: false, tick: 20, goal: "nether_portal", status: "exploring",
  x: 0, y: 67, z: 0, health: 20, inventory: {} };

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
