import { expect, test } from "bun:test";
import {
  ObservationMemory, inspectWorldTool, isObservationHistory, observationParameter, parseInspection, parseObservation,
} from "../src/strategist/observation.ts";

const overworld = "minecraft:overworld";
const nether = "minecraft:the_nether";
const state = (tick: number) => ({
  run: "one", life: 1, dimension: overworld, visit: 1, tick,
  x: 5, y: 64, z: 2, health: 20, food: 17, inventory: { blaze_rod: 1 }, tools: { stable: true },
});
const site = (kind: string, y: number) => ({ kind, x: 3, y, z: 4, ageTicks: 1 });
function read(m: ObservationMemory, ...queries: unknown[]) {
  const parsed = parseInspection({ queries });
  if (typeof parsed === "string") throw new Error(parsed);
  const result = m.inspect(parsed);
  if ("error" in result) throw new Error(result.error);
  return result;
}
function ask(value: unknown) {
  const parsed = parseObservation(value);
  if (typeof parsed === "string") throw new Error(parsed);
  return parsed;
}
const contact = { id: "local", when: "sighted", subject: "blaze", threshold: 12, ticks: 200, rearm: true };

test("the strict tool and future views use the same bounded selector language", () => {
  expect(inspectWorldTool.name).toBe("inspect_world");
  function checkSchema(value: unknown) {
    if (!value || typeof value !== "object") return;
    if ("properties" in value) {
      expect(value).toHaveProperty("additionalProperties", false);
      expect(value).toHaveProperty("required", Object.keys(value.properties as object));
    }
    for (const child of Object.values(value)) checkSchema(child);
  }
  checkSchema(inspectWorldTool.parameters);
  checkSchema(observationParameter);
  const good = { view: "places", subject: "spawner", limit: 2 };
  for (const query of [
    { ...good, limit: 0 }, { ...good, limit: 1.5 }, { ...good, limit: Number.MAX_SAFE_INTEGER+1 }, { ...good, run: "foreign" }, { ...good, subject: "../private" },
    { ...good, dimension: "any" }, { ...good, since: 9, until: 8 }, { ...good, radius: -1 },
    { ...good, sql: "untrusted" }, { view: "raw" }, { view: "chunk" }, { view: "move" },
  ]) {
    expect(typeof parseInspection({ queries: [query] })).toBe("string");
    expect(typeof parseObservation({ read: [query] })).toBe("string");
  }
  expect(typeof parseInspection({ queries: Array(5).fill(good) })).toBe("string");
  expect(parseObservation(null)).toBeNull();
  for (const watches of [[contact, contact], [{ ...contact, threshold: 13 }],
    [{ ...contact, attack: true }], [{ ...contact, ticks: 0 }], Array(7).fill(contact)])
    expect(typeof parseObservation({ watches })).toBe("string");
  expect(typeof parseObservation({ watches: [contact], remove: ["local"] })).toBe("string");
});

test("a full history still detects a new pickup until relevant evidence leaves the window", () => {
  const memory = new ObservationMemory();
  for (let tick = 1; tick <= 2_100; tick++)
    memory.observe({ ...state(tick), health: 19 + tick % 2 });
  const basis = memory.view();
  expect(basis.evicted).toBeGreaterThan(0);
  const carried = { blaze_rod: 2 };
  memory.observe({ ...state(2_101), inventory: carried });
  expect(memory.view().evicted).toBeGreaterThan(basis.evicted);
  expect(memory.stockChange(basis, "blaze_rod")).toBe(1);
  for (let tick = 2_102; tick <= 4_300; tick++)
    memory.observe({ ...state(tick), health: 19 + tick % 2, inventory: carried });
  expect(memory.stockChange(basis, "blaze_rod")).toBeUndefined();
});

