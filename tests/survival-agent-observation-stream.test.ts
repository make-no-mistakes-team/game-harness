import { afterEach, expect, spyOn, test } from "bun:test";
import * as fs from "node:fs/promises";
import { chmod, link, mkdtemp, rename, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { ObservationMemory, parseInspection, parseObservation } from "../src/strategist/observation.ts";
import { ObservationStream } from "../src/strategist/observation-stream.ts";

const temporary: string[] = [];
afterEach(async () => {
  for (const dir of temporary.splice(0)) await rm(dir, { recursive: true, force: true });
});
const base = { v: 1, run: "one", actor: "actor", life: 1, visit: 1, dimension: "minecraft:overworld" as const, x: 0, y: 65, z: 8 };
const frame = (tick: number, through: number, lost = 0) => ({
  ...base, tick, food: 20, health: 20, inventory: { blaze_rod: 1 }, tools: { stable: true },
  facts: { v: 1, actor: base.actor, through, lost, criticalLost: 0, failed: false },
});
const fact = (seq: number, kind: string, data: object, tick = seq, source = "execution", critical = true) =>
  ({ ...base, tick, seq, kind, source, critical, data });
const first = fact(1, "visit", { reason: "spawn" }, 1, "client");
const landmark = (seq: number, change = "seen") =>
  fact(seq, "landmark", { change, subject: "spawner", x: 3, y: 45, z: 2 }, seq, "observed", false);
const contact = (seq: number, change: string, dist: number) => fact(seq, "contact", {
  subject: "blaze", type: "hostile", episode: 1, firstTick: 2, lastTick: seq, closest: dist, dist, change, x: dist, y: 65, z: 8,
}, seq, "visible");
const watch = { when: "sighted", id: "blazes", subject: "blaze", threshold: 12, ticks: 200, rearm: true };
const privateFile = (file: string, content: string) => writeFile(file, content, { mode: 0o600 });

async function fixture() {
  const dir = await mkdtemp(join(tmpdir(), "observations-"));
  temporary.push(dir);
  const metadata = join(dir, "facts.json");
  const file = (segment = 1) => join(dir, "facts-" + segment + ".jsonl");
  async function commit(records: ReturnType<typeof fact>[], options: { closed?: boolean; segment?: number; tail?: string } = {}) {
    const last = records.at(-1)!;
    const text = records.map(f => JSON.stringify(f) + "\n").join("");
    const segment = options.segment ?? 1;
    await privateFile(file(segment), text + (options.tail ?? ""));
    const header = { ...base, tick: last.tick, segment, bytes: Buffer.byteLength(text), through: last.seq, closed: !!options.closed };
    await privateFile(metadata, JSON.stringify(header));
    return header;
  }
  return { dir, metadata, file, commit };
}
function ask() {
  const parsed = parseObservation({ watches: [watch] });
  if (typeof parsed === "string") throw new Error(parsed);
  return parsed;
}
function inspect(m: ObservationMemory, ...queries: unknown[]) {
  const parsed = parseInspection({ queries });
  if (typeof parsed === "string") throw new Error(parsed);
  const result = m.inspect(parsed);
  if ("error" in result) throw new Error(result.error);
  return result.results;
}

test("a pickup during an unsettled observation needs an actual same-visit inventory delta", async () => {
  const { dir, commit } = await fixture();
  const memory = new ObservationMemory();
  const stock = (seq: number, amount: number) => fact(seq, "inventory",
    { stable: true, baseline: false, delta: { blaze_rod: amount }, pickUses: 40 }, seq, "inventory");
  await commit([first]);
  await memory.sample(dir, { ...frame(1, 1), inventory: {}, tools: { stable: false } });
  const basis = memory.view();
  expect(memory.stockChange(basis, "blaze_rod")).toBeUndefined();
  await commit([first, stock(2, 1)]);
  expect((await memory.sample(dir, frame(3, 2))).ready).toBeTrue();
  expect(memory.stockChange(basis, "blaze_rod")).toBe(1);
  expect(memory.stockChange(basis, "ender_pearl")).toBe(0);
  await commit([first, stock(2, 1), stock(3, -1)]);
  await memory.sample(dir, { ...frame(4, 3), inventory: {} });
  expect(memory.stockChange(basis, "blaze_rod")).toBe(0);
  memory.observe({ ...frame(5, 3), visit: 2 });
  expect(memory.stockChange(basis, "blaze_rod")).toBeUndefined();
});

test("a brief contact between snapshots is delivered through admission with its closest approach and loss", async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  await commit([first], { tail: '{"seq":2,' });
  expect(await m.sample(dir, frame(1, 1))).toMatchObject({ ready: true, through: 1 });
  const basis = m.view();
  await commit([first, contact(2, "seen", 21), contact(3, "range", 8), contact(4, "range", 4), contact(5, "lost", 4)]);
  expect((await m.sample(dir, frame(16, 5))).ready).toBeTrue();
  expect(m.pending()).toBeFalse();
  expect(m.accept(basis, ask())).toMatchObject({ admitted: true, incomplete: [] });
  expect(m.view().notices[0]).toMatchObject({ firstTick: 3, latestTick: 5, closest: 4, current: "contact_lost", count: 1 });
  const history = inspect(m, { view: "encounters", subject: "blaze", sort: "earliest" })[0];
  expect(history?.rows?.map(r => r.outcome)).toEqual(["seen", "range", "range", "lost"]);
  expect(history?.rows?.some(r => r.presence === "current")).toBeFalse();
  expect(m.pending()).toBeTrue();
  m.accept(m.view());
  expect(m.pending()).toBeFalse();
});

