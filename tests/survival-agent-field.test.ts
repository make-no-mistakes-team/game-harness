import { expect, test } from "bun:test";
import { parseFieldWork, type FieldRule } from "../src/strategist/field-work.ts";
import { unseenWork } from "../src/strategist/plan-timeline.ts";

test("the model can keep, clear, reserve, or authorize limited work on a discovery", () => {
  expect(parseFieldWork(undefined)).toBeNull();
  expect(parseFieldWork(null)).toBeNull();
  expect(parseFieldWork([])).toEqual([]);
  const rules: FieldRule[] = [
    { when: "nearby", kind: "cast_portal", target: "either", count: 1 },
    { when: "nearby", kind: "mine_ore", target: "iron", count: 4 },
    { when: "idle", kind: "explore_cave", target: "lava", count: -48 },
  ];
  expect(parseFieldWork(rules)).toEqual(rules);
  expect(parseFieldWork([{ ...rules[1], extra: "private" }])).toEqual([rules[1]!]);
  for (const invalid of [[...rules, rules[1]], [rules[0], rules[0]], [{}], [null],
    [{ ...rules[0], kind: "use_item" }], [{ ...rules[2], when: "nearby", target: "diamond" }],
    [{ ...rules[0], count: 2 }], [{ ...rules[1], count: 65 }], [{ ...rules[1], count: .5 }]]) {
    expect(typeof parseFieldWork(invalid)).toBe("string");
  }
});

test("a reply overtaken by a conditional start cannot replace the new action", () => {
  const snapshot = { life: 3, visit: 4, tick: 70, dimension: "minecraft:overworld", queuedTasks: [], recentReceipts: [] };
  const current = { ...snapshot, tick: 74, activeTask: { id: "proposal-field-1", source: "field" } };
  expect(unseenWork(snapshot, current)).toBe(true);
  expect(unseenWork(current, { ...current, tick: 82 })).toBe(false);
  expect(unseenWork(snapshot, { ...current, activeTask: { id: "local-4", source: "local" } })).toBe(false);
});

test("a pass-by pearl hunt needs explicit one-shot permission", () => {
  const hunt: FieldRule = { when: "nearby", kind: "hunt_entity", target: "enderman", count: 1 };
  expect(parseFieldWork([{ ...hunt, bearing: null }])).toEqual([hunt]);
  for (const change of [{ when: "idle" }, { when: "if_partial" }, { target: "piglin" }, { count: 2 }])
    expect(typeof parseFieldWork([{ ...hunt, ...change }])).toBe("string");
});

test("only a single bounded search can be reserved for a partial result", () => {
  const search: FieldRule = { when: "if_partial", kind: "explore", target: "seek:underground:another gallery", count: 48 };
  expect(parseFieldWork([{ ...search, after: "invented" }])).toEqual([search]);
  for (const invalid of [[{ ...search, count: 0 }], [{ ...search, count: 513 }],
    [{ ...search, target: "seek:surface:" }], [{ ...search, kind: "cast_portal", target: "shore", count: 1 }],
    [search, { ...search, when: "idle", target: "surface" }]]) {
    expect(typeof parseFieldWork(invalid)).toBe("string");
  }
});

test("a return to the last opening is conditional and cannot name an arbitrary destination", () => {
  const back: FieldRule = { when: "if_partial", kind: "navigate", target: "last_opening", count: 2 };
  expect(parseFieldWork([back])).toEqual([back]);
  for (const change of [{ when: "idle" }, { when: "nearby" }, { target: "gate" }, { count: 10 }])
    expect(typeof parseFieldWork([{ ...back, ...change }])).toBe("string");
});

test("a reserve expedition can set an independent bearing without directing other field work", () => {
  const search: FieldRule = { when: "if_partial", kind: "explore", target: "seek:underground:breakthrough", count: 48 };
  for (const bearing of [0, 90, 180, 270, 359]) {
    const plan = { ...search, bearing };
    expect(parseFieldWork([plan])).toEqual([plan]);
  }
  expect(parseFieldWork([{ ...search, bearing: null }])).toEqual([search]);
  for (const bearing of [-1, 360, 20.5, "north"]) {
    expect(typeof parseFieldWork([{ ...search, bearing }])).toBe("string");
  }
  for (const invalid of [{ kind: "navigate", target: "last_opening", count: 2 },
    { when: "idle", target: "surface" }, { when: "nearby", kind: "mine_ore", target: "iron" }])
    expect(typeof parseFieldWork([{ ...search, ...invalid, bearing: 90 }])).toBe("string");
});

test("a requested furnace reserve can accompany mining without enabling speculative loads", () => {
  const search: FieldRule = { when: "nearby", kind: "mine_ore", target: "iron", count: 8 };
  const cook: FieldRule = { when: "idle", kind: "smelt", target: "raw_iron", count: 8 };
  expect(parseFieldWork([search, cook])).toEqual([search, cook]);
  for (const target of ["raw_gold", "raw_copper", "raw_meat", "sand"]) {
    expect(parseFieldWork([{ ...cook, target }])).toEqual([{ ...cook, target }]);
  }
  for (const invalid of [{ when: "nearby" }, { when: "if_partial" }, { count: 0 }, { count: 65 },
    { target: "charcoal" }, { target: "iron_pickaxe" }]) {
    expect(typeof parseFieldWork([{ ...cook, ...invalid }])).toBe("string");
  }
});
