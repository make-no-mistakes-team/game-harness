import { expect, test } from "bun:test";
import { bindContinuation, parseContinuation, transferPhase } from "../src/strategist/opening.ts";

const nether = "minecraft:the_nether", home = "minecraft:overworld";
const offer = parseContinuation({ armor: 8, meals: 8, leaveNether: "if_short", enterPrepared: true,
  logs: 0, surface: 24, nether: 18, sleep: true, rationale: "Check supplies before exploring" })!;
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