test("an already present episode outside the snapshot target list triggers at registration only once", async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  const prefix = [first, contact(2, "seen", 11.7)];
  await commit(prefix);
  await m.sample(dir, frame(3, 2));
  await m.sample(dir, frame(12, 2));
  m.accept(m.view(), ask());
  expect(m.view().notices[0]).toMatchObject({ firstTick: 2, count: 1, current: "unknown" });
  m.accept(m.view());
  prefix.push({ ...contact(3, "range", 12.2), tick: 13 }, { ...contact(4, "range", 11.6), tick: 14 });
  await commit(prefix);
  expect((await m.sample(dir, frame(15, 4))).ready).toBeTrue();
  expect(m.pending()).toBeFalse();
  prefix.push({ ...contact(5, "range", 15), tick: 16 }, { ...contact(6, "range", 7), tick: 17 });
  await commit(prefix);
  expect((await m.sample(dir, frame(18, 6))).ready).toBeTrue();
  expect(m.view().notices[0]).toMatchObject({ count: 1, latestTick: 17 });
});

test("shared terminal stock cannot erase within-window damage, healing, gain, expense or furnace custody", async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  await commit([first]);
  await m.sample(dir, frame(1, 1));
  const request = parseObservation({ watches: [
    { id: "hurt", when: "health_below", threshold: 10, ticks: 120, rearm: true },
    { id: "rod", when: "stock_changed", subject: "blaze_rod", ticks: 120, rearm: true },
  ] });
  if (typeof request === "string") throw new Error(request);
  m.accept(m.view(), request);
  const stock = (seq: number, delta: number, baseline: boolean, stable: boolean) =>
    fact(seq, "inventory", { baseline, stable, delta: { blaze_rod: delta } }, seq, "inventory");
  const furnace = { phase: "cooking", item: "raw_iron", outstanding: [{ site: [4, 12, 5], item: "raw_iron", count: 9 }] };
  await commit([first, stock(2, 1, true, true), stock(3, -1, false, false), stock(4, 1, false, true),
    fact(5, "body", { health: 6, damage: 14, fire: true }, 5, "client"),
    fact(6, "owner", { owner: "safety", workId: "work_1" }), fact(7, "effect", { area: "furnace", ...furnace }),
    stock(8, -1, false, true), fact(9, "body", { health: 20, healed: 14, fire: false }, 9, "client")]);
  const snapshot = { ...frame(15, 9), effects: { furnace } };
  await m.sample(dir, snapshot);
  const initial = m.view();
  expect(initial.healthLow).toBe(6);
  expect(initial.changes.some(e => e.details?.fire === true)).toBeTrue();
  expect(initial.notices.find(n => n.id === "rod")?.count).toBe(2);
  expect(initial.notices.find(n => n.id === "hurt")?.lowestHealth).toBe(6);
  expect(initial.unsettled[0]).toMatchObject({ subject: "raw_iron", details: { count: 9 } });
  expect((await m.sample(dir, snapshot)).ready).toBeTrue();
  expect(m.view()).toEqual(initial);
  const summary = inspect(m, { view: "effects", subject: "blaze_rod", sort: "summary" })[0]?.summary;
  expect(summary).toMatchObject({ gained: 1, decreased: 1 });
  m.accept(initial);
  expect(m.view().unsettled).toEqual(initial.unsettled);
});

