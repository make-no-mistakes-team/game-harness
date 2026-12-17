import { expect, test } from "bun:test";
import { PlanMemory, presentPlan, readObservation, readProposal, type Observation } from "./planning.ts";

const sample = (): Observation => readObservation(JSON.stringify({
  tick: 20, goal: "survival", dimension: "minecraft:overworld", health: 20, hunger: 20, held: "wooden_pickaxe",
  inventory: { wooden_pickaxe: 1 }, hotbar: ["wooden_pickaxe"],
  scene: { landmarks: [
    { id: "l1", kind: "stone", source: "visible", visible: true, reachable: false, bearing: 25, approach: [8, 63, 7] },
    { id: "l2", kind: "viewpoint", source: "viewpoint", visible: false },
    { id: "l3", kind: "threat:zombie", source: "remembered", visible: false },
  ] },
  motion: { forward: true, left: true }, survival: { threatened: false }, screen: "world", crafting: {}, current: null,
  recent: ["wood collected"], lastMessage: "", bindings: { inventory: "E" }, reason: "new evidence",
}));
const plan = () => ({ intent: "Осмотреть каменный склон", steps: [{ action: "guide", target: "stone", ref: "l1", count: 1 }], message: "" });

test("a route proposal must refer to current evidence, and a viewpoint cannot become a mine", () => {
  const state = sample();
  expect(readProposal(plan(), state).steps[0]?.ref).toBe("l1");
  for (const ref of ["", "l999"])
    expect(() => readProposal({ ...plan(), steps: [{ ...plan().steps[0], ref }] }, state)).toThrow();
  expect(() => readProposal({ ...plan(), steps: [{ action: "mine", target: "stone", ref: "l2", count: 3 }] }, state)).toThrow();
  expect(() => readProposal({ ...plan(), steps: [{ action: "defend", target: "zombie", ref: "l3", count: 1 }] }, state)).toThrow();
  expect(readProposal({ ...plan(), steps: [{ action: "survey", target: "stone", ref: "", count: 1 }] }, state).message).toBe("");
});

test("the model can plan future inventory work without introducing keyboard operations", () => {
  const state = sample();
  const future = [{ action: "craft", target: "stone_pickaxe", ref: "", count: 1 },
    { action: "equip", target: "stone_pickaxe", ref: "", count: 1 }];
  expect(readProposal({ ...plan(), steps: future }, state).steps).toHaveLength(2);
  for (const steps of [[], Array(5).fill(future[0]), [{ ...future[0], action: "press_key" }], [{ ...future[0], count: -1 }],
    [{ ...future[0], target: "/give" }], [{ ...future[0], keys: ["w"] }]])
    expect(() => readProposal({ ...plan(), steps }, state)).toThrow();
  expect(() => readProposal({ ...plan(), message: "/stop" }, state)).toThrow();
  expect(() => readProposal({ ...plan(), thought: "internal" }, state)).toThrow();
});

test("input boundaries reject ambiguous IDs and unrelated root data", () => {
  const state = sample();
  expect(() => readObservation(JSON.stringify({ ...state, playerName: "someone" }))).toThrow();
  expect(() => readObservation(JSON.stringify({ ...state, scene: { landmarks: [state.scene.landmarks[0], state.scene.landmarks[0]] } }))).toThrow();
  expect(() => readObservation("x".repeat(128001))).toThrow();
  expect(sample().motion).toEqual({ forward: true, left: true });
});

test("memory distinguishes proposals from execution and expires references on a dimension or goal change", () => {
  const memory = new PlanMemory();
  const state = sample();
  for (let tick = 0; tick < 7; tick++) memory.remember({ ...state, tick }, readProposal(plan(), state));
  const input = memory.input({ ...state, tick: 8, recent: ["route blocked"] });
  expect(input.priorProposals).toHaveLength(5);
  expect(input.now.recent).toEqual(["route blocked"]);
  expect(input.previous?.tick).toBe(6);
  expect(input.priorProposals[0]?.proposed.intent).toBe("Осмотреть каменный склон");
  expect(memory.input({ ...state, dimension: "minecraft:the_nether" }).priorProposals).toHaveLength(0);
  memory.remember(state, readProposal(plan(), state));
  expect(memory.input({ ...state, goal: "Find food" }).priorProposals).toHaveLength(0);
});

test("descriptions never become executable targets and single interactions cannot claim multiple results", () => {
  const state = sample();
  const camera = { action: "survey", target: "Осмотр склона", ref: "", count: 1 };
  expect(readProposal({ ...plan(), steps: [camera] }, state).steps[0]?.target).toBe("");
  for (const step of [{ ...camera, action: "mine" }, { ...camera, action: "place", target: "dirt", count: 2 },
      { ...camera, action: "place", target: "stone", ref: "l1" }])
    expect(() => readProposal({ ...plan(), steps: [step] }, state)).toThrow();
});

test("one obstruction must be in reach and explicitly clearable in this observation", () => {
  const state = sample();
  const face = { id: "l4", kind: "dirt", visible: true, reachable: true, clearable: true };
  state.scene.landmarks.push(face);
  const step = { action: "clear", target: "dirt", ref: "l4", count: 1 } as const;
  const proposal = { ...plan(), steps: [step] };
  expect(readProposal(proposal, state).steps[0]).toEqual(step);
  for (const change of [{ count: 2 }, { target: "stone" }, { ref: "" }, { ref: "l1" }])
    expect(() => readProposal({ ...proposal, steps: [{ ...step, ...change }] }, state)).toThrow();
  expect(() => readProposal({ ...proposal, steps: [...plan().steps, step] }, state)).toThrow();
  for (const change of [{ visible: false }, { reachable: false }, { clearable: false }]) {
    const scene = { landmarks: [{ ...face, ...change }] };
    expect(() => readProposal(proposal, { ...state, scene })).toThrow();
  }
});

test("the first handoff can use model wording even when chat is silent", () => {
  const state = sample();
  const silent = readProposal(plan(), state);
  expect(presentPlan(silent, state).message).toBe(silent.intent);
  const midTask = { ...state, lastMessage: "A" };
  expect(presentPlan(silent, midTask).message).toBe("");
  expect(presentPlan(silent, { ...midTask, reason: "control_resumed_recheck_world" }).message).toBe(silent.intent);
  expect(presentPlan({ ...silent, message: "B" }, state).message).toBe("B");
  for (const intent of ["   ", " /command"]) expect(() => readProposal({ ...plan(), intent }, state)).toThrow();
});
