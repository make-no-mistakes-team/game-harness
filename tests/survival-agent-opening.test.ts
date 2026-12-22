import { expect, test } from "bun:test";
import { z } from "zod";
import { bindContinuation, parseContinuation, transferPhase, continuationTool, openingTool } from "../src/strategist/opening.ts";

const nether = "minecraft:the_nether", home = "minecraft:overworld";
const offer = parseContinuation({ armor: 8, meals: 8, leaveNether: "if_short", enterPrepared: true,
  logs: 0, surface: 24, underground: 0, onMasonry: "none", nether: 18, netherFooting: 0, sleep: true })!;
const start = { tick: 18, life: 1, visit: 1, dimension: nether, canStart: true, food: 20, health: 20,
  activeTask: null, queuedTasks: [], inventory: {}, combat: { armor: 0, foodCount: 6 },
  environment: { portalStep: true, openPassage: true } };
const job = "decision-1";
const crossing = { job, from: nether, tick: start.tick };
const arrived = { ...start, tick: 132, visit: 2, dimension: home, status: "", environment: {
  onSurface: true, portalStep: true, canSleepNow: true, portableRest: true },
  recentReceipts: [{ id: job, outcome: "completed", tick: 120 }] };

test("model choices bind to actual equipment, dimension and a witnessed adjacent portal", () => {
  expect(bindContinuation(offer, start, false)?.tasks).toMatchObject([{ kind: "interact_block", target: "nether_portal" }]);
  expect(bindContinuation({ ...offer, leaveNether: "never" }, start, false)).toBeUndefined();
  const ready = { ...start, combat: { armor: 8, foodCount: 8 } };
  expect(bindContinuation(offer, ready, false)?.tasks).toMatchObject([{ kind: "explore", target: "seek:Open passages", count: 18 }]);
  expect(bindContinuation(offer, { ...ready, dimension: home }, false)?.tasks[0]?.kind).toBe("interact_block");
  expect(bindContinuation(offer, { ...ready, environment: { portalStep: true } }, false)).toBeUndefined();
  for (const patch of [{ tick: 121 }, { life: 2 }, { visit: 2 }, { dimension: "minecraft:the_end" },
      { environment: {} }, { queuedTasks: [{}] }, { activeTask: { source: "fast" } }, { combat: {} },
      { health: 5 }, { canStart: false }])
    expect(bindContinuation(offer, { ...start, ...patch }, false)).toBeUndefined();
  for (const patch of [{ nether: 100 }, { armor: -1 }, { leaveNether: "sometimes" }, { attack: true }])
    expect(parseContinuation({ ...offer, ...patch })).toBeUndefined();
});

test("a narrow passage requires a witnessed exit, an explicit budget and the right dimension", () => {
  const tunnel = { ...start, dimension: home, environment: { onSurface: false, passageStep: true } };
  const permission = { ...offer, underground: 12 as const };
  expect(bindContinuation(offer, tunnel, false)).toBeUndefined();
  expect(bindContinuation(permission, tunnel, false)?.tasks).toMatchObject([
    { kind: "explore", target: "seek:Nearby exits", count: 12, x: null, y: null, z: null },
  ]);
  expect(bindContinuation(permission, { ...tunnel, environment: { onSurface: false } }, false)).toBeUndefined();
  const corridor = { ...tunnel, dimension: nether };
  expect(bindContinuation(permission, corridor, false)).toBeUndefined();
  expect(bindContinuation(permission, { ...corridor, combat: { armor: 8, foodCount: 8 } }, false)?.tasks[0])
    .toMatchObject({ target: "seek:Nearby exits", count: 18 });
});

test("only the live gate order and its confirmed transfer retain a second grant", () => {
  const standing = { ...start, openingContact: true, recentReceipts: [], activeTask: { source: "model", id: job } };
  expect(transferPhase(crossing, standing)).toBe("entering");
  for (const patch of [{ tick: 139 }, { openingContact: false }, { combat: { visibleThreatCount: 1 } }, { activeTask: null }])
    expect(transferPhase(crossing, { ...standing, ...patch })).toBeUndefined();
  expect(transferPhase(crossing, arrived)).toEqual({ landedAt: 120 });
  for (const patch of [{ life: 2 }, { tick: 241 }, { visit: 3 }, { dimension: nether }, { recentReceipts: [] },
      { recentReceipts: [{ id: job, outcome: "replaced", tick: 120 }] },
      { recentReceipts: [{ id: "different", outcome: "completed", tick: 120 }] }])
    expect(transferPhase(crossing, { ...arrived, ...patch })).toBeUndefined();
  expect(bindContinuation(offer, arrived, true)?.tasks).toMatchObject([{ kind: "sleep", target: "portable" }]);
  const noBed = { ...arrived, combat: { armor: 10, foodCount: 12 }, environment: { ...arrived.environment, portableRest: false } };
  expect(bindContinuation(offer, noBed, true)?.tasks).toMatchObject([{ kind: "explore", target: "surface" }]);
  expect(bindContinuation({ ...offer, surface: 0 }, noBed, true)).toBeUndefined();
  expect(bindContinuation(offer, { ...arrived, canStart: false }, true)).toBeUndefined();
});