test("declared delivery holes withhold ambiguous replay and do not conceal a later real sighting", async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  await commit([first]);
  await m.sample(dir, frame(1, 1));
  const basis = m.view();
  const prefix = [first, contact(2, "seen", 8), fact(5, "gap", { from: 3, to: 5, critical: 0 }, 5, "journal", false)];
  await commit(prefix);
  expect(await m.sample(dir, frame(5, 5, 3))).toMatchObject({ ready: true, gaps: 3 });
  expect(m.accept(basis, ask())).toMatchObject({ incomplete: ["blazes"] });
  expect(m.view().coverage).toBe("incomplete");
  expect(m.view().lastGap?.details).toEqual({ from: 3, to: 5, critical: 0 });
  expect(m.pending()).toBeFalse();
  await commit([...prefix, contact(6, "seen", 8)]);
  await m.sample(dir, frame(6, 6, 3));
  expect(m.pending()).toBeTrue();
});

test("full records across rotation, duplicate delivery, and final closure are joined before export", async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  await commit([first, first]);
  await m.sample(dir, frame(1, 1));
  await commit([landmark(2)], { segment: 2 });
  await m.sample(dir, frame(2, 2));
  expect(m.exportHistory().places[0]?.kind).toBe("spawner");
  expect((await m.close(dir)).ready).toBeFalse();
  await commit([landmark(2), landmark(3, "removed")], { segment: 2, closed: true });
  const final = await m.close(dir);
  expect(final).toMatchObject({ ready: true, through: 3, actor: "actor", closed: true, x: 0, y: 65, z: 8, tick: 3 });
  expect(m.exportHistory().places).toEqual([]);
});

test("a marker replaced after open is re-read before accepting a pose predating a critical change", async () => {
  const { dir, commit, metadata } = await fixture();
  const m = new ObservationMemory();
  const initial = await commit([first]);
  await commit([first, fact(2, "body", { health: 6, damage: 14 }, 2, "client")]);
  const next = join(dir, "pending-marker");
  await rename(metadata, next);
  await privateFile(metadata, JSON.stringify(initial));
  const open = fs.open;
  let markerOpens = 0;
  const spy = spyOn(fs, "open").mockImplementation(async (path, flags, mode) => {
    const handle = await open(path, flags, mode);
    if (path === metadata && ++markerOpens === 1) await rename(next, metadata);
    return handle;
  });
  try {
    const old = await m.sample(dir, frame(1, 1));
    expect(markerOpens).toBeGreaterThan(0);
    expect(old).toMatchObject({ failed: false, ready: false, reason: "newer_critical_evidence" });
    expect(markerOpens).toBe(2);
    expect(await m.sample(dir, { ...frame(2, 2), health: 6 })).toMatchObject({ ready: true, through: 2 });
    expect(m.view().healthLow).toBe(6);
  } finally { spy.mockRestore(); }
});

