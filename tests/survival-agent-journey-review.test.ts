import { expect, test } from "bun:test";
import { JourneyReview } from "../src/strategist/journey-review.ts";

function route(second: number, x: number, kind = "explore", target = "surface") {
  return {
    tick: second * 20, life: 1, visit: 1, dimension: "minecraft:overworld", health: 20, food: 16,
    x, y: 73, z: 0, inventory: { oak_log: 3 }, activeTask: { kind, target }, queuedTasks: [],
    environment: { onSurface: true, skyLight: 15, biome: "stony_shore" },
    tools: { stable: true, pickUses: 65 }, combat: { foodCount: 1, rawMeat: 0 },
  };
}

test("a series of new orders and a brief pause do not hide an expensive loop", () => {
  const review = new JourneyReview();
  for (let t = 0; t <= 90; t++) {
    const s = route(t, Math.sin(t / 8) * 15, t === 40 ? "craft" : "explore", "seek:trip " + t);
    review.observe(s);
    review.observe(s);
  }
  const trip = review.assess()!;
  expect(trip.reasons).toContain("large detour for little displacement");
  expect(trip.travelSeconds).toBe(89);
  expect(trip.sampledHorizontalBlocks).toBeGreaterThan(90);
  expect(review.assess(route(90, -14, "navigate", "known return"))).toBeUndefined();
  expect(review.assess(route(90, -14, "cast_portal", "shore"))).toBeUndefined();
  review.observe({ ...route(91, -14), inventory: { oak_log: 4 } });
  expect(review.assess()).toBeUndefined();
});

test("straight travel can still be a long survey without a lead", () => {
  const review = new JourneyReview();
  for (let t = 0; t < 135; t++) review.observe(route(t, t * 3, "explore", "lava"));
  expect(review.assess()?.reasons).toContain("long surface survey without a recent bank or investigation lead");
  review.observe({ ...route(135, 405, "explore", "lava"), nearbyFluids: { stillLavaCount: 7 } });
  expect(review.assess()).toBeUndefined();
  review.observe({ ...route(136, 408, "explore", "lava"), portal: { casting: { ready: false, canPrepare: true } } });
  expect(review.assess()).toBeUndefined();
});

test("a real food gain resolves a warning and unobserved gaps are excluded", () => {
  const review = new JourneyReview();
  for (let t = 0; t <= 80; t++) review.observe(route(t, t * 2, "gather_food"));
  expect(review.assess()?.reasons).toContain("long food search without a recent stock increase");
  review.observe({ ...route(81, 162, "gather_food"), combat: { rawMeat: 2, foodCount: 1 } });
  expect(review.assess()).toBeUndefined();
  for (let t = 82; t < 98; t++) review.observe(route(t, t * 2, "gather_food"));
  expect(review.assess()).toBeUndefined();
  review.observe(route(201, 202, "gather_food"));
  expect(review.assess()).toBeUndefined();
});

test("a previous life or visit cannot throttle the next journey", () => {
  for (const change of [{ life: 2 }, { visit: 2 }, { dimension: "minecraft:the_nether" }]) {
    const review = new JourneyReview();
    for (let t = 0; t <= 90; t++) review.observe(route(t, Math.sin(t / 5) * 12));
    const s = route(90, 0);
    expect(review.assess()).toBeDefined();
    review.reported(s);
    expect(review.due(s.tick + 30)).toBeFalse();
    review.observe({ ...route(91, 0), ...change });
    review.reported(s);
    expect(review.due(s.tick + 30)).toBeTrue();
    expect(review.assess()).toBeUndefined();
  }
});

test("an encounter can recur in another area or visit, but repeated calls nearby are one finding", () => {
  const review = new JourneyReview();
  const heard = { ...route(0, 0), environment: { audioCues: [{ kind: "enderman", dir: "E", proximity: "close" }] } };
  review.observe(heard);
  const first = review.discoveries(heard);
  expect(first).toHaveLength(1);
  expect(review.discoveries(heard)).toEqual(first);
  review.reportedDiscoveries(first);
  expect(review.discoveries({ ...heard, x: 5, tick: 20 * 90 })).toHaveLength(0);
  expect(review.discoveries({ ...heard, x: 75, tick: 20 * 90 })).toHaveLength(1);
  const next = { ...heard, visit: 2, tick: 120 };
  review.observe(next);
  expect(review.discoveries(next)).toHaveLength(1);
});
