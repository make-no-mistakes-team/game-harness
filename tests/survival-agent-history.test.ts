import { expect, test } from "bun:test";
import { appendFile, chmod, link, mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir as systemTmpdir } from "node:os";
import { realpathSync } from "node:fs";
import { join } from "node:path";
import { createApplication } from "../src/server/index.ts";
import { RunHistory, slots, videoRange } from "../src/server/history.ts";
import { PlanTimeline } from "../src/strategist/plan-timeline.ts";
import type { PlanRevision } from "../src/shared/plan.ts";

// macOS exposes temporary paths through the /var symlink.
const tmpdir = () => realpathSync(systemTmpdir());

const run = "2026-12-01T10-00-00.000Z-wooden_pickaxe-Ab1Cd2";
const startedAt = "2026-12-01T10:00:00.000Z";
const declaration = { schemaVersion: 1, goal: "wooden_pickaxe", startedAt, minecraftVersion: "1.21.4", agentJarSha256: "a".repeat(64),
  connection: { host: "127.0.0.1", auth: "host-verified-official-launcher" }, recording: { file: "screen.mp4" },
  world: { type: "vanilla", mode: "survival", difficulty: "normal", fresh: true, seed: "random" },
  strategy: { strategy: "deterministic", model: null } };
async function fixture(root: string, name = run, goal = declaration.goal) {
  const dir = join(root, "local/survival-agent/runs", name);
  await mkdir(dir, { recursive: true, mode: 0o700 });
  await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, goal }));
  return dir;
}

async function cleanWorld(root: string, goal: string, status: "won" | "interrupted" | "unverified") {
  const name = run.replace(declaration.goal, goal);
  const dir = await fixture(root, name, goal);
  await chmod(dir, 0o700);
  await mkdir(join(dir, "server/world/region"), { recursive: true, mode: 0o700 });
  for (const file of ["level.dat", "session.lock"]) await writeFile(join(dir, "server/world", file), "save");
  await writeFile(join(dir, "screen.mp4"), "recording");
  const outcome = { schemaVersion: 1, goal, startedAt, finishedAt: "2026-12-01T10:01:00.000Z", status,
    progress: null, verification: { verified: status === "won" }, exits: { server: { code: 0, signal: null } } };
  await writeFile(join(dir, "outcome.json"), JSON.stringify(outcome));
  await writeFile(join(dir, "history.jsonl"), JSON.stringify({ event: "closed", status, at: outcome.finishedAt }) + "\n");
  return { name, dir, outcome };
}

test("native crafting telemetry preserves five real slots and rejects invalid layouts or stacks", () => {
  const crafting = [
    { id: "minecraft:crafting_table", count: 1 },
    { id: "minecraft:oak_planks", count: 2 },
    { id: "minecraft:oak_planks", count: 2 },
    null,
    null,
  ];
  expect(slots(crafting, 5)).toEqual(crafting);
  expect(slots([null, null, null, null, null], 5)).toEqual([null, null, null, null, null]);
  expect(slots(undefined, 5)).toBeNull();
  expect(slots(crafting)).toBeNull();
  expect(slots(crafting.slice(0, 4), 5)).toBeNull();
  expect(slots([...crafting, null], 5)).toBeNull();
  for (const count of [0, -1, 1.5, 100, "2", Number.NaN]) {
    expect(slots([{ id: "minecraft:oak_planks", count }, null, null, null, null], 5)).toBeNull();
  }
  expect(slots([{ id: "not-an-item", count: 1 }, null, null, null, null], 5)).toBeNull();
  const player = Array.from({ length: 41 }, () => null);
  expect(slots(player)).toEqual(player);
  expect(slots(player, 5)).toBeNull();
});