test("repeated marker replacement yields to the next sample without ever indexing an unlinked file", async () => {
  const { dir, commit, metadata } = await fixture();
  const m = new ObservationMemory();
  const header = await commit([first, landmark(2)]);
  const open = fs.open;
  const spy = spyOn(fs, "open").mockImplementation(async (path, flags, mode) => {
    const handle = await open(path, flags, mode);
    if (path === metadata) {
      const next = join(dir, "pending-marker");
      await privateFile(next, JSON.stringify(header));
      await rename(next, metadata);
    }
    return handle;
  });
  try {
    expect(await m.sample(dir, frame(2, 2))).toMatchObject({ failed: false, ready: false, reason: "marker_replaced" });
    expect(m.exportHistory().places).toEqual([]);
  } finally { spy.mockRestore(); }
  expect(await m.sample(dir, frame(2, 2))).toMatchObject({ failed: false, ready: true, through: 2 });
  expect(m.exportHistory().places[0]?.kind).toBe("spawner");
});

for (const name of ["marker", "segment"]) test("reject a hard-linked " + name, async () => {
  const { dir, commit, metadata, file } = await fixture();
  await commit([first]);
  await link(name === "marker" ? metadata : file(), join(dir, "other-name"));
  const m = new ObservationMemory();
  expect(await m.sample(dir, frame(1, 1))).toMatchObject({ failed: true, ready: false });
});

test("only witnessed removal retires an iron site from leads, current options and handoff", async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  const removed = fact(2, "landmark", { subject: "iron", change: "removed", x: 7, y: 58, z: 2 }, 4, "observed", false);
  const deposits = (ageTicks?: number) => ({
    oreDeposits: { iron: { sites: [{ pos: [7, 58, 2], ageTicks, access: "walk", seen: 1 }] } },
  });
  await commit([first]);
  await m.sample(dir, { ...frame(2, 1), environment: deposits(1) });
  const site = m.view().leads[0]!;
  expect(site.subject).toBe("iron");
  expect(site.ageTicks).toBe(1);
  await m.sample(dir, frame(3, 1)); // Outside the current list, no changed cell.
  expect(m.view().leads[0]?.site).toBe(site.site);
  expect(m.exportHistory().places[0]).toMatchObject({ kind: "iron", x: 7, y: 58, z: 2, tick: 1 });
  await commit([first, removed]);
  await m.sample(dir, frame(4, 2));
  expect(m.view().leads).toEqual([]);
  expect(m.exportHistory().places).toEqual([]);
  // Neither an older, same-tick nor undated estimate can overrule witnessed air.
  for (const [tick, age] of [[5, 3], [6, 2], [7, undefined]] as const) {
    await m.sample(dir, { ...frame(tick, 2), environment: deposits(age) });
    expect(m.view().leads).toEqual([]);
    expect(inspect(m, { view: "options", subject: "iron" })[0]?.total).toBe(0);
    expect(m.exportHistory().places).toEqual([]);
  }
  const [options, old] = inspect(m, { view: "options", subject: "iron" }, { view: "events", subject: site.ref });
  expect(options?.total).toBe(0);
  expect(old?.rows?.[0]?.presence).toBe("superseded");
  await m.sample(dir, { ...frame(8, 2), environment: deposits(0) });
  expect(m.view().leads[0]?.site).toBe(site.site);
  expect(inspect(m, { view: "options", subject: "iron" })[0]?.total).toBe(1);
  expect(m.exportHistory().places[0]?.tick).toBe(8);
});

