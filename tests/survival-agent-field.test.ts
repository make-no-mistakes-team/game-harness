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

test("only a single bounded search can be reserved for a partial result", () => {
  const search: FieldRule = { when: "if_partial", kind: "explore", target: "seek:underground:another gallery", count: 48 };
  expect(parseFieldWork([{ ...search, after: "invented" }])).toEqual([search]);
  for (const invalid of [[{ ...search, count: 0 }], [{ ...search, count: 513 }],
    [{ ...search, target: "seek:surface:" }], [{ ...search, kind: "cast_portal", target: "shore", count: 1 }],
    [search, { ...search, when: "idle", target: "surface" }]]) {
    expect(typeof parseFieldWork(invalid)).toBe("string");
  }
});