test("replay uses first player readiness, independently of the first inventory update", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-spawn-"));
  try {
    const dir = await fixture(root);
    const history = new RunHistory(root);
    expect((await history.replay(run)).readyAtMs).toBeUndefined();
    await writeFile(join(dir, "history.jsonl"), [
      { event: "recorder_started", elapsedMs: 9800 }, { event: "agent_ready", elapsedMs: 28800 },
      { event: "agent_ready", elapsedMs: 35000 },
    ].map(row => JSON.stringify(row)).join("\n") + "\n");
    const replay = await history.replay(run);
    expect(replay.videoOffsetMs).toBe(9800);
    expect(replay.readyAtMs).toBe(28800);
    expect(replay.timeline).toEqual([]);
  } finally { await rm(root, { force: true, recursive: true }); }
});

test("single byte ranges cover open ends, suffixes, clamping and rejection", () => {
  expect(videoRange(null, 10)).toBeNull();
  expect(videoRange("bytes=2-5", 10)).toEqual({ start: 2, end: 5 });
  expect(videoRange("bytes=6-", 10)).toEqual({ start: 6, end: 9 });
  expect(videoRange("bytes=-3", 10)).toEqual({ start: 7, end: 9 });
  expect(videoRange("bytes=-30", 10)).toEqual({ start: 0, end: 9 });
  expect(videoRange("bytes=2-50", 10)).toEqual({ start: 2, end: 9 });
  for (const range of ["bytes=10-", "bytes=4-2", "bytes=-0", "bytes=0-1,4-5", "bytes=-", "bytes=9007199254740992-"])
    expect(videoRange(range, 10)).toBe(false);
  expect(videoRange("bytes=0-", 0)).toBe(false);
});

