import { describe, expect, test } from "bun:test";
import { Ladder } from "./milestones.ts";

describe("inventory-backed milestones", () => {
  test("a model report has no verification frame and End equipment cannot stand in for the exit", () => {
    const ladder = new Ladder();
    ladder.update({ run: "plain", goal: "custom", inventory: {}, slots: null, won: false });
    expect(ladder.current).toBe(-1);
    ladder.update({ run: "full", goal: "beat_game", inventory: { "minecraft:dragon_egg": 1 }, slots: null, won: false });
    expect(ladder.count).toBe(0);
    ladder.update({ run: "full", goal: "beat_game", inventory: {}, slots: null, won: true });
    expect(ladder.count).toBe(1);
  });

  test("a later tool does not invent earlier observed milestones", () => {
    const ladder = new Ladder();
    ladder.update({ run: "run-a", goal: "diamond_pickaxe", inventory: { "minecraft:iron_pickaxe": 1 }, slots: null, won: null });
    expect(ladder.done(5)).toBe(true);
    expect(ladder.done(0)).toBe(false);
    expect(ladder.done(2)).toBe(false);
    expect(ladder.current).toBe(6);
  });

  test("consuming an observed item keeps its milestone, but reset removes future replay evidence", () => {
    const ladder = new Ladder();
    ladder.update({ run: "run-a", goal: "wooden_pickaxe", inventory: { "minecraft:oak_log": 3 }, slots: null, won: null });
    ladder.update({ run: "run-a", goal: "wooden_pickaxe", inventory: {}, slots: null, won: null });
    expect(ladder.done(0)).toBe(true);
    ladder.reset();
    ladder.update({ run: "run-a", goal: "wooden_pickaxe", inventory: {}, slots: null, won: null });
    expect(ladder.done(0)).toBe(false);
  });

  test("the final goal requires supervisor verification even when the item is visible", () => {
    const ladder = new Ladder();
    ladder.update({ run: "run-a", goal: "wooden_pickaxe", inventory: { "minecraft:wooden_pickaxe": 1 }, slots: null, won: null });
    expect(ladder.done(2)).toBe(false);
    ladder.update({ run: "run-a", goal: "wooden_pickaxe", inventory: null, slots: null, won: true });
    expect(ladder.done(2)).toBe(true);
    expect(ladder.current).toBe(-1);
    expect(ladder.done(1)).toBe(false);
  });

  test("reported slots supply inventory evidence when historical counts are missing", () => {
    const ladder = new Ladder();
    ladder.update({ run: "run-a", goal: "stone_pickaxe", inventory: null, slots: [{ id: "minecraft:crafting_table", count: 1 }], won: null });
    expect(ladder.done(1)).toBe(true);
    expect(ladder.done(0)).toBe(false);
    ladder.update({ run: "run-b", goal: "stone_pickaxe", inventory: null, slots: null, won: null });
    expect(ladder.done(1)).toBe(false);
  });
});
