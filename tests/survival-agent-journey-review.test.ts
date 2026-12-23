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

test("a treeless trip notices planks, rails and containers without chasing a whole settlement", () => {
  const review = new JourneyReview();
  const trip = { ...route(0, 0, "gather_wood", "logs"), inventory: {},
    environment: { rememberedLogs: 0, sightRangeBlocks: 150 } };
  const seen = (kind: string, dist: number, ageTicks: number) => ({ kind, x: dist, y: 73, z: 0, dist, ageTicks });
  const state = { ...trip, travelLeads: { nearest: [seen("planks", 84, 3), seen("rail", 120, 85),
    seen("chest", 49, 200), seen("building_clue", 15, 1), seen("rail", 97, 150)] } };
  expect(review.discoveries({ ...state, inventory: { birch_log: 1 } })).toEqual([]);
  expect(review.discoveries({ ...state, activeTask: { kind: "navigate", target: "bank" } })).toEqual([]);
  const found = review.discoveries(state);
  expect(found.map(f => f.kind)).toEqual(["planks", "rail", "chest"]);
  review.reportedDiscoveries(found);
  expect(review.discoveries(state)).toEqual([]);
});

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

test("return decisions see previously crossed ground and failed probes beyond the short travel window", () => {
  const review = new JourneyReview();
  const nether = (t: number, x: number) => ({...route(t,x), dimension: "minecraft:the_nether"});
  review.observe(nether(0, -17));
  review.observe(nether(1, -1));
  const blocked = {...nether(2, 15), recentReceipts: [
    {kind:"explore", tick:40, id:"wall", outcome:"partial", detail:"no opening"},
  ]};
  review.observe(blocked);
  review.observe(blocked);
  for (let t = 3; t <= 210; t++) review.observe(nether(t, -17));
  const returning = {...nether(210, -17), activeTask:{kind:"navigate", target:"last_opening", pos:[-1,67,0]}};
  const view = review.coverage(returning)!;
  expect(view.walked.E).toEqual([16]);
  expect(view.walked.W).toEqual([16]);
  expect(view.walked.N).toBeUndefined();
  expect(view.recentPartialSearches).toEqual([{tick:40, x:15, y:73, z:0, result:"no opening"}]);
  expect(view.secondsSinceNewSector).toBe(208);
  const next = {...nether(230, 0), visit:2, recentReceipts:blocked.recentReceipts};
  review.observe(next);
  expect(review.coverage(next)).toMatchObject({sectorsVisited:1, recentPartialSearches:[], secondsSinceNewSector:0});
  review.observe(route(231, 0));
  expect(review.coverage(route(231, 0))).toBeUndefined();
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

for (const target of ["blaze", "enderman"]) test(`${target} entering pursuit range and a later reacquisition each earn one review`, () => {
  const review = new JourneyReview();
  function report(second: number, distance?: number) {
    const state = { ...route(second, 20, "explore", "seek:passage"),
      targets: distance === undefined ? [] : [{ target, distance }] };
    review.observe(state);
    const found = review.discoveries(state);
    review.reportedDiscoveries(found);
    return found.length;
  }
  expect(report(0, 40)).toBe(1);
  expect(report(8, 29)).toBe(0);
  expect(report(10, 10)).toBe(1);
  expect(report(13, 30)).toBe(0);
  expect(report(15, 24)).toBe(0);
  expect(report(19)).toBe(0);
  expect(report(23, 8)).toBe(0);
  expect(report(95, 10)).toBe(0);
  expect(report(100)).toBe(0);
  expect(report(101, 9)).toBe(0);
  expect(report(105)).toBe(0);
  expect(report(150, 15)).toBe(1);
  expect(report(160, 9)).toBe(0);
});

test("calm sightings and equipped bartering get one review each without a ranged or sound target", () => {
  const review = new JourneyReview();
  function report(second: number, distance?: number, equipped = false) {
    const state = { ...route(second, 30, "explore", "seek:passage"), dimension: "minecraft:the_nether",
      environment: { calmEnderman: distance === undefined ? undefined : { distance, x: 25, y: 62, z: 0 },
        nearbyPiglins: [{ equippedToTrade: equipped, distance: 7 }] }, targets: [] };
    review.observe(state);
    const found = review.discoveries(state);
    review.reportedDiscoveries(found);
    return found.map(f => f.kind);
  }
  expect(report(0)).toEqual([]);
  expect(report(1, 45)).toEqual(["enderman"]);
  expect(report(12, 10)).toEqual(["enderman"]);
  expect(report(14, 8, true)).toEqual(["barter"]);
  expect(report(51, 10, true)).toEqual([]);
  expect(report(52)).toEqual([]);
  expect(report(55, 9, true)).toEqual([]);
  expect(report(60)).toEqual([]);
  expect(report(82, 10, true)).toEqual(["barter", "enderman"]);
});

test("a local hoglin matters to a short-stocked expedition but cannot keep renewing the decision", () => {
  const review = new JourneyReview();
  const here = { ...route(0, 0), dimension: "minecraft:the_nether", targets: [{ target: "hoglin", distance: 18 }] };
  review.observe(here);
  expect(review.discoveries({ ...here, combat: { foodCount: 6, rawMeat: 1 } })).toHaveLength(0);
  expect(review.discoveries({ ...here, targets: [{ target: "hoglin", distance: 33 }] })).toHaveLength(0);
  const found = review.discoveries(here);
  expect(found.map(f => f.kind)).toEqual(["hoglin"]);
  review.reportedDiscoveries(found);
  expect(review.discoveries({ ...here, tick: 40 })).toHaveLength(0);
});

test("a new span above a known support can change the approach without polling each brick", () => {
  const review = new JourneyReview();
  function report(t: number, y: number, age = 1) {
    const state = { ...route(t, 2), dimension: "minecraft:the_nether", y: 42, environment: { sightRangeBlocks: 184 },
      travelLeads: { nearest: [{ kind: "nether_fortress_clue", x: 8, y: 41, z: 2, dist: 7, ageTicks: 1 }],
        masonry: { highest: { x: 10, y, z: 3, ageTicks: age } } } };
    review.observe(state);
    const fresh = review.discoveries(state);
    review.reportedDiscoveries(fresh);
    return fresh.map(f => f.kind);
  }
  expect(report(1, 44)).toEqual(["nether_fortress_clue"]);
  expect(report(12, 72, 500)).toEqual([]);
  expect(report(15, 72)).toEqual(["upper_masonry"]);
  expect(report(22, 73)).toEqual([]);
  expect(report(68, 74)).toEqual([]);
});

test("a fresh distant fortress clue gets an arrival review without polling along the wall", () => {
  const review = new JourneyReview();
  function report(second: number, x: number, dist: number, ageTicks: number) {
    const state = { ...route(second, x - dist), environment: { sightRangeBlocks: 120 },
      travelLeads: { nearest: [{ kind: "nether_fortress_clue", x, y: 73, z: 0, dist, ageTicks }] } };
    review.observe(state);
    const found = review.discoveries(state);
    review.reportedDiscoveries(found);
    return found.length;
  }
  expect(report(0, 140, 140, 0)).toBe(0);
  expect(report(8, 140, 100, 800)).toBe(0);
  expect(report(10, 140, 96, 7)).toBe(1);
  expect(report(15, 139, 75, 4)).toBe(0);
  expect(report(20, 138, 53, 12)).toBe(1);
  for (let i = 1; i <= 20; i++) expect(report(20 + 4 * i, 138 + i * 6, 24, 6)).toBe(0);
  expect(report(101, 260, 57, 7)).toBe(0);
  expect(report(102, 260, 48, 7)).toBe(0);
  expect(report(106, 321, 99, 14)).toBe(1);
  expect(report(118, 321, 45, 50)).toBe(1);
  expect(report(125, 320, 39, 20)).toBe(0);
});