test("history keeps missing evidence unknown and does not invent an inventory timeline", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-history-"));
  try {
    const dir = await fixture(root), history = new RunHistory(root);
    expect((await history.list(null, null)).items[0]).toMatchObject({ result: "unknown", won: null, durationMs: null, deaths: null, canContinue: false });
    const replay = await history.replay(run);
    expect(replay.timeline).toEqual([]);
    expect(replay.thoughts).toEqual([]);
    expect(replay.videoOffsetMs).toBeNull();
    await writeFile(join(dir, "history.jsonl"), `${JSON.stringify({ event: "recorder_started", elapsedMs: 3700 })}\n`);
    await writeFile(join(dir, "outcome.json"), JSON.stringify({ schemaVersion: 1, goal: declaration.goal, startedAt,
      status: "interrupted", durationMs: 9000, progress: { tick: 40, health: 16, food: 12, deaths: 1, won: false } }));
    const final = await history.replay(run);
    expect(final.videoOffsetMs).toBe(3700);
    expect(final.timeline).toEqual([{ atMs: 9000, inventory: null, slots: null, health: 16, food: 12, deaths: 1, won: false }]);
    await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, strategy: undefined }));
    expect((await history.replay(run)).run.strategy).toBe("deterministic");
    await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, strategy: { strategy: "terra", model: "historical-model" } }));
    expect((await history.replay(run)).run).toMatchObject({ strategy: "model", model: "historical-model" });
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("history and replay expose only declared, explicit reasoning without changing the model identity", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-reasoning-"));
  try {
    const dir = await fixture(root), history = new RunHistory(root);
    const model = "openai-codex/fixture-strategy-a";
    const declare = (reasoning?: string) => writeFile(join(dir, "declaration.json"), JSON.stringify({
      ...declaration, strategy: { strategy: "model", model,
        selection: { provider: "openai-codex", modelId: "fixture-strategy-a", reasoning } },
    }));
    await declare("high");
    expect((await history.list(null, null)).items[0]).toMatchObject({ model, reasoning: "high" });
    expect((await history.replay(run)).run).toMatchObject({ model, reasoning: "high" });
    for (const level of [undefined, "auto", "persistent", "unknown"]) {
      await declare(level);
      expect((await history.replay(run)).run).not.toHaveProperty("reasoning");
    }
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("only custom runs expose their declared objective; reports do not certify victories", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-objective-"));
  try {
    const history = new RunHistory(root);
    for (const goal of ["custom", "beat_game"] as const) {
      const { name, dir, outcome } = await cleanWorld(root, goal, "unverified");
      const task = "Locate an ocean monument";
      const strategy = { strategy: "model", task, summary: "private reasoning" };
      await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, goal, strategy }));
      const report = "The monument is visible across the bay.";
      await writeFile(join(dir, "outcome.json"), JSON.stringify({ ...outcome, completionReport: report }));
      const [item] = (await history.list(goal, null)).items;
      expect(item).toMatchObject({ result: "unverified", won: false, canContinue: true });
      expect(item?.objective).toBe(goal === "custom" ? task : undefined);
      expect(item?.completionReport).toBe(goal === "custom" ? report : undefined);
      expect(await history.canContinue(name, "beat_game")).toBe(true);
      expect(await history.canContinue(name, "custom")).toBe(true);
      expect(await history.canContinue(name, "diamond_pickaxe")).toBe(false);
      const replay = await history.replay(name);
      expect(replay.run).toEqual(item!);
      expect(JSON.stringify(replay)).not.toContain("private reasoning");
      if (goal === "beat_game") expect(JSON.stringify(replay)).not.toContain(task);
      if (goal === "custom") {
        const publish = async (completionReport: unknown) => {
          await writeFile(join(dir, "outcome.json"), JSON.stringify({ ...outcome, completionReport }));
          return (await history.replay(name)).run.completionReport;
        };
        expect(await publish("Found /tmp/private.log")).toBe("[redacted]");
        expect(await publish("a".repeat(401))).toBe("a".repeat(400));
        expect(await publish({ reasoning: "not a report" })).toBeUndefined();
        expect(await publish("   ")).toBeUndefined();
        expect(await publish(undefined)).toBeUndefined();
      }
      await writeFile(join(dir, "outcome.json"), JSON.stringify({ ...outcome, status: "won",
        verification: { verified: true, scope: "fresh-attempt" }, claimScope: "fresh-attempt",
        world: { fresh: goal === "custom" }, progress: { won: true }, durationMs: 2000 }));
      const forged = await history.replay(name);
      expect(forged.run).toMatchObject({ result: "unverified", won: false, canContinue: false });
      expect(forged.timeline[0]?.won).toBe(false);
      if (goal === "custom") {
        await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, goal, strategy: { ...strategy, task: "\n" } }));
        expect((await history.list(goal, null)).items).toEqual([]);
      }
    }
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("replay rejects provisional wins and ignores a different attempt's final progress", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-replay-proof-"));
  try {
    const dir = await fixture(root), history = new RunHistory(root);
    const progress = { tick: 40, health: 16, won: true };
    const outcome = { schemaVersion: 1, goal: declaration.goal, startedAt, status: "won", durationMs: 9000, progress };
    await writeFile(join(dir, "gui-timeline.jsonl"), JSON.stringify({ ...progress, atMs: 5000 }) + "\n");
    const project = async (fields: object) => {
      await writeFile(join(dir, "outcome.json"), JSON.stringify({ ...outcome, ...fields }));
      return (await history.replay(run)).timeline.map(point => point.won);
    };
    expect(await project({ status: "unverified" })).toEqual([false, false]);
    expect(await project({ verification: { verified: false } })).toEqual([false, false]);
    expect(await project({ verification: { verified: true } })).toEqual([true, true]);
    expect(await project({ startedAt: "2026-12-01T10:01:00Z", verification: { verified: true } })).toEqual([false]);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("ordinary history pages all short attempts and excludes diagnostic declarations", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-pages-"));
  try {
    for (let n = 0; n < 52; n++) await fixture(root, `2026-12-01T10-00-${String(n).padStart(2, "0")}.000Z-wooden_pickaxe-Ab1Cd2`);
    const diagnostic = await fixture(root, "2026-12-01T11-00-00.000Z-wooden_pickaxe-Ab1Cd2");
    await writeFile(join(diagnostic, "declaration.json"), JSON.stringify({ ...declaration, campaignProof: false }));
    const history = new RunHistory(root), first = await history.list("wooden_pickaxe", null);
    expect(first.items).toHaveLength(50);
    expect(first.next).toBe(first.items[49]!.run);
    const second = await history.list("wooden_pickaxe", first.next);
    expect(second.items).toHaveLength(2);
    expect(second.next).toBeNull();
    expect(first.items.some(item => item.run === second.items[0]!.run)).toBe(false);
    expect((await history.list("diamond", null)).items).toEqual([]);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("continuation uses the runner's clean-save and selected-goal authority", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-clean-world-"));
  try {
    const { dir, outcome } = await cleanWorld(root, declaration.goal, "won"), history = new RunHistory(root);
    expect(await history.canContinue(run)).toBe(true);
    expect(await history.canContinue(run, "stone_pickaxe")).toBe(true);
    expect(await history.canContinue(run, "wooden_pickaxe")).toBe(false);
    await writeFile(join(dir, "outcome.json"), JSON.stringify({ ...outcome, operatorStop: { serverSaved: false } }));
    expect(await history.canContinue(run, "stone_pickaxe")).toBe(false);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("ordinary portal saves allow practice, but only checkpoints unlock earlier milestones", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-portal-history-"));
  try {
    const history = new RunHistory(root);
    const { name } = await cleanWorld(root, "nether_portal", "interrupted");
    expect(await history.canContinue(name)).toBe(true);
    expect(await history.canContinue(name, "nether_portal")).toBe(true);
    expect(await history.canContinue(name, "diamond_pickaxe")).toBe(false);
    await cleanWorld(root, "nether_portal", "won");
    expect((await history.list("nether_portal", null)).items[0]).toMatchObject({ won: true, canContinue: true });
    expect(await history.canContinue(name, "beat_game")).toBe(true);
    expect(await history.canContinue(name, "custom")).toBe(true);
    expect(await history.canContinue(name, "nether_portal")).toBe(false);
    expect(await history.canContinue(name, "diamond_pickaxe")).toBe(false);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("authenticated replay serves exact ranges and rejects run/file symlinks", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-media-"));
  const app = await createApplication({ directory: join(root, "data"), projectRoot: root, port: 0, nonce: null });
  const origin = `http://127.0.0.1:${app.server.port}`;
  try {
    const dir = await fixture(root);
    await writeFile(join(dir, "screen.mp4"), "0123456789");
    const endpoint = `${origin}/v1/history/${run}/video`;
    expect((await fetch(endpoint)).status).toBe(401);
    const session = await fetch(`${origin}/v1/session`), cookie = session.headers.get("set-cookie")!.split(";")[0]!;
    const partial = await fetch(endpoint, { headers: { cookie, range: "bytes=3-5" } });
    expect(partial.status).toBe(206);
    expect(partial.headers.get("content-range")).toBe("bytes 3-5/10");
    expect(partial.headers.get("content-type")).toBe("video/mp4");
    expect(partial.headers.get("content-security-policy")).toContain("media-src 'self'");
    expect(await partial.text()).toBe("345");
    const invalid = await fetch(endpoint, { headers: { cookie, range: "bytes=20-" } });
    expect(invalid.status).toBe(416);
    expect(invalid.headers.get("content-range")).toBe("bytes */10");
    expect((await fetch(`${origin}/v1/history/not-a-run`, { headers: { cookie } })).status).toBe(400);
    await rm(join(dir, "screen.mp4"));
    await writeFile(join(root, "private.txt"), "private credential");
    await symlink(join(root, "private.txt"), join(dir, "screen.mp4"));
    expect((await fetch(endpoint, { headers: { cookie } })).status).toBe(404);
    const linked = "2026-12-01T10-00-01.000Z-wooden_pickaxe-Ab1Cd2";
    await symlink(dir, join(root, "local/survival-agent/runs", linked));
    expect((await fetch(`${origin}/v1/history/${linked}`, { headers: { cookie } })).status).toBe(404);
    expect((await fetch(`${origin}/v1/history`, { headers: { cookie } })).status).toBe(200);
  } finally { await app.close(); await rm(root, { recursive: true, force: true }); }
});

const revision = (seq: number): PlanRevision => ({ seq, atMs: seq * 100, life: 1, nodes: [
  { id: "supplies", parentId: null, kind: "stage", label: "Gather supplies", status: "active" },
  { id: "food", parentId: "supplies", kind: "step", label: "Collect berries", status: "active" },
] });

test("authenticated live and replay plans publish only complete ordered public revisions", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-plan-"));
  const app = await createApplication({ directory: join(root, "data"), projectRoot: root, port: 0, nonce: null });
  const origin = `http://127.0.0.1:${app.server.port}`;
  try {
    const dir = await fixture(root), file = join(dir, "plan-events.jsonl");
    const endpoint = `${origin}/v1/history/${run}/plan`;
    expect((await fetch(endpoint)).status).toBe(401);
    const cookie = (await fetch(`${origin}/v1/session`)).headers.get("set-cookie")!.split(";")[0]!;
    const get = (url = endpoint) => fetch(url, { headers: { cookie } });
    expect(await (await get()).json()).toEqual({ items: [] });
    for (const query of ["after=-1", "after=", "after=1.5", "after=1&after=2", "after=9007199254740992", "file=events"])
      expect((await get(`${endpoint}?${query}`)).status).toBe(400);
    expect((await get(`${origin}/v1/history/${run}%2Fother/plan`)).status).toBe(400);
    const model = { ...declaration, strategy: { strategy: "model", selection: { account: "private" } } };
    await writeFile(join(dir, "declaration.json"), JSON.stringify(model));
    const first = revision(1), next = revision(2);
    const invalid = [
      { ...next, reasoning: "private reasoning" },
      { ...next, nodes: [{ ...next.nodes[0], account: "private account" }] },
      { ...next, nodes: [next.nodes[1]] },
      { ...next, atMs: 0 },
      first,
    ];
    await writeFile(file, [JSON.stringify(first), ...invalid.map(row => JSON.stringify(row)),
      "not JSON", " ".repeat(140_000) + JSON.stringify(revision(20)), JSON.stringify(next)].join("\n"), { mode: 0o600 });
    expect(await (await get()).json()).toEqual({ items: [first] });
    expect(await (await get(`${endpoint}?after=1`)).json()).toEqual({ items: [] });
    const redacted = revision(3);
    redacted.nodes[0]!.label = "Authorization: confidential";
    redacted.nodes[1]!.label = "Read /tmp/private.log";
    await appendFile(file, `\n${JSON.stringify(redacted)}\n`);
    const safe = revision(3);
    for (const node of safe.nodes) node.label = "[redacted]";
    expect(await (await get(`${endpoint}?after=1`)).json()).toEqual({ items: [next, safe] });
    await writeFile(join(dir, "outcome.json"), JSON.stringify({ schemaVersion: 1, goal: model.goal, startedAt, status: "interrupted" }));
    expect(await (await get()).json()).toEqual({ items: [first, next, safe] });
    await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...model, campaignProof: false }));
    expect((await get()).status).toBe(404);
    await writeFile(join(dir, "declaration.json"), JSON.stringify(model));
    const linked = run.replace("Ab1Cd2", "Xy1Zf2");
    await symlink(dir, join(root, "local/survival-agent/runs", linked));
    expect((await get(`${origin}/v1/history/${linked}/plan`)).status).toBe(404);
    await link(file, join(root, "private"));
    expect((await get()).status).toBe(404);
    await rm(file);
    await symlink(join(root, "private"), file);
    expect((await get()).status).toBe(404);
  } finally { await app.close(); await rm(root, { recursive: true, force: true }); }
});

test("plan pages resume across boundaries and retain the newest revisions after the lifetime limit", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-plan-pages-"));
  try {
    const history = new RunHistory(root), dir = await fixture(root), file = join(dir, "plan-events.jsonl");
    await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, strategy: { strategy: "model" } }));
    const rows = Array.from({ length: 8193 }, (_, i) => JSON.stringify({ seq: i + 1, atMs: i, life: 1, nodes: [] }));
    await writeFile(file, rows.join("\n") + "\n", { mode: 0o600 });
    const first = await history.plan(run, 0);
    expect(first.items.map(item => item.seq)).toEqual(Array.from({ length: 128 }, (_, i) => i + 2));
    expect((await history.plan(run, 129)).items[0]?.seq).toBe(130);
    expect((await history.plan(run, 8192)).items.map(item => item.seq)).toEqual([8193]);
    expect((await history.plan(run, 8193)).items).toEqual([]);
    await appendFile(file, `${JSON.stringify({ ...revision(8194), life: 2 })}\n${JSON.stringify(revision(8195))}\n`);
    expect((await history.plan(run, 8193)).items.map(item => item.seq)).toEqual([8194]);
    await writeFile(file, `${JSON.stringify(revision(8196))}\n`);
    expect((await history.plan(run, 8194)).items).toEqual([revision(8196)]);
    await chmod(file, 0o644);
    await expect(history.plan(run, 8196)).rejects.toMatchObject({ status: 404 });
  } finally { await rm(root, { recursive: true, force: true }); }
});

