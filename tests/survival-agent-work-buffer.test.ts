import { expect, test } from "bun:test";
import { continuityPrompt, itinerary, PlanningWindow, surveyHandoff } from "../src/strategist/work-buffer.ts";

const cut = { source: "model", id: "cut", kind: "gather_block", target: "stone", count: 8 };
const craft = { source: "model", id: "make", kind: "craft", target: "furnace", count: 1, prerequisite: "cut" };
const cook = { source: "model", id: "cook", kind: "smelt", target: "sand", count: 5, prerequisite: "make" };
const last = { source: "model", id: "place", kind: "place_block", target: "glass", count: 1, prerequisite: "cook" };
const inspect = { source: "local", id: "inspect", kind: "explore", target: "inspect", count: 1 };

test("returning to a search after a successful field pickup reopens the decision once", () => {
  const window = new PlanningWindow();
  const route = { ...cut, id: "trip", kind: "explore", target: "seek:surface:metal", count: 128 };
  const start = { activeTask: route, queuedTasks: [], inventory: { raw_iron: 3 } };
  const interrupted = { id: route.id, outcome: "interrupted" };
  const pickup = { id: "grant-field-1", kind: "mine_ore", target: "iron", outcome: "completed" };
  window.requested(window.inspect(start));
  const after = { ...start, recentReceipts: [interrupted, pickup] };
  const change = window.inspect(after);
  expect(window.schedule(change).replenish).toBeTrue();
  expect(continuityPrompt(change)).toContain("iron");
  window.requested(change);
  expect(window.schedule(window.inspect(after)).replenish).toBeFalse();
  expect(window.schedule(window.inspect({ ...after, recentReceipts: [interrupted, { ...pickup,
    id: "grant-field-2", kind: "gather_wood", target: "logs" }] })).replenish).toBeTrue();
  for (const other of [{ ...pickup, id: "grant-field-2", outcome: "blocked" },
      { ...pickup, id: "previous-order" }, { ...pickup, id: "grant-field-2", kind: "explore" }]) {
    expect(window.schedule(window.inspect({ ...after, recentReceipts: [interrupted, other] })).replenish).toBeFalse();
  }
});

test("a detour at the last Nether viewpoint needs a different option before the player stops", () => {
  const window = new PlanningWindow();
  window.recordOrders(7200);
  const seek = { ...cut, kind: "explore", target: "seek:foothills", count: 160 };
  const trip = { phase: "detour", terrain: "underground", netBlocks: 35, targetBlocks: 160,
    cutsWithoutView: 0, bearingDegrees: 270 };
  const view = { dimension: "minecraft:the_nether", activeTask: seek, queuedTasks: [], inventory: {},
    resourceExpedition: trip, environment: { outlook: { canRetrace: false } } };
  const risk = window.inspect(view);
  expect(risk.routeRisk?.reason).toBe("obstructed");
  expect(surveyHandoff(risk)).toContain("no eligible last_opening");
  expect(surveyHandoff(risk)).toContain("270°");
  window.requested(risk);
  expect(window.schedule(window.inspect(view)).replenish).toBeFalse();
  const retreat = window.inspect({ ...view, resourceExpedition: { ...trip, bestNetBlocks: 42 } });
  expect(retreat.routeRisk?.reason).toBe("retreat");
  const arrival = window.inspect({ ...view, resourceExpedition: { ...trip, netBlocks: 153 } });
  expect(arrival.handoff?.reason).toBe("arrival");
  expect(surveyHandoff(arrival)).toContain("idle seek");
  window.reset();
  expect(surveyHandoff(window.inspect({ ...view, queuedTasks: [cook] }))).toBe("");
  expect(surveyHandoff(window.inspect({ ...view, dimension: "minecraft:overworld" }))).toBe("");
});
const start = { activeTask: cut, queuedTasks: [craft, cook, last], inventory: {} };

