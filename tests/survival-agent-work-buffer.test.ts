import { expect, test } from "bun:test";
import { continuityPrompt, itinerary, PlanningWindow } from "../src/strategist/work-buffer.ts";

const cut = { source: "model", id: "cut", kind: "gather_block", target: "stone", count: 8 };
const craft = { source: "model", id: "make", kind: "craft", target: "furnace", count: 1, prerequisite: "cut" };
const cook = { source: "model", id: "cook", kind: "smelt", target: "sand", count: 5, prerequisite: "make" };
const last = { source: "model", id: "place", kind: "place_block", target: "glass", count: 1, prerequisite: "cook" };
const inspect = { source: "local", id: "inspect", kind: "explore", target: "inspect", count: 1 };
const start = { activeTask: cut, queuedTasks: [craft, cook, last], inventory: {} };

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
  for (let i = 0; i <= 8; i++) {
    const slow = tunnel.inspect(state(i * 20, 25 + i, 2 * i));
    expect(slow.handoff).toBeUndefined();
    // Six viewless cuts trigger one risk review independent of the
    // arrival forecast. Subsequent samples cannot reissue it.
    expect(tunnel.schedule(slow).replenish).toBe(i === 3);
    if (i === 3) {
      expect(slow.routeRisk?.reason).toBe("probe");
      tunnel.requested(slow);
    }
    const explicit = new PlanningWindow();
    const directed = explicit.inspect({ ...state(i * 20, 25 + i, 2 * i),
      activeTask: { ...seek, target:"seek:underground:gallery" } });
    expect(directed.routeRisk).toBeUndefined();
  }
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

test("combine a funded pickup watch only for the near end of active work, before the next physical order", () => {
  const window = new PlanningWindow();
  const iron = { ...cut, kind: "mine_ore", target: "iron", count: 4 };
  const smelt = { id: "batch", when: "idle", kind: "smelt", target: "raw_iron", count: 1, eligible: true } as const;
  const state = { activeTask: iron, tools: { stable: true }, inventory: { raw_iron: 1 }, fieldWork: [smelt],
    queuedTasks: [], effort: { owner: "work", workStallTicks: 10 } };
  const pending = () => [{ when: "stock_changed", subject: "raw_iron" }];
  for (const patch of [
    { activeTask: { ...iron, count: 16 } },
    { effort: { owner: "work", workStallTicks: 80 } },
    { fieldWork: [{ ...smelt, eligible: false }] },
    { fieldWork: [{ ...smelt, target: "raw_gold" as const }] },
  ]) {
    const s = { ...state, ...patch };
    expect(window.coalesce(s, window.inspect(s), 0, pending)).toBeFalse();
  }
  const buffer = window.inspect(state);
  expect(window.coalesce(state, buffer, 0, pending)).toBeTrue();
  expect(window.coalesce(state, buffer, 400, () => [{ when: "receipt", subject: "mine_ore" }])).toBeFalse();
  expect(window.coalesce(state, buffer, 10_000, pending)).toBeFalse();
  window.reset();
  expect(window.coalesce(state, buffer, 11_000, pending)).toBeTrue();
});