for (const environment of [false, true]) {
  test(`Jev ${environment ? "environment precedence refuses mutation" : "private Save/GET/Remove lifecycle"}`, async () => {
    const root = await mkdtemp(join(tmpdir(), "gameharness-jev-"));
    // Both branches run in isolated processes: no test mutates the suite's
    // environment, reads real credentials or contacts an existing backend.
    const source = `
      import assert from "node:assert/strict";
      import { chmod, readFile, stat, symlink, unlink, writeFile } from "node:fs/promises";
      import { resolveSystemOneConfig } from ${JSON.stringify(new URL("../src/strategist/system-one.ts", import.meta.url).href)};
      import { join } from "node:path";
      import { createApplication } from ${JSON.stringify(new URL("../src/server/index.ts", import.meta.url).href)};
      const root = process.env.GUI_JEV_FIXTURE_ROOT;
      const app = await createApplication({ directory: root, projectRoot: root, port: 0, nonce: null });
      const origin = "http://127.0.0.1:" + app.server.port;
      const file = join(root, "typesafe-api-key.txt");
      try {
        const session = await fetch(origin + "/v1/session");
        const cookie = session.headers.get("set-cookie").split(";")[0];
        const { csrf_token } = await session.json();
        const headers = { cookie, "x-csrf-token": csrf_token, "content-type": "application/json" };
        const status = async () => {
          const response = await fetch(origin + "/v1/jev", { headers });
          assert.equal(response.status, 200);
          const text = await response.text();
          assert.equal(text.includes("fixture-private-key"), false);
          assert.equal(text.includes("fixture-environment-key"), false);
          return JSON.parse(text);
        };
        if (${environment}) {
          await writeFile(file, "TYPESAFE_API_KEY=fixture-private-key\\n", { mode: 0o600 });
          assert.deepEqual(await status(), { connected: true, source: "environment" });
        } else {
          assert.deepEqual(await status(), { connected: false, source: null });
          await writeFile(file, "fixture-private-key");
          await chmod(file, 0o644);
          assert.equal(await resolveSystemOneConfig(root), null);
          assert.deepEqual(await status(), { connected: false, source: null });
          await unlink(file);
          await writeFile(file + ".other", "fixture-private-key", { mode: 0o600 });
          await symlink(file + ".other", file);
          assert.equal(await resolveSystemOneConfig(root), null);
          assert.deepEqual(await status(), { connected: false, source: null });
        }
        const save = await fetch(origin + "/v1/jev", { method: "POST", headers,
          body: JSON.stringify({ key: "fixture-private-key" }) });
        assert.equal(save.status, ${environment ? 409 : 200});
        if (!${environment}) {
          assert.deepEqual(await save.json(), { connected: true, source: "file" });
          assert.equal((await stat(file)).mode & 0o777, 0o600);
          assert.equal(await readFile(file, "utf8"), "TYPESAFE_API_KEY=fixture-private-key\\n");
          assert.deepEqual(await status(), { connected: true, source: "file" });
          assert.equal((await resolveSystemOneConfig(root))?.apiKey, "fixture-private-key");
        }
        const remove = await fetch(origin + "/v1/jev/remove", { method: "POST", headers, body: "{}" });
        assert.equal(remove.status, ${environment ? 409 : 200});
        assert.deepEqual(await status(), ${environment ? '{ connected: true, source: "environment" }' : '{ connected: false, source: null }'});
        if (${environment}) {
          assert.equal(await readFile(file, "utf8"), "TYPESAFE_API_KEY=fixture-private-key\\n");
        } else {
          assert.deepEqual(await remove.json(), { connected: false, source: null });
          await assert.rejects(stat(file), { code: "ENOENT" });
        }
      } finally { await app.close(); }
    `;
    try {
      const child = Bun.spawn([process.execPath, "--eval", source], {
        env: { ...process.env, TYPESAFE_API_KEY: environment ? "fixture-environment-key" : "",
          GAMEHARNESS_DISABLE_JEV: "", GAMEHARNESS_DESKTOP: "0", GUI_JEV_FIXTURE_ROOT: root },
        stdout: "pipe", stderr: "pipe",
      });
      const [exit, stdout, stderr] = await Promise.all([
        child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
      ]);
      expect({ exit, stdout, stderr }).toEqual({ exit: 0, stdout: "", stderr: "" });
    } finally { await rm(root, { recursive: true, force: true }); }
  });
}