test("a reachable seam during a stair preempts an idle survey of the same ore only once", () => {
  for (const ore of ["iron", "coal", "diamond"]) {
    const window = new PlanningWindow();
    const stair = { ...cut, kind: "dig_down", target: "staircase", count: 16 };
    const survey = { when: "idle" as const, kind: "explore_cave" as const, target: ore, count: 16 };
    const state = { activeTask: stair, queuedTasks: [], inventory: {}, fieldWork: [survey] };
    const bank = (access: string) => ({ oreDeposits: { [ore]: { sites: [{ access }] } } });
    expect(window.inspect({ ...state, environment: bank("unknown") }).discovery).toBeUndefined();
    expect(window.inspect({ ...state, fieldWork: [], environment: bank("here") }).discovery).toBeUndefined();
    const fresh = window.inspect({ ...state, environment: bank("walk") });
    expect(fresh.discovery?.ore).toBe(ore);
    expect(window.schedule(fresh).replenish).toBeTrue();
    expect(continuityPrompt(fresh)).toContain("excavation");
    window.requested(fresh);
    expect(window.schedule(window.inspect({ ...state, environment: bank("here") })).replenish).toBeFalse();
  }
});

test("a material seen beside a staircase prompts review before a survey has been ordered", () => {
  const activeTask = { ...cut, kind: "dig_down", target: "staircase", count: 16 };
  const environment = { oreDeposits: { iron: { pickUses: 70, sites: [] } }, ores: { iron: [{ dist: 2 }] } };
  const st = { goal: "iron_pickaxe", activeTask, queuedTasks: [], inventory: {}, environment };
  const window = new PlanningWindow();
  const found = window.inspect(st);
  expect(found.discovery).toEqual({ id: activeTask.id, ore: "iron", duringDig: true, sightingOnly: true });
  expect(continuityPrompt(found)).toContain("No exposed face");
  expect(window.schedule(found).replenish).toBeTrue();
  window.requested(found);
  expect(window.schedule(window.inspect(st)).replenish).toBeFalse();
  window.reset();
  expect(window.inspect({ ...st, goal: "diamond" }).discovery).toBeUndefined();
  expect(window.inspect({ ...st, environment: { ...environment, ores: { iron: [{ dist: 8 }] } } }).discovery).toBeUndefined();
  expect(window.inspect({ ...st, environment: { ...environment, oreDeposits: { iron: { pickUses: 0 } } } }).discovery).toBeUndefined();
  expect(window.inspect({ ...st, goal: "diamond_pickaxe", environment: {
    oreDeposits: { diamond: { sites: [{ access: "walk" }] } } } }).discovery?.ore).toBe("diamond");
});

test("a suitable pick makes a remembered exposed deposit worth reviewing before departure", () => {
  for (const goal of ["iron_pickaxe", "diamond"]) {
    const ore = goal.split("_")[0]!;
    const stair = { ...cut, id: "depth", kind: "dig_down", target: "staircase", count: 16, prerequisite: craft.id };
    const window = new PlanningWindow();
    const bank = (pickUses: number, dist = 17, access = "unknown") => ({
      oreDeposits: { [ore]: { pickUses, sites: [{ access, dist }] } },
    });
    const before = { goal, activeTask: craft, queuedTasks: [stair], inventory: {}, tools: { stable: true } };
    window.requested(window.inspect({ ...before, environment: bank(0) }));
    const packed = { ...before, activeTask: null, environment: bank(100) };
    const digging = { ...packed, activeTask: stair, queuedTasks: [] };
    expect(window.inspect({ ...before, environment: bank(100) }).discovery).toBeUndefined();
    expect(window.inspect({ ...digging, environment: bank(0) }).discovery).toBeUndefined();
    expect(window.inspect({ ...digging, environment: bank(100, 54) }).discovery).toBeUndefined();
    expect(window.inspect({ ...digging, goal: "nether_portal" }).discovery).toBeUndefined();
    expect(window.inspect({ ...packed, tools: { stable: false } }).discovery).toBeUndefined();
    expect(window.inspect({ ...packed, activeTask: { ...cut, kind: "mine_ore", target: ore, source: "field" } })
      .discovery).toBeUndefined();
    const decision = window.inspect(packed);
    expect(window.schedule(decision).replenish).toBeTrue();
    expect(continuityPrompt(decision)).toContain("exposed " + ore);
    expect(continuityPrompt(decision)).toContain("unconfirmed");
    window.requested(decision);
    expect(window.schedule(window.inspect(digging)).replenish).toBeFalse();
    expect(window.inspect({ ...digging, environment: { ...bank(100, 4), ores: { [ore]: [{ dist: 4 }] } } })
      .discovery).toBeUndefined();
    expect(window.inspect({ ...digging, environment: bank(100, 7, "walk") }).discovery?.ore).toBe(ore);
    window.reset();
    expect(window.inspect(digging).discovery?.ore).toBe(ore);
  }
});