test("the same end state retains a health dip, gain and subsequent decrease through an unsettled cursor", () => {
  const memory = new ObservationMemory();
  memory.observe(state(1));
  memory.accept(memory.view());
  memory.observe({ ...state(20), health: 7, inventory: { blaze_rod: 2 } });
  memory.observe({ ...state(30), inventory: {}, tools: { stable: false } });
  expect(memory.view().stable).toBeFalse();
  expect(read(memory, { view: "effects" }).results[0]?.total).toBe(1);
  memory.observe(state(45));
  const before = memory.view();
  expect(before.healthLow).toBe(7);
  expect(before.changes.filter(e => e.kind === "stock").map(e => e.details?.delta)).toEqual([1, -1]);
  const batch = read(memory, { view: "effects", subject: "blaze_rod", sort: "summary" },
    { view: "self", subject: "blaze_rod" }, { view: "events", subject: "health", since: "last-revision", sort: "summary" });
  expect(batch.results[0]?.summary).toMatchObject({ gained: 1, decreased: 1 });
  expect(batch.results[1]?.rows?.[0]?.details?.count).toBe(1);
  expect(batch.results[2]?.summary?.hp).toEqual([7, 20]);
  expect(Object.isFrozen(batch.results[1]?.rows?.[0]?.details)).toBeTrue();
  expect(memory.view()).toEqual(before);
  memory.observe({ ...state(55), health: 6 });
  memory.accept(before);
  expect(memory.view().healthLow).toBe(6);
  expect(memory.view().changes.map(e => e.tick)).toEqual([55]);
  expect(memory.accept(before).admitted).toBeFalse();
});

test("attempts preserve their actual approach, partial cuts and interrupted physical owner", () => {
  const memory = new ObservationMemory();
  const task = { id: "t1", kind: "explore", target: "seek:labels are not evidence" };
  const receipt = { ...task, outcome: "partial", detail: "40 cuts without an opening", tick: 20 };
  memory.observe({ ...state(1), activeTask: task, effort: { owner: "work", workId: task.id, workStallTicks: 0 } });
  memory.observe({ ...state(6), activeTask: task, effort: { owner: "safety", workId: task.id, workStallTicks: 0 },
    recentReceipts: [{ ...receipt, outcome: "interrupted", tick: 6 }] });
  memory.observe({ ...state(20), x: 19, effort: { owner: "idle" }, recentReceipts: [receipt],
    resourceExpedition: { netBlocks: 14, creditedBlocks: 8, targetBlocks: 64, cutsWithoutView: 40 } });
  memory.observe({ ...state(21), x: 20, recentReceipts: [receipt] });
  const view = memory.view();
  expect(view.changes.some(e => e.kind === "owner" && e.subject === "safety")).toBeTrue();
  expect(view.lastOutcome?.outcome).toBe("partial");
  const answers = read(memory, { view: "passages", outcome: "partial" }, { view: "passages", subject: "progress" },
    { view: "work", subject: "receipt" });
  expect(answers.results[0]?.rows?.[0]).toMatchObject({ from: [5, 64, 2], pos: [19, 64, 2], details: { cuts: 40 } });
  expect(answers.results[1]?.rows?.[0]?.details?.creditedBlocks).toBe(8);
  expect(answers.results[2]?.total).toBe(2);
  expect(JSON.stringify(answers)).not.toContain("labels are not evidence");
  expect(memory.exportHistory().passages.some(p => p.outcome === "partial")).toBeTrue();
});

test("distinct levels, a retained gate and a historical transfer do not imply a reverse path", () => {
  const m = new ObservationMemory();
  m.observe({ ...state(1), travelLeads: { nearest: [site("nether_portal", 64)] } });
  m.observe({ ...state(20), visit: 2, dimension: nether, x: -7, travelLeads: {
    nearest: [site("nether_fortress_clue", 45)], masonry: { highest: site("brick", 73), clearAbove: site("brick", 71) },
  } });
  m.observe({ ...state(30), visit: 2, dimension: nether, x: -6, travelLeads: { nearest: [] } });
  const batch = read(m, { view: "places", sort: "highest" }, { view: "passages", subject: "transfer" },
    { view: "places", dimension: overworld, subject: "nether_portal" }, { view: "places", subject: "nether_portal" });
  expect(batch.results[0]?.rows?.map(r => r.pos?.[1])).toEqual([73, 71, 64, 45]);
  expect(batch.results[0]?.rows?.[0]?.ageTicks).toBe(11);
  expect(batch.results[1]?.rows?.[0]).toMatchObject({ from: [5, 64, 2], pos: [-7, 64, 2], details: { fromDimension: overworld } });
  expect(batch.results[2]?.rows?.[0]?.presence).toBe("historical");
  expect(batch.results[3]?.presence).toBe("no_matching_evidence");
  const near = batch.results[0]?.rows?.[0]?.site;
  expect(read(m, { view: "places", near, radius: 3 }).results[0]?.total).toBe(2);
  expect(read(m, { view: "places", near, dimension: overworld }).results[0]?.error).toBe("unknown_site_in_dimension");
  expect(m.view().returnAnchor?.subject).toBe("arrival");
});