test("Mac replay aligns to the first captured frame, never encoder startup or the observation time", async () => {
  const root = await mkdtemp(join(tmpdir(), "mac-offset-"));
  try {
    const dir = await fixture(root);
    await writeFile(join(dir, "declaration.json"), JSON.stringify({
      ...declaration, recording: { ...declaration.recording, backend: "mac-frame-pipe" },
    }));
    const history = new RunHistory(root);
    const file = join(dir, "history.jsonl");
    await writeFile(file, '{"event":"recorder_started","elapsedMs":500}\n{"event":"client_started","elapsedMs":900}\n');
    expect((await history.replay(run)).videoOffsetMs).toBeNull();
    await appendFile(file, '{"event":"first_frame","elapsedMs":3000,"videoOffsetMs":1650}\n');
    expect((await history.replay(run)).videoOffsetMs).toBe(1650);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test.each([0, 600_000, -90_000])("Mac replay keeps plans and thoughts with vitals across a %d ms wall adjustment", async jump => {
  const root = await mkdtemp(join(tmpdir(), "replay-clocks-"));
  try {
    const dir = await fixture(root);
    const start = Date.parse(startedAt), elapsedMs = 12_000, wall = start + elapsedMs + jump;
    await writeFile(join(dir, "declaration.json"), JSON.stringify({
      ...declaration, recording: { ...declaration.recording, backend: "mac-frame-pipe" },
    }));
    await writeFile(join(dir, "history.jsonl"), '{"event":"first_frame","elapsedMs":5000,"videoOffsetMs":4500}\n');
    await writeFile(join(dir, "gui-timeline.jsonl"), JSON.stringify({ atMs: elapsedMs, health: 19 }) + "\n");
    const timeline = new PlanTimeline(dir, start, () => elapsedMs);
    timeline.published("work", [{ label: "Get wood", path: ["Tools"] }]);
    timeline.observe({ life: 1, tick: 40, dimension: "minecraft:overworld", queuedTasks: [], recentReceipts: [],
      appliedPlan: { planId: "work" }, activeTask: { id: "work-1", source: "model" } }, wall);
    expect(await timeline.drain()).toBe(true);
    await mkdir(join(dir, "strategist"));
    await writeFile(join(dir, "strategist/events.jsonl"), JSON.stringify({
      event: "plan_published", at: new Date(wall).toISOString(), elapsedMs, rationale: "Get wood",
    }) + "\n");
    const history = new RunHistory(root);
    const replay = await history.replay(run);
    const plan = await history.plan(run, 0);
    expect(replay.videoOffsetMs).toBe(4500);
    expect([replay.timeline[0]?.atMs, replay.thoughts[0]?.atMs, plan.items[0]?.atMs]).toEqual([12000, 12000, 12000]);
  } finally { await rm(root, { recursive: true, force: true }); }
});