test("a full dependent tail needs one early review, without polling again on each head transition", () => {
  const window = new PlanningWindow();
  const buffer = window.inspect(start);
  expect(buffer.orders).toBe(4);
  expect(window.schedule(buffer).replenish).toBe(true);
  expect(continuityPrompt(buffer)).toContain("independent");
  window.requested(buffer);
  const next = window.inspect({ ...start, activeTask: craft, queuedTasks: [cook, last] });
  expect(window.schedule(next).replenish).toBe(false);
  expect(window.schedule(next).reviewMs).toBeGreaterThanOrEqual(20_000);
  const drained = window.inspect({ ...start, activeTask: inspect, queuedTasks: [] });
  expect(drained.state).toBe("empty");
  expect(continuityPrompt(drained)).toContain("Choose useful work now");
  window.reset();
  expect(window.schedule(next).replenish).toBe(true);
});

test("prepare a short dependent craft while the stone still comes in and leave long or independent work alone", () => {
  const window = new PlanningWindow();
  window.recordOrders(8500);
  const stone = { ...cut, kind: "mine_stone", count: 11 };
  const state = { activeTask: stone, queuedTasks: [craft], tools: { stable: true }, inventory: {} };
  window.requested(window.inspect({ ...state, queuedTasks: [craft, cook] }));
  const near = { ...state, inventory: { cobblestone: 4, cobbled_deepslate: 4 } };
  expect(window.schedule(window.inspect({ ...near, queuedTasks: [craft, cook] })).replenish).toBeFalse();
  expect(window.schedule(window.inspect({ ...near, activeTask: { ...stone, endingSoon: true },
    queuedTasks: [{ ...craft, prerequisite: undefined }] })).replenish).toBeFalse();
  window.requested(window.inspect(state));
  const handoff = window.inspect(near);
  expect(window.schedule(handoff).replenish).toBeTrue();
  expect(continuityPrompt(handoff)).toContain("confirmed pickups");
  window.requested(handoff);
  expect(window.schedule(window.inspect({ ...near, inventory: { cobblestone: 11 } })).replenish).toBeFalse();
});

test("skip an unbounded or paused search and a local detour when estimating the final approach", () => {
  const window = new PlanningWindow();
  const seek = { ...cut, kind: "explore", target: "seek:open ground", count: 120 };
  const trip = { phase: "searching", terrain: "surface", targetBlocks: 120, netBlocks: 90 };
  const state = { activeTask: seek, queuedTasks: [], resourceExpedition: trip, inventory: {} };
  window.requested(window.inspect({ ...state, resourceExpedition: { ...trip, netBlocks: 20 } }));
  expect(window.schedule(window.inspect({ ...state, resourceExpedition: { ...trip, phase: "paused" } })).replenish).toBeFalse();
  expect(window.schedule(window.inspect({ ...state, activeTask: { ...seek, count: 0 },
    resourceExpedition: { ...trip, targetBlocks: 0 } })).replenish).toBeFalse();
  expect(window.schedule(window.inspect({ ...state, activeTask: { ...inspect, endingSoon: true },
    queuedTasks: [seek] })).replenish).toBeFalse();
  expect(window.schedule(window.inspect(state)).replenish).toBeTrue();
});

test("a sideways detour cannot spend distance still owed along the requested bearing", () => {
  const window = new PlanningWindow();
  window.recordOrders(7000);
  const seek = { ...cut, kind: "explore", target: "seek:upper level", count: 64, pos: [90, 65, 0] };
  const state = { activeTask: seek, queuedTasks: [], inventory: {}, y: 65 };
  const trip = { phase: "detour", terrain: "underground", netBlocks: 64, creditedBlocks: 42, targetBlocks: 64, cutsWithoutView: 24 };
  const early = window.inspect({ ...state, resourceExpedition: trip });
  expect(early.handoff).toBeUndefined();
  expect(early.routeRisk?.reason).toBe("probe");
  expect(window.schedule(early).replenish).toBeTrue();
  window.requested(early);
  const near = window.inspect({ ...state, resourceExpedition: { ...trip, creditedBlocks: 57 } });
  expect(near.handoff?.reason).toBe("arrival");
});