test("preserve room for the confirmed batch, its conditional craft and a useful reserve without polling", () => {
  const window = new PlanningWindow();
  const fire = { ...cook, source: "field", target: "raw_iron", count: 3 };
  const grant = { id: "bucket", when: "idle", kind: "craft", target: "bucket", count: 1, eligible: false } as const;
  const state = { activeTask: fire, queuedTasks: [], inventory: { raw_iron: 3 }, fieldWork: [grant],
    effort: { owner: "work", workTicks: 1 }, effects: { furnace: { phase: "checking" } } };
  const pending = () => [{ when: "stock_changed", subject: "iron_ingot" }];
  expect(window.coalesce(state, window.inspect(state), 0, pending)).toBeTrue();
  const loading = { ...state, effects: { furnace: { phase: "checking", outstanding: [{ phase: "unconfirmed" }] } } };
  expect(window.coalesce(loading, window.inspect(loading), 4200, pending)).toBeTrue();
  const loaded = { ...state, activeFurnace: { remainingSec: 29 }, effects: { furnace: { phase: "cooking" } } };
  const paid = window.inspect(loaded);
  expect(window.schedule(paid).replenish).toBeFalse();
  expect(window.coalesce(loaded, paid, 9000, pending)).toBeTrue();
  const recovering = { ...state, effects: { furnace: { phase: "checking", outstanding: [{ phase: "observed" }] } } };
  expect(window.coalesce(recovering, window.inspect(recovering), 10_000, pending)).toBeFalse();
  const near = { ...loaded, activeFurnace: { remainingSec: 16 } };
  const due = window.inspect(near);
  expect(window.coalesce(near, due, 22000, pending)).toBeFalse();
  expect(window.schedule(due).replenish).toBeTrue();
  expect(due.production?.idleSlot).toBeTrue();
  window.requested(due);
  expect(window.schedule(window.inspect(near)).replenish).toBeFalse();
  const full = window.inspect({ ...near, fieldWork: [grant,
    { when: "nearby", kind: "mine_ore", target: "coal", count: 4 },
    { when: "nearby", kind: "fill_water", target: "water", count: 1 }] });
  expect(full.production?.idleSlot).toBeFalsy();
  expect(continuityPrompt(full)).not.toContain("without changing controls");
  window.reset();
  const covered = window.inspect({ ...near, onEnd: [{ job: fire.id, when: "success", eligible: true }] });
  expect(window.schedule(covered).replenish).toBeFalse();
  expect(covered.production).toBeUndefined();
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

test("a plain surface survey requests early continuation against physical distance, including a field survey", () => {
  for (const source of ["model","field"]) {
    const w = new PlanningWindow();
    const activeTask = { ...cut, kind:"explore", target:"surface", count:96, source };
    const state = { activeTask, inventory:{}, queuedTasks:[] };
    const trip = { phase:"searching", terrain:"surface", netBlocks:90, creditedBlocks:9, targetBlocks:96 };
    expect(w.inspect({...state,resourceExpedition:trip}).handoff).toBeUndefined();
    const arriving = w.inspect({...state,resourceExpedition:{...trip, creditedBlocks:75}});
    expect(arriving.handoff).toEqual({id:cut.id,reason:"arrival"});
    expect(w.schedule(arriving).replenish).toBeTrue();
    expect(w.inspect({...state,activeTask:{...activeTask,endingSoon:true},resourceExpedition:trip})
      .handoff?.reason).toBe("partial");
  }
});

test("prepare a successor while the current lava survey still has a reply's worth of ground", () => {
  for (const source of ["field", "model"]) {
    const w = new PlanningWindow();
    w.recordOrders(13_600);
    const survey = (netBlocks: number, phase = "surveying") => ({
      activeTask: {source,id:"bank",kind:"explore",target:"lava",count:96},
      inventory: {}, queuedTasks: [], tick: netBlocks * 5,
      surfaceSurvey: {phase,targetBlocks:96,netBlocks},
      resourceExpedition: {phase:"paused",targetBlocks:96,netBlocks:94},
    });
    const first = w.inspect(survey(3));
    expect(w.schedule(first).replenish).toBeFalse();
    for (let i = 8; i < 40; i += 4) w.inspect(survey(i));
    const next = w.inspect(survey(40));
    expect(next.handoff?.reason).toBe("arrival");
    expect(next.checkAfterSec).toBe(14);
    expect(w.schedule(next).replenish).toBeTrue();
    w.requested(next);
    expect(w.schedule(w.inspect(survey(52))).replenish).toBeFalse();
    expect(w.inspect(survey(53,"paused")).checkAfterSec).toBeUndefined();
    expect(w.inspect({...survey(54),activeTask:{...survey(54).activeTask,count:0}}).handoff).toBeUndefined();
  }
});

test("a future merchant visit does not guarantee independent work before the offers are visible", () => {
  const window = new PlanningWindow();
  const trade = { source: "model", id: "buy", kind: "trade", target: "arrow:2:0", count: 32 };
  const buffer = window.inspect({ ...start, queuedTasks: [trade], inventory: { emerald: 2 } });
  expect(buffer.orders).toBe(2);
  expect(buffer.state).toBe("uncovered");
});

test("recheck a lost exit once per result and skip it while another usable route is armed", () => {
  const window = new PlanningWindow();
  const job = { ...cut, kind: "hunt_entity", target: "blaze" };
  const blocked = { job: job.id, when: "stopped" as const, eligible: false, reason: "route leads back toward pursuers" };
  const other = { ...blocked, when: "success" as const };
  const state = { activeTask: job, queuedTasks: [], inventory: {} };
  window.requested(window.inspect(state));
  const covered = window.inspect({ ...state, onEnd: [blocked, { ...blocked, eligible: true, reason: "" }] });
  expect(window.schedule(covered).replenish).toBeFalse();
  const review = (option: typeof blocked | typeof other) => window.inspect({ ...state, onEnd: [option] });
  for (const option of [blocked, other]) {
    const next = review(option);
    expect(next.lostExit?.when).toBe(option.when);
    expect(window.schedule(next).replenish).toBeTrue();
    window.requested(next);
  }
  expect(window.schedule(review(blocked)).replenish).toBeFalse();
  window.reset();
  expect(window.schedule(review(blocked)).replenish).toBeTrue();
});

test("request a fallback before the staircase can take the room survey down with it", () => {
  const window = new PlanningWindow();
  const stair = { ...cut, id: "stair", kind: "dig_down", target: "stronghold", count: -32 };
  const rooms = { ...cut, id: "rooms", kind: "search_rooms", target: "portal_room:entrance", prerequisite: stair.id };
  const state = { activeTask: stair, queuedTasks: [rooms], inventory: {torch: 13}, fieldWork: [
    {when:"idle" as const,kind:"smelt" as const,target:"raw_iron",count:8,eligible:false},
    {when:"idle" as const,kind:"craft" as const,target:"torch",count:4,eligible:false}
  ] };
  const plan = window.inspect(state);
  expect(plan.exposedChain).toBeTrue();
  expect(window.schedule(plan).replenish).toBeTrue();
  expect(continuityPrompt(plan)).toContain("job=rooms, when=stopped");
  expect(continuityPrompt(plan)).toContain("walkExits");
  const start = { ...cut, kind: "explore", target: "seek:Nearby exits", count: 16 };
  expect(continuityPrompt(window.inspect({ activeTask: start, queuedTasks: [], inventory: {} }))).toContain("walkExits");
  expect(continuityPrompt(plan)).toContain("smelt/raw_iron, craft/torch");
  const rule = {job:rooms.id,when:"stopped",eligible:true};
  expect(window.inspect({...state,onEnd:[rule]}).exposedChain).toBeUndefined();
  expect(window.inspect({...state,onEnd:[{...rule,eligible:false}]}).exposedChain).toBeTrue();
});
