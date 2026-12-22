import { expect, test } from "bun:test";
import {
  adaptSchemaForStrict, findStrictToolSchemaViolation, sanitizeSchemaForOpenAIResponses,
  toolWireSchema, validateSchemaCompatibility,
} from "@oh-my-pi/pi-ai/utils/schema";
import { z } from "zod";
import { parsePlan, planTool, wikiPlanTool } from "../src/strategist/outcomes.ts";
import { parseObservation } from "../src/strategist/observation-schema.ts";
import { submission } from "./helpers/strategy-fixture.ts";

const point = { x: 8, y: 63, z: 3 };
const seek = { outcome: "survey", purpose: "inspect a ravine", terrain: "surface", blocks: 40, bearing: null };
const gather = { outcome: "supply", by: "gather", item: "iron", stock: 5, at: null };
const rule = (when: string, result: object) => ({ when, result });
const watch = (when: string, subject: string | null, threshold: number | null) =>
  ({ id: "check", when, subject, threshold, ticks: 200, rearm: true });

for (const wiki of [false, true]) {
  const tool = wiki ? wikiPlanTool : planTool;
  // Match the pinned Responses adapter. Its strict pass removes min/max
  // annotations, so check the final wire shape independently of the parser.
  const base = sanitizeSchemaForOpenAIResponses(toolWireSchema(tool), { repairArrayItems: true });
  const adapted = adaptSchemaForStrict(base, !!tool.strict);
  const raw = z.fromJSONSchema(JSON.parse(JSON.stringify(tool.parameters)));
  const wire = z.fromJSONSchema(JSON.parse(JSON.stringify(adapted.schema)));
  const variant = wiki ? "wiki" : "ordinary";
  function check(change: object, valid: boolean, enforceOnWire = true) {
    const request = { ...submission({}), ...(wiki ? { reference: null } : {}), ...change };
    const context = JSON.stringify(change);
    expect(raw.safeParse(request).success, context).toBe(valid);
    if (enforceOnWire) expect(wire.safeParse(request).success, context).toBe(valid);
    const plan = parsePlan(request, true, false, wiki);
    expect(typeof plan !== "string", context).toBe(valid);
    return typeof plan === "string" ? undefined : plan;
  }

  test(variant + " plan retains provider strict mode with a closed object root", () => {
    expect(adapted.strict).toBeTrue();
    expect(adapted.schema).toMatchObject({ type: "object", additionalProperties: false });
    expect(validateSchemaCompatibility(adapted.schema, "openai-strict").violations).toEqual([]);
    expect(findStrictToolSchemaViolation(adapted.schema)).toBeNull();
  });

  test(variant + " standing authority cannot add actions or spend through a new job", () => {
    const valid = { radius:24, ticks:1200, cuts:0, placements:0 };
    check({standing:null}, true);
    check({standing:"off"}, true);
    check({standing:valid}, true);
    check({standing:{...valid,radius:1,ticks:1}}, true);
    for (const change of [{radius:0},{radius:25},{cuts:1},{placements:1},{attack:true},{job:"existing"}])
      check({standing:{...valid,...change}}, false);
    for (const ticks of [0,1201,1.5]) check({standing:{...valid,ticks}}, false, false);
  });

  test(variant + " direct orders expose short names and counts through strict adaptation", () => {
    const task = (result: object) => ({ result, path: ["Explore"], label: "Reach", dependsOnPrevious: false });
    const reach = { outcome: "reach", landmark: "ledge", at: point, radius: 3 };
    const hunt = { outcome: "engage", hunt: "blaze", gain: 2, at: null };
    const pair = (result: object) => ({ tasks: [task(hunt), task(result)] });
    for (const result of [{ ...reach, radius: 0 }, { ...reach, radius: 65 },
      { outcome: "use", eye: "search", maxThrows: 9, keepEyes: 10 },
      { outcome: "use", barter: "piglin", maxIngots: 0, at: point },
      { outcome: "supply", freeSlots: 37 }]) check(pair(result), false);
    check({ ...pair(reach), encounter: { job: "$2", target: "enderman", arrows: 1, keepArrows: 1, ticks: 64, radius: 4 } }, false);
    check(pair({ ...hunt, gain: 2304, hunt: "minecraft:blaze" }), true);
    check(pair({ ...seek, purpose: "a".repeat(68) }), true);
    check(pair({ ...reach, landmark: "b".repeat(85) }), true);
    // The pinned decoder used to follow a reference to the 100-character
    // title and lose the smaller maxLength alongside it.
    check(pair({ ...seek, purpose: "a".repeat(69) }), false, false);
    check(pair({ ...reach, landmark: "b".repeat(86) }), false, false);
    const sent = JSON.stringify(adapted.schema);
    for (const hint of ["68 characters", "85 characters", "1–2304", "lowercase"]) expect(sent).toContain(hint);
  });

  test(variant + " exit walks are bounded alternatives only and never carry a blind bearing", () => {
    const exit = { outcome: "survey", walkExits: 8 };
    const reserve = (next: object) => ({ onEnd: [{ job: "flight", when: "stopped", next }] });
    const plan = check(reserve(exit), true);
    expect(plan?.onEnd?.[0]?.next).toEqual({ kind: "explore", target: "seek:Nearby exits", count: 8,
      x: null, y: null, z: null });
    check(reserve({ ...exit, walkExits: 64 }), false);
    check(reserve({ ...exit, bearing: point }), false);
    check({ fieldWork: [rule("idle", exit)] }, false);
  });

  test(variant + " only the explicit bounded masonry grant can authorize a conditional cut", () => {
    const probe = { outcome: "survey", stronghold: "portal_room", clearEntrance: "probe" };
    const follow = (next: object) => ({ onEnd: [{ job: "return", when: "success", next }] });
    expect(check(follow(probe), true)?.onEnd?.[0]?.next).toEqual({ kind: "search_rooms",
      target: "portal_room:probe", count: 1, x: null, y: null, z: null });
    for (const clearEntrance of [false, true, "roof", "tunnel"])
      check(follow({ ...probe, clearEntrance }), false);
    check(follow({ ...probe, at: point }), false);
    check({ fieldWork: [rule("idle", probe)] }, false);
    check({ fieldWork: [rule("nearby", probe)] }, false);
  });

  test(variant + " field permissions cannot carry a point, widen a local grant or authorize a direct operation", () => {
    for (const bad of [
      rule("nearby", { ...gather, at: point }), rule("idle", { ...seek, bearing: point }),
      rule("if_partial", { ...seek, bearing: point }), rule("nearby", seek),
      rule("idle", { outcome: "reach", landmark: "path", at: point, radius: 2 }),
      rule("idle", { outcome: "survey", branch: "iron", nearY: 16 }),
      rule("nearby", { outcome: "survey", cave: "iron", nearY: 16 }),
      rule("nearby", { ...gather, item: "food" }), rule("idle", { ...gather, item: "tnt" }),
      rule("idle", { ...gather, stock: 65 }), rule("idle", { ...gather, item: "water", stock: 2 }),
      rule("idle", { ...gather, by: "craft", item: "torch", stock: 1 }),
      rule("idle", { ...gather, by: "craft", item: "tnt", stock: 1 }),
      rule("nearby", { ...gather, by: "craft", item: "bucket", stock: 1 }),
      rule("idle", { ...gather, by: "smelt", item: "charcoal" }),
      rule("idle", { outcome: "use", eye: "search", maxThrows: 3, keepEyes: 12 }),
      rule("if_partial", gather), rule("if_partial", { outcome: "survey", scout: "surface", blocks: 32 }),
    ]) check({ fieldWork: [bad] }, false);
    check({ fieldWork: [rule("if_partial", seek), rule("idle", gather)] }, false);
    check({ fieldWork: [rule("if_partial", seek), rule("if_partial", { ...seek, blocks: 10 })] }, false, false);
    check({ fieldWork: [rule("if_partial", { ...seek, blocks: 0 })] }, false, false);
    check({ fieldWork: [rule("idle", { ...seek, blocks: 513 })] }, false, false);
    check({ onEnd: [{ job: "last", when: "stopped", next: { ...seek, blocks: 12 } }] }, true, true);
    check({ onEnd: [{ job: "last", when: "success", next: { ...seek, blocks: 513 } }] }, false, false);
    expect(typeof parsePlan({ ...submission({}), fieldWork: [rule("if_partial", seek)],
      onEnd: [{ job: "last", when: "success", next: seek }] }, true, false)).toBe("string");
  });

  test(variant + " retains existing local supplies, portals, surveys and positioned direct work", () => {
    for (const when of ["nearby", "idle"]) {
      for (const item of ["iron", "coal", "diamond", "flint", "stone", "logs", "minecraft:logs", "water"])
        check({ fieldWork: [rule(when, { ...gather, item, stock: item === "water" ? 1 : 64 })] }, true);
      for (const portal of ["either", "frame", "shore"])
        check({ fieldWork: [rule(when, { outcome: "shape", portal })] }, true);
      check({ fieldWork: [rule(when, { outcome: "survey", cave: "lava", nearY: -64 })] }, true);
    }
    for (const item of ["crafting_table", "furnace", "stone_pickaxe", "iron_pickaxe", "stone_axe",
      "bucket", "minecraft:bucket", "flint_and_steel", "shield", "torch"])
      check({ fieldWork: [rule("idle", { ...gather, by: "craft", item, stock: item === "torch" ? 4 : 1 })] }, true);
    for (const item of ["raw_gold", "raw_iron", "raw_copper", "raw_meat", "sand"])
      check({ fieldWork: [rule("idle", { ...gather, by: "smelt", item })] }, true);
    for (const result of [{ ...gather, item: "food" }, { outcome: "survey", cave: "diamond", nearY: 320 },
      { outcome: "survey", scout: "lava", blocks: 0 }, { ...seek, blocks: 0 }])
      check({ fieldWork: [rule("idle", result)] }, true);
    check({ fieldWork: [rule("if_partial", { ...seek, blocks: 512 })] }, true);
    check({ fieldWork: [] }, true);
    const direct = check({
      tasks: [{ label: "mine", path: ["supplies"], dependsOnPrevious: false, result: { ...gather, at: point } }],
      onEnd: [{ job: "$1", when: "partial", next: { ...seek, bearing: point } }],
      fieldWork: [rule("nearby", gather), rule("idle", seek), rule("idle", { ...gather, item: "food" })],
    }, true);
    expect(direct?.tasks[0]).toMatchObject(point);
    expect(direct?.onEnd?.[0]?.next).toMatchObject(point);
    expect(direct?.fieldWork?.[0]).toEqual({ when: "nearby", kind: "mine_ore", target: "iron", count: 5 });
  });

  test(variant + " watches pair each event with the right subject and threshold units", () => {
    const observation = (w: object) => ({ observation: { read: null, watches: [w], remove: null } });
    for (const w of [
      watch("health_below", "health", 12), watch("health_below", null, 21), watch("health_below", null, null),
      watch("stalled", "work", 120), watch("stalled", null, null), watch("sighted", null, 12),
      watch("sighted", "blaze", 13), watch("stock_changed", "coal", 4), watch("place_changed", null, null),
      watch("receipt", "craft", 20),
    ]) check(observation(w), false);
    check(observation(watch("stalled", null, 2401)), false, false);
    check({ observation: { watches: null, remove: null, read: [{ view: "places", subject: null, dimension: null,
      near: null, radius: null, since: null, until: null, outcome: null, sort: null, limit: 1,
      cursor: "0123456789abcdef01234567-1" }] } }, false);
    for (const w of [
      watch("health_below", null, 1), watch("health_below", null, 20), watch("stalled", null, 2400),
      ...[5, 12, 28, 56].map(n => watch("sighted", "blaze", n)), watch("place_changed", "spawner", null),
      watch("stock_changed", "iron_ingot", null), watch("receipt", null, null), watch("receipt", "craft", null),
    ]) check(observation(w), true);
  });
}

test("portable observations can still omit only nullable watch fields", () => {
  const common = { id: "one", ticks: 80, rearm: false };
  expect(parseObservation({ watches: [{ ...common, when: "stalled", threshold: 40 }] }))
    .toMatchObject({ watches: [{ subject: null, threshold: 40 }] });
  expect(parseObservation({ watches: [{ ...common, when: "receipt" }] }))
    .toMatchObject({ watches: [{ subject: null, threshold: null }] });
  expect(typeof parseObservation({ watches: [{ ...common, when: "sighted", threshold: 12 }] })).toBe("string");
});