test("the optional masonry search belongs only to the authorized Overworld exit walk", () => {
  const ready = { ...start, dimension: home, environment: { onSurface: false, passageStep: true } };
  const grant = { ...offer, underground: 16 as const, onMasonry: "portal_room" as const };
  expect(bindContinuation(grant, ready, false)?.tasks).toMatchObject([
    { kind: "explore", target: "seek:Nearby exits", dependsOnPrevious: false },
    { kind: "search_rooms", target: "portal_room", dependsOnPrevious: true, count: 1, x: null, y: null, z: null },
  ]);
  expect(parseContinuation({ ...grant, onMasonry: "portal_room:entrance" })).toBeUndefined();
  const roof = parseContinuation({ ...grant, onMasonry: "portal_room_roof" })!;
  const probe = parseContinuation({ ...grant, onMasonry: "portal_room_probe" })!;
  expect(bindContinuation(probe, ready, false)?.tasks[1]).toMatchObject({
    kind: "search_rooms", target: "portal_room:probe", count: 1, dependsOnPrevious: true,
  });
  expect(bindContinuation(roof, ready, false)?.tasks[1]).toMatchObject({
    kind: "search_rooms", target: "portal_room:roof", dependsOnPrevious: true, count: 1,
  });
  expect(bindContinuation(roof, { ...ready, dimension: nether, combat: { armor: 9, foodCount: 9 } }, false)?.tasks).toHaveLength(1);
  expect(bindContinuation(roof, { ...ready, visit: 3 }, false)).toBeUndefined();
  expect(bindContinuation(roof, { ...ready, health: 9 }, false)).toBeUndefined();
  expect(bindContinuation(roof, { ...ready, life: 2 }, false)).toBeUndefined();
  expect(bindContinuation({ ...grant, underground: 0 }, ready, false)).toBeUndefined();
  expect(bindContinuation(grant, { ...ready, dimension: nether, combat: { armor: 9, foodCount: 9 } }, false)?.tasks).toHaveLength(1);
  expect(bindContinuation(grant, { ...ready, environment: { onSurface: true, passageStep: true } }, false)?.tasks).toHaveLength(1);
});

test("distant sightings only permit the separate short voluntary walk after an actor check", () => {
  const check = { ...offer, netherFooting: 8 as const };
  const far = { dist: 53.5, occluded: false, drawing: false };
  const combat = { armor: 0, foodCount: 5, visibleThreatCount: 1, incomingArrow: false,
    occludedThreatCount: 0, threats: [far] };
  const shelf = { ...start, canStart: false, combat, environment: { netherFooting: true } };
  expect(bindContinuation(offer, shelf, false)).toBeUndefined();
  expect(bindContinuation(check, shelf, false)?.tasks).toMatchObject([
    { kind: "explore", target: "seek:Check footing", count: 8 },
  ]);
  for (const patch of [{ incomingArrow: true }, { visibleThreatCount: 2 }, { occludedThreatCount: 1 },
    { threats: [{ ...far, dist: 40 }] }, { threats: [{ ...far, drawing: true }] },
    { threats: [{ ...far, occluded: true }] }])
    expect(bindContinuation(check, { ...shelf, combat: { ...combat, ...patch } }, false)).toBeUndefined();
  for (const patch of [{ environment: { openPassage: true } }, { dimension: home }, { health: 9 }, { visit: 2 },
    { environment: { netherFooting: true, portalStep: true } }])
    expect(bindContinuation(check, { ...shelf, ...patch }, false)).toBeUndefined();
  expect(parseContinuation({ ...check, netherFooting: 24 })).toBeUndefined();
});

test("loading tools constrain every choice before inference and survive native replay validation", () => {
  for (const [tool, valid] of [[openingTool, { logs: 5, scoutBlocks: 0 }], [continuationTool, offer]] as const) {
    const schema = tool.parameters as { properties: Record<string, { type: string; enum?: unknown[] }> };
    for (const field of Object.values(schema.properties))
      expect(field.type === "boolean" || !!field.enum?.length).toBe(true);
    const replay = z.fromJSONSchema({ ...tool.parameters });
    expect(replay.parse(valid)).toEqual(valid);
    expect(replay.safeParse({ ...valid, rationale: "x".repeat(301) }).success).toBe(false);
    expect(replay.safeParse({ ...valid, logs: "5" }).success).toBe(false);
  }
  for (const surface of [13, 25, 100, -1]) {
    expect(z.fromJSONSchema({ ...continuationTool.parameters }).safeParse({ ...offer, surface }).success).toBe(false);
    expect(parseContinuation({ ...offer, surface })).toBeUndefined();
  }
});