test("prepare for a narrowing survey before it runs out of permitted cuts, once per physical order", () => {
  const window = new PlanningWindow();
  window.recordOrders(7000);
  const seek = { ...cut, kind: "explore", target: "seek:open galleries", count: 128, pos: [110, 64, 18] };
  const trip = { phase: "searching", terrain: "underground", netBlocks: 19, targetBlocks: 128, cutsWithoutView: 28 };
  const state = { activeTask: seek, queuedTasks: [], inventory: {}, y: 63, resourceExpedition: trip };
  const early = window.inspect({ ...state, resourceExpedition: { ...trip, cutsWithoutView: 5 } });
  expect(window.schedule(early).replenish).toBeFalse();
  window.requested(early);
  expect(window.schedule(window.inspect({ ...state, y: 54 })).replenish).toBeFalse();
  expect(window.schedule(window.inspect({ ...state, activeTask: { ...seek, target: "seek:underground:veins" } })).replenish).toBeFalse();
  expect(window.schedule(window.inspect({ ...state, resourceExpedition: { ...trip, phase: "paused" } })).replenish).toBeFalse();
  const near = window.inspect(state);
  expect(window.schedule(near).replenish).toBeTrue();
  expect(continuityPrompt(near)).toContain("if_partial");
  expect(continuityPrompt(near)).toContain("opening");
  window.requested(near);
  expect(window.schedule(window.inspect({ ...state, resourceExpedition: { ...trip, cutsWithoutView: 36 } })).replenish).toBeFalse();
  const arrival = window.inspect({ ...state, resourceExpedition: { ...trip, cutsWithoutView: 0, netBlocks: 124 } });
  expect(window.schedule(arrival).replenish).toBeTrue();
  window.reset();
  const alternative = { when: "if_partial" as const, after: seek.id, kind: "explore" as const, target: "seek:other flank", count: 64 };
  expect(window.schedule(window.inspect({ ...state, fieldWork: [alternative] })).replenish).toBeFalse();
  expect(window.schedule(window.inspect({ ...state, queuedTasks: [{ ...cut, id: "spare" }] })).replenish).toBeFalse();
  const short = { ...state, activeTask: { ...seek, count: 12 },
    resourceExpedition: { ...trip, targetBlocks: 12, netBlocks: 1, cutsWithoutView: 1 } };
  expect(window.schedule(window.inspect(short)).replenish).toBeTrue();
});

test("a partial-only branch cannot cover successful arrival after real travel", () => {
  const window = new PlanningWindow();
  window.recordOrders(6300);
  const seek = { ...cut, kind: "explore", target: "seek:open ground", count: 256 };
  const state = { activeTask: seek, queuedTasks: [], inventory: {},
    resourceExpedition: { phase: "searching", terrain: "underground", netBlocks: 251, targetBlocks: 256 },
    fieldWork: [{ kind: "explore" as const, target: "seek:alternative", count: 16,
      when: "if_partial" as const, after: seek.id }] };
  const early = window.inspect({ ...state, resourceExpedition: { ...state.resourceExpedition, netBlocks: 100 } });
  expect(window.schedule(early).replenish).toBeFalse();
  const end = window.inspect(state);
  expect(window.schedule(end).replenish).toBeTrue();
  expect(continuityPrompt(end)).toContain("approaching");
  window.requested(end);
  expect(window.schedule(window.inspect(state)).replenish).toBeFalse();
  window.reset();
  const covered = window.inspect({ ...state, fieldWork: [...state.fieldWork,
    { kind: "gather_wood" as const, target: "logs", count: 6, when: "idle" as const }] });
  expect(window.schedule(covered).replenish).toBeFalse();
});