test("pages stay bound to the initial selection and revision, then expire on scope change", () => {
  const memory = new ObservationMemory();
  const nearest = [site("chest", 54), site("chest", 64), site("chest", 74)];
  memory.observe({ ...state(10), travelLeads: { nearest } });
  const q = { view: "places", subject: "chest", sort: "highest", limit: 1 };
  const first = read(memory, q);
  expect(read(memory, q)).toEqual(first);
  const cursor = first.results[0]!.cursor;
  expect(cursor).toBeTruthy();
  nearest[1]!.y = 120;
  memory.observe({ ...state(30), travelLeads: { nearest } });
  const second = read(memory, { ...q, cursor });
  expect(second.revision).toBe(first.revision);
  expect(second.latestRevision).toBeGreaterThan(first.revision);
  expect(second.results[0]?.rows?.[0]?.pos).toEqual([3, 64, 4]);
  expect(read(memory, { ...q, cursor, subject: "ore" }).results[0]?.error).toBe("expired_or_mismatched_cursor");
  memory.observe({ ...state(40), life: 2, visit: 2 });
  expect(read(memory, { ...q, cursor }).results[0]?.error).toBe("expired_or_mismatched_cursor");
});

test("a pinned page does not advertise an older carried count as current stock", () => {
  const m = new ObservationMemory();
  m.observe({ ...state(1), inventory: { blaze_rod: 1, ender_pearl: 2 } });
  const q = { view: "self", limit: 1 };
  const cursor = read(m, q).results[0]?.cursor;
  expect(cursor).toBeTruthy();
  m.observe({ ...state(2), inventory: { blaze_rod: 4 } });
  const row = read(m, { ...q, cursor }).results[0]?.rows?.[0];
  expect(row).toMatchObject({ subject: "blaze_rod", presence: "historical", details: { count: 1 } });
});

test("reads, subscriptions and watch delivery advance independently", () => {
  const m = new ObservationMemory();
  m.observe(state(5));
  const basis = m.view();
  m.observe({ ...state(10), targets: [{ target: "blaze", distance: 10 }] });
  m.observe(state(13));
  expect(m.pending()).toBeFalse();
  m.accept(basis, ask({ watches: [contact], read: [{ view: "encounters", subject: "blaze" }] }));
  expect(m.pending()).toBeTrue();
  const first = m.view();
  expect(first.notices[0]).toMatchObject({ id: "local", firstTick: 10, current: "unknown", count: 1 });
  expect(first.readings).toBeTruthy();
  read(m, { view: "encounters" });
  expect(m.view()).toEqual(first);
  m.observe({ ...state(15), targets: [{ target: "blaze", distance: 4 }] });
  m.accept(first);
  expect(m.pending()).toBeTrue();
  expect(m.view().notices[0]).toMatchObject({ count: 2, closest: 4, current: "visible" });
  m.accept(m.view());
  expect(m.pending()).toBeFalse();
  m.observe({ ...state(16), targets: [{ target: "blaze", distance: 5 }] });
  expect(m.pending()).toBeFalse();
  m.accept(m.view(), ask({ remove: ["local"], read: [] }));
  expect(m.view().readings).toBeNull();
  expect(m.view().watches).toEqual([]);
});