test("removal applies to exactly the reported resource, dimension and cell", async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  const p = { x: 1, y: 55, z: 7 };
  const iron = { dimension: "minecraft:the_nether", kind: "iron", tick: 8, ...p } as const;
  expect(m.importHistory({ v: 1, places: [iron], passages: [] })).toBeTrue();
  const site = { pos: [p.x, p.y, p.z], ageTicks: 1, seen: 1 };
  await commit([first]);
  await m.sample(dir, { ...frame(10, 1), environment: { oreDeposits: {
    iron: { sites: [site, { ...site, pos: [1, 53, 7] }] }, diamond: { sites: [site] },
  } } });
  await commit([first, fact(2, "landmark", { subject: "iron", change: "removed", ...p }, 11, "observed", false)]);
  await m.sample(dir, frame(12, 2));
  const history = m.exportHistory();
  expect(history.places).toContainEqual(iron);
  expect(history.places).toContainEqual({ ...p, kind: "diamond", dimension: base.dimension, tick: 9 });
  expect(history.places).toContainEqual({ ...p, y: 53, kind: "iron", dimension: base.dimension, tick: 9 });
  expect(history.places).toHaveLength(3);
});

test("newer hazards and delayed commits do not combine future evidence with the old pose", async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  const records = [first];
  await commit(records);
  await m.sample(dir, frame(1, 1));
  for (let n = 2; n <= 6; n += 2) {
    records.push(fact(n, "body", { health: 20 - n, damage: 2 }, n, "client"));
    await commit(records);
    expect(await m.sample(dir, frame(n - 1, n - 1))).toMatchObject({ ready: false, reason: "newer_critical_evidence" });
    expect(m.view().tick).toBe(n - 1);
    records.push(landmark(n + 1));
    const publish = delay(20).then(() => commit(records));
    expect(await m.sample(dir, { ...frame(n + 1, n + 1), health: 20 - n })).toMatchObject({ ready: true, through: n + 1 });
    await publish;
    expect(m.view().healthLow).toBe(20 - n);
  }
  expect((await m.sample(dir, frame(1, 1))).reason).toBe("older_snapshot");
});

test("a stuck actor journal reaches a bounded refusal with no gameplay or provider needed", async () => {
  const { dir } = await fixture();
  let now = 0;
  const stream = new ObservationStream(() => now);
  expect((await stream.read(dir, frame(1, 1))).status).toMatchObject({ failed: false, reason: "awaiting_journal" });
  now = 11_000;
  expect((await stream.read(dir, frame(2, 2))).status).toMatchObject({ failed: true, reason: "journal_stalled" });
});

for (const [label, invalid] of [
  ["wrong actor", { ...landmark(2), actor: "other" }],
  ["wrong run", { ...landmark(2), run: "other" }],
  ["wrong visit", { ...landmark(2), visit: 3 }],
  ["skipped sequence", landmark(3)],
  ["conflicting sequence", landmark(1)],
  ["invalid payment", fact(2, "inventory", { stable: true, delta: { blaze_rod: "unknown" } }, 2, "inventory")],
  ["invalid receipt", fact(2, "receipt", { outcome: "completed" })],
  ["missing critical evidence", fact(2, "gap", { from: 2, to: 2, critical: 1 }, 2, "journal")],
] as const) test("fail closed on " + label, async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  await commit([first, invalid]);
  expect(await m.sample(dir, frame(3, invalid.seq))).toMatchObject({ failed: true, ready: false });
  await commit([first]);
  expect((await m.sample(dir, frame(1, 1))).failed).toBeTrue();
  expect(m.exportHistory().places).toEqual([]);
});

test("a live actor cannot silently revert to snapshot-only evidence", async () => {
  const { dir, commit } = await fixture();
  const m = new ObservationMemory();
  await commit([first]);
  expect((await m.sample(dir, frame(1, 1))).ready).toBeTrue();
  const { facts, ...missing } = frame(2, 1);
  expect(await m.sample(dir, missing)).toMatchObject({ failed: true, reason: "actor_stream_mismatch" });
  expect(m.view().tick).toBe(1);
});

test("linked and non-private journal segments fail before any row enters memory", async () => {
  const { dir, commit, file, metadata } = await fixture();
  await commit([first]);
  await chmod(file(), 0o644);
  expect((await new ObservationMemory().sample(dir, frame(1, 1))).failed).toBeTrue();
  await rm(file());
  await symlink(metadata, file());
  expect((await new ObservationMemory().sample(dir, frame(1, 1))).failed).toBeTrue();
});