test("recent net progress moves the arrival review ahead of a walked gallery, without speeding up a tunnel", () => {
  const seek = { ...cut, kind: "explore", target: "seek:gallery", count: 48 };
  const state = (tick: number, netBlocks: number, cutsWithoutView = 0) => ({
    tick, activeTask: seek, queuedTasks: [], inventory: {},
    resourceExpedition: { phase: "searching", terrain: "underground", netBlocks, targetBlocks: 48, cutsWithoutView },
  });
  const walk = new PlanningWindow();
  walk.recordOrders(7000);
  const requests: number[] = [];
  const samples = [1, 3, 5, 6, 8, 10, 11, 13, 15, 16, 18, 19, 21, 23, 25, 28, 30, 31, 32, 33, 34, 35, 35, 35];
  for (const [i, net] of samples.entries()) {
    const snapshot = state(15 * i, net);
    if (i >= 11 && i < 14) snapshot.resourceExpedition.phase = "detour";
    const buffer = walk.inspect(snapshot);
    if (!walk.schedule(buffer).replenish) continue;
    expect(buffer.handoff?.reason).toBe("arrival");
    walk.requested(buffer);
    requests.push(net);
  }
  expect(requests).toHaveLength(1);
  expect(requests[0]).toBeGreaterThan(19);
  expect(requests[0]).toBeLessThan(35);
  expect(walk.schedule(walk.inspect(state(452, 47))).replenish).toBeFalse();
  const tunnel = new PlanningWindow();
  tunnel.recordOrders(7000);
  let probes = 0;
  for (let i = 0; i <= 8; i++) {
    const slow = tunnel.inspect(state(i * 20, 25 + i, 2 * i));
    if (tunnel.schedule(slow).replenish) {
      expect(slow.routeRisk?.reason).toBe("probe");
      expect(slow.handoff).toBeUndefined();
      tunnel.requested(slow);
      probes++;
    }
  }
  expect(probes).toBe(1);
  const approach = tunnel.inspect(state(300, 41, 18));
  expect(tunnel.schedule(approach).replenish).toBeTrue();
  expect(approach.handoff?.reason).toBe("arrival");
});

test("a fresh physical leg cannot inherit the prior pace or force a last-stride-only request", () => {
  const window = new PlanningWindow();
  window.recordOrders(8000);
  const seek = { ...cut, kind: "explore", target: "seek:gallery", count: 64 };
  const state = (tick: number, netBlocks: number) => ({
    tick, activeTask: seek, queuedTasks: [], inventory: {},
    resourceExpedition: { phase: "searching", terrain: "underground", netBlocks, targetBlocks: 64 },
  });
  for (let i = 0; i < 5; i++) window.inspect(state(i * 20, i * 5));
  const other = { ...seek, id: "another" };
  expect(window.inspect({ ...state(100, 40), activeTask: other }).handoff).toBeUndefined();
  expect(window.schedule(window.inspect({ ...state(120, 63), activeTask: other })).replenish).toBeFalse();
  const near = { ...state(140, 0), x: 14, y: 61, z: 8, activeTask: { ...cut, kind: "navigate",
    target: "ledge", count: 3, pos: [20, 61, 8] } };
  expect(window.schedule(window.inspect(near)).replenish).toBeFalse();
  const far = { ...near, x: -40, tick: 160 };
  expect(window.schedule(window.inspect(far)).replenish).toBeFalse();
  for (let i = 1; i <= 5; i++) window.inspect({ ...far, x: -40 + 4 * i, tick: 160 + i * 20 });
  const arriving = window.inspect({ ...far, x: -16, tick: 280 });
  expect(arriving.handoff?.reason).toBe("arrival");
});

test("independent follow-ons, field orders and interrupted model work survive a local detour", () => {
  const window = new PlanningWindow();
  const standby = { ...cut, id: "reserve", source: "field", kind: "gather_wood", target: "logs" };
  expect(window.inspect({ ...start, queuedTasks: [craft, standby] }).state).toBe("buffered");
  expect(window.inspect({ ...start, activeTask: inspect, queuedTasks: [craft, cook] }).orders).toBe(2);
  expect(window.inspect({ ...start, activeTask: null, queuedTasks: [standby] }).orders).toBe(1);
  expect(itinerary({ ...start, modelOrders: [{ workId: "cook" }, { workId: "cook" }] })).toEqual([cook]);
  expect(itinerary({ ...start, modelOrders: [] })).toEqual([]);
});