test("a current sighting can trigger immediately, a sound and an occluded estimate cannot", () => {
  const m = new ObservationMemory();
  m.observe({ ...state(5), combat: { threats: [{ kind: "blaze", occluded: true, dist: 4 }] },
    environment: { audioCues: [{ kind: "blaze", dir: "E", proximity: "near", x: 8, y: 4, z: 3 }] } });
  const request = ask({ watches: [{ ...contact, rearm: false }] });
  m.accept(m.view(), request);
  expect(m.pending()).toBeFalse();
  const heard = read(m, { view: "encounters", outcome: "heard" }).results[0]?.rows?.[0];
  expect(heard?.details).toEqual({ dir: "E", proximity: "near" });
  expect(heard?.pos).toBeUndefined();
  m.accept(m.view(), ask({ watches: [] }));
  m.observe({ ...state(10), targets: [{ target: "blaze", distance: 11 }] });
  m.accept(m.view(), request);
  expect(m.view().notices[0]?.current).toBe("visible");
  expect(m.view().watches).toEqual([]);
  m.accept(m.view());
  m.observe(state(11));
  m.observe({ ...state(15), targets: [{ target: "blaze", distance: 8 }] });
  expect(m.pending()).toBeFalse();
});

test("expiry and change predicates depend on evidence and time actually in control", () => {
  const m = new ObservationMemory();
  m.observe(state(1));
  const watch = { ticks: 20, rearm: false };
  m.accept(m.view(), ask({ watches: [
    { ...watch, id: "route", when: "stalled", threshold: 10 }, { ...watch, id: "danger", when: "health_below", threshold: 5 },
    { ...watch, id: "rod", when: "stock_changed", subject: "blaze_rod" },
    { ...watch, id: "lead", when: "place_changed", subject: "spawner" }, { ...watch, id: "result", when: "receipt" },
  ] }));
  m.observe({ ...state(10), effort: { owner: "safety", workStallTicks: 40 } });
  expect(m.pending()).toBeFalse();
  m.observe({ ...state(15), effort: { owner: "work", workStallTicks: 10 }, inventory: { blaze_rod: 3 },
    travelLeads: { nearest: [site("spawner", 56)] }, recentReceipts: [{ id: "a", kind: "hunt", outcome: "partial", tick: 15 }] });
  expect(m.view().notices.map(n => n.id)).toEqual(["route", "rod", "lead", "result"]);
  m.accept(m.view());
  m.observe({ ...state(21), health: 4 });
  expect(m.pending()).toBeFalse();
  expect(m.view().watches).toHaveLength(0);
});

for (const scope of [{ visit: 2 }, { life: 2 }, { dimension: nether }]) test("revoke old readings and watches on " + JSON.stringify(scope), () => {
  const m = new ObservationMemory();
  m.observe(state(10));
  const request = ask({ watches: [contact], read: [{ view: "self" }] });
  m.accept(m.view(), request);
  const before = m.view();
  m.observe({ ...state(15), ...scope, targets: [{ target: "blaze", distance: 2 }] });
  expect(m.accept(before, request).admitted).toBeFalse();
  expect(m.view()).toMatchObject({ watches: [], notices: [], readings: null });
  expect(m.observe({ ...state(25), run: "other" })).toBeFalse();
});

test("portable facts have an allowlisted shape and cannot become live observations or stock", () => {
  const m = new ObservationMemory();
  const hidden = "never-forward";
  const s = { ...state(30), run: hidden, modelNotes: hidden, secret: hidden, seed: hidden, diagnosticOreReveal: true,
    environment: { oreDeposits: { iron: { sites: [{ pos: [2, 4, 5], access: "walk" }] } } },
    travelLeads: { nearest: [{ ...site("spawner", 55), model: hidden }] } };
  m.observe(s);
  const history = m.exportHistory();
  expect(history.places).toHaveLength(1);
  expect(isObservationHistory(history)).toBeTrue();
  expect(JSON.stringify([m.view(), history, read(m, { view: "events" })])).not.toContain(hidden);
  const child = new ObservationMemory();
  for (const p of [{ ...history, id: hidden }, { ...history, places: [{ ...history.places[0], note: hidden }] },
    { ...history, places: [{ ...history.places[0], kind: "instructions" }] }, { ...history, places: Array(65).fill(history.places[0]) }])
    expect(child.importHistory(p)).toBeFalse();
  expect(child.importHistory(history)).toBeTrue();
  child.observe({ ...state(1), inventory: {} });
  const result = read(child, { view: "places" }, { view: "self", subject: "blaze_rod" });
  expect(result.results[0]?.rows?.[0]).toMatchObject({ presence: "historical", source: "parent", ageTicks: null });
  expect(result.results[1]?.total).toBe(0);
  expect(child.importHistory(history)).toBeFalse();
  expect(new ObservationMemory().exportHistory().places).toEqual([]);
});