test("nearby leads, a duplicate stock order and already covered idle quotas do not guarantee a next job", () => {
  const window = new PlanningWindow();
  const fieldWork = [
    { when: "nearby", kind: "mine_ore", target: "iron", count: 5 },
    { when: "idle", kind: "gather_food", target: "food", count: 8 },
    { when: "idle", kind: "gather_wood", target: "logs", count: 4 },
  ] as const;
  const state = { ...start, fieldWork: [...fieldWork], combat: { foodCount: 6, rawMeat: 2 },
    inventory: { oak_log: 3, birch_log: 1 } };
  expect(window.inspect(state).state).toBe("uncovered");
  expect(window.inspect({ ...state, inventory: {}, activeTask: { ...cut, kind: "gather_wood", target: "logs" } }).idleOptions).toBe(0);
  const reserve = window.inspect({ ...state, combat: { foodCount: 4, rawMeat: 2 } });
  expect(reserve.idleOptions).toBe(1);
  window.requested(window.inspect(state));
  expect(window.schedule(reserve).replenish).toBe(false);
  expect(continuityPrompt(reserve)).toBe("");
  expect(window.schedule(window.inspect(state)).replenish).toBe(true);
});

test("recent task latency moves the furnace review ahead of exhaustion, within bounded cadence", () => {
  const window = new PlanningWindow();
  const state = { ...start, activeTask: cook, queuedTasks: [last], activeFurnace: { remainingSec: 18 } };
  window.recordOrders(5_000);
  const fast = window.inspect(state);
  expect(fast.state).toBe("cooking");
  expect(window.schedule(fast).replenish).toBe(false);
  window.recordOrders(22_000);
  const slow = window.inspect(state);
  expect(slow.state).toBe("uncovered");
  expect(window.schedule(slow).replenish).toBe(true);
  expect(window.schedule(slow).cooldownMs).toBeGreaterThanOrEqual(8_000);
  expect(window.schedule(slow).reviewMs).toBeGreaterThanOrEqual(slow.leadSec * 2000);
  window.requested(slow);
  expect(window.schedule(slow).replenish).toBe(false);
  for (let i = 0; i < 8; i++) window.recordOrders(2_000);
  expect(window.inspect(state).leadSec).toBe(5);
  window.recordOrders(500_000);
  window.recordOrders(500_000);
  expect(window.inspect(state).leadSec).toBe(30);
});

test("equivalent inventory quotas cannot cover themselves across verbs", () => {
  const window = new PlanningWindow();
  const fieldWork = [{ when: "idle", kind: "mine_stone", target: "stone", count: 8 }] as const;
  const stone = { ...cut, target: "minecraft:cobblestone" };
  const duplicate = { ...cut, id: "duplicate", kind: "mine_stone" };
  expect(window.inspect({ activeTask: stone, queuedTasks: [duplicate], inventory: {}, fieldWork: [...fieldWork] }).state)
    .toBe("uncovered");
  expect(window.inspect({ activeTask: stone, queuedTasks: [{ ...duplicate, count: 12 }], inventory: {} }).state)
    .toBe("buffered");
  expect(window.inspect({ activeTask: { ...cut, target: "deepslate_iron_ore" }, queuedTasks: [], inventory: {},
    fieldWork: [{ when: "idle", kind: "mine_ore", target: "iron", count: 8 }] }).idleOptions).toBe(0);
  expect(window.inspect({ activeTask: { ...cook, target: "raw_iron" }, inventory: {},
    queuedTasks: [{ ...cook, id: "ingots", target: "iron_ingot", prerequisite: undefined }] }).state).toBe("uncovered");
});

test("resuming the interrupted route after an authorized detour still needs a follow-on", () => {
  const window = new PlanningWindow();
  const trip = { ...cut, id: "route", kind: "dig_down", target: "stone" };
  const field = { ...cut, source: "field", kind: "mine_ore", target: "iron" };
  const state = { activeTask: field, queuedTasks: [trip], inventory: {} };
  expect(window.inspect(state).state).toBe("uncovered");
  expect(window.inspect({ ...state, queuedTasks: [{ ...trip, kind: "navigate" }] }).state).toBe("uncovered");
  expect(window.inspect({ ...state,
    queuedTasks: [{ ...trip, kind: "explore", target: "seek:another pass", source: "field" }] }).state).toBe("uncovered");
  expect(window.inspect({ ...state, queuedTasks: [trip, { ...craft, prerequisite: undefined }] }).state).toBe("buffered");
});

test("already-held supplies and the same chest twice are poor insurance against an early finish", () => {
  const window = new PlanningWindow();
  const loot = { ...cut, kind: "interact_block", target: "chest", pos: [1, 64, 2] };
  const tail = [
    { ...cut, id: "wood", kind: "gather_wood", target: "logs", count: 4 },
    { ...cut, id: "ore", kind: "mine_ore", target: "iron", count: 2 },
    { ...craft, prerequisite: undefined },
    { ...loot, id: "second" },
  ];
  const inventory = { oak_log: 2, spruce_log: 2, furnace: 1, raw_iron: 2 };
  const state = { activeTask: loot, queuedTasks: tail, inventory };
  expect(window.inspect(state).state).toBe("uncovered");
  expect(itinerary(state)).toHaveLength(5);
  expect(window.inspect({ ...state, inventory: { ...inventory, raw_iron: 1 } }).state).toBe("buffered");
  expect(window.inspect({ ...state, queuedTasks: [{ ...loot, id: "different", pos: [1, 64, 9] }] }).state)
    .toBe("buffered");
  const returning = { ...state, activeTask: { ...cut, kind: "descend_drop" } };
  expect(window.inspect({ ...returning, queuedTasks: [{ ...loot, knownEmpty: true }] }).state).toBe("uncovered");
  expect(window.inspect({ ...returning, queuedTasks: [loot] }).state).toBe("buffered");
});

test("a matching physical deposit can settle the last search even with a partial-only reserve", () => {
  const window = new PlanningWindow();
  const search = { ...cut, id: "cave", kind: "explore_cave", target: "iron", count: 16 };
  const state = { activeTask: search, queuedTasks: [], inventory: {} };
  const first = window.inspect(state);
  expect(first.searchId).toBe("cave");
  expect(window.inspect({ ...state, inventory: { furnace: 1, coal: 2 },
    fieldWork: [{ when: "idle", kind: "smelt", target: "raw_iron", count: 8 }] }).state).toBe("uncovered");
  expect(continuityPrompt(first)).toContain("if_partial");
  expect(continuityPrompt(first)).not.toContain("seconds");
  window.requested(first);
  const fieldWork = [{ when: "if_partial", kind: "explore", target: "seek:other gallery", count: 48, after: "cave" }] as const;
  expect(window.inspect({ ...state, fieldWork: [...fieldWork] }).state).toBe("buffered");
  const deposit = { ...search, source: "field", id: "mine", kind: "mine_ore", count: 8 };
  const mining = window.inspect({ ...state, activeTask: deposit, queuedTasks: [search], fieldWork: [...fieldWork] });
  expect(window.schedule(mining).replenish).toBe(true);
  expect(continuityPrompt(mining)).toContain("uncollected stock");
  window.requested(mining);
  expect(window.schedule(mining).replenish).toBe(false);
  expect(window.inspect({ ...state, queuedTasks: [craft] }).searchId).toBeUndefined();
  expect(window.inspect({ ...state, activeTask: { ...search, source: "field" } }).searchId).toBeUndefined();
});

test("production loop handles delayed permissions, detours, protected waits and failed reviews", async () => {
  const child = Bun.spawn([process.execPath, new URL("./helpers/strategist-continuity.fixture.ts", import.meta.url).pathname], {
    env: { ...process.env, GAMEHARNESS_GUI_TELEMETRY: "", TYPESAFE_API_KEY: "" },
    stdout: "pipe", stderr: "pipe", timeout: 4000,
  });
  const [code, stdout, stderr] = await Promise.all([
    child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
  ]);
  expect({ code, stderr }).toEqual({ code: 0, stderr: "" });
  expect(stdout).toContain("continuity loop checked");
});