test("a full brief excludes receipts individually and a later acceptance recovers every omitted outcome", () => {
  const m = new ObservationMemory();
  m.observe(state(1));
  m.accept(m.view());
  for (let t = 2; t <= 37; t++) {
    m.observe({ ...state(t), recentReceipts: [{ id: "job_" + t, kind: "navigate", outcome: t === 3 ? "interrupted" : "partial", tick: t }] });
  }
  const first = m.view();
  expect(first.omitted).toBeGreaterThan(0);
  expect(first.changes.some(e => e.outcome === "interrupted")).toBeTrue();
  const seen = new Set<string>();
  for (let i = 0; i < 10; i++) {
    const basis = m.view();
    for (const e of basis.changes) if (e.kind === "receipt") {
      expect(seen.has(e.ref)).toBeFalse();
      seen.add(e.ref);
    }
    m.accept(basis);
  }
  expect(seen.size).toBe(36);
  expect(read(m, { view: "work", subject: "receipt", sort: "summary" }).results[0]?.total).toBe(36);
});

test("a confirmed empty container supersedes its older lead without retiring a second nearby chest", () => {
  const m = new ObservationMemory();
  const nearest = [site("chest", 55), site("chest", 65)];
  m.observe({ ...state(4), travelLeads: { nearest } });
  const older = read(m, { view: "places", sort: "lowest" }).results[0]?.rows?.[0];
  const task = { id: "loot", kind: "interact_block", target: "chest", tick: 8, outcome: "completed" };
  m.observe({ ...state(9), travelLeads: { nearest }, recentReceipts: [
    { ...task, detail: "collected 3 at 3, 55, 4, container empty" },
  ] });
  const batch = read(m, { view: "places", sort: "lowest" }, { view: "events", subject: older?.ref });
  const updated = batch.results[0]?.rows?.[0];
  expect(updated).toMatchObject({ site: older?.site, outcome: "empty" });
  expect(batch.results[1]?.rows?.[0]).toMatchObject({ presence: "superseded", supersededBy: updated?.ref });
  expect(m.view().leads.map(f => f.pos)).toEqual([[3, 65, 4]]);
});

test("inspect work distinguishes logical and physical identities, including the last control estimate", () => {
  const m = new ObservationMemory();
  m.observe({ ...state(1), activeTask: { id: "active", kind: "smelt", target: "raw_iron" },
    modelOrders: [{ id: "logical", workId: "active", status: "retained" }],
    effort: { owner: "work", workId: "active", workTicks: 17, workStallTicks: 3 } });
  const before = read(m, { view: "work", subject: "logical" }, { view: "events", subject: m.view().owner?.ref });
  expect(before.results[0]?.rows?.[0]).toMatchObject({ kind: "disposition", workId: "active", outcome: "retained" });
  expect(before.results[1]?.rows?.[0]?.details).toMatchObject({ workTicks: 17, workStallTicks: 3 });
});

test("engagement, a witnessed drop and reported gain remain separate from observed stock change", () => {
  const m = new ObservationMemory();
  m.observe({ ...state(1), encounter: { id: "hunt", job: "trip", target: "blaze", status: "bound",
    baseline: 1, sawDrop: true, released: 2, shotsLeft: 1, entity: 73, stock: "private" },
    onEnd: [{ job: "trip", when: "partial", ready: false, eligible: true, next: { kind: "navigate", id: "option" } }] });
  const [engagement, option] = read(m, { view: "encounters", subject: "blaze" }, { view: "options", subject: "trip" }).results;
  expect(engagement?.total).toBe(1);
  expect(engagement?.rows?.[0]?.details).toEqual({ job: "trip", baseline: 1, sawDrop: true, released: 2, shotsLeft: 1 });
  expect(option?.rows?.[0]?.details).toEqual({ job: "trip", when: "partial", ready: false, eligible: true });
  m.observe({ ...state(15), inventory: { blaze_rod: 2 },
    recentReceipts: [{ id: "hunt", kind: "encounter", target: "blaze", tick: 12, outcome: "partial",
      detail: "interrupted, gained 1 blaze_rod of 2 requested" }] });
  const [past, effects] = read(m, { view: "encounters", subject: "blaze" }, { view: "effects", subject: "blaze_rod" }).results;
  expect(past?.rows?.[0]?.details).toMatchObject({ reportedGain: 1, requested: 2 });
  expect(past?.rows?.[1]?.presence).toBe("historical");
  expect(effects?.total).toBe(1);
  expect(effects?.rows?.[0]?.details?.delta).toBe(1);
});

test("a long survey retains a distinct return landmark and admitted outcomes under routine contact churn", () => {
  const m = new ObservationMemory();
  m.observe({ ...state(1), travelLeads: { nearest: [site("nether_portal", 70)] },
    recentReceipts: [{ id: "approach", kind: "navigate", outcome: "partial", tick: 1 }] });
  const basis = m.view();
  for (let i = 2; i < 600; i++) m.observe({ ...state(i),
    targets: ["cow", "pig", "bat", "creeper"].map(target => ({ target, distance: 18 })),
    travelLeads: { nearest: [{ ...site("building_clue", 61), x: i }] } });
  expect(m.view().evicted).toBeGreaterThan(0);
  expect(m.view().sites).toBeLessThanOrEqual(512);
  expect(m.view().returnAnchor?.subject).toBe("nether_portal");
  expect(m.view().lastOutcome?.workId).toBe("approach");
  expect(m.exportHistory().places.some(p => p.kind === "nether_portal")).toBeTrue();
  const readAll = read(m, ...["events", "work", "encounters", "places"].map(view => ({ view, limit: 8 })));
  expect(Buffer.byteLength(JSON.stringify(readAll))).toBeLessThan(8000);
  expect(m.accept(basis, ask({ watches: [contact] }))).toMatchObject({ incomplete: ["local"] });
});

test("requesting a longer list keeps the plan and paginates without enlarging the result", () => {
  const m = new ObservationMemory();
  const nearest = Array.from({length: 16}, (_,i) => site("chest", 50+i));
  m.observe({...state(10),travelLeads:{ nearest }});
  const q = {view:"places", subject:"chest", sort:"highest", limit:32};
  const page = read(m,q).results[0]!;
  expect(page.total).toBe(16);
  expect(page.rows).toHaveLength(8);
  expect(page.omitted).toBe(8);
  expect(page.cursor).toBeTruthy();
  const rest = read(m,{...q,cursor:page.cursor}).results[0]!;
  expect(rest.rows).toHaveLength(8);
  expect(rest.rows?.[0]?.ref).not.toEqual(page.rows?.[0]?.ref);
  expect(rest.omitted).toBe(0);
  expect(m.accept(m.view(),ask({read:[q]})).admitted).toBeTrue();
  const view = m.view().readings;
  if (!view || "error" in view) throw Error("missing reading");
  expect(view.results[0]?.rows).toHaveLength(8);
});

test("visible Fletchers are watchable leads without inferred offers", () => {
  const m = new ObservationMemory();
  m.observe(state(1));
  m.accept(m.view(), ask({ watches: [{ ...contact, subject: "fletcher" }] }));
  m.observe({ ...state(8), environment: { nearbyFletchers: [
    { x: 8, y: 64, z: 2, distance: 3, reachable: true, offers: ["untrusted"] },
  ] } });
  expect(m.view().notices[0]).toMatchObject({ firstTick: 8, current: "visible" });
  const result = read(m, { view: "encounters", subject: "fletcher" }).results[0];
  expect(result?.rows?.[0]).toMatchObject({ subject: "fletcher", outcome: "visible", pos: [8,64,2] });
  expect(result?.rows?.[0]?.details).toEqual({ type: "trader", dist: 3, reachable: true });
  m.observe(state(9));
  expect(m.view().notices[0]?.current).not.toBe("visible");
});
