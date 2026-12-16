import { expect, test } from "bun:test";
import { chmod, mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createApplication } from "../src/server/index.ts";
import { savedWorld } from "../src/agent/run.ts";
import { RunHistory, slots, videoRange } from "../src/server/history.ts";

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

async function cleanWorld(root: string, goal: string, status: "won" | "interrupted") {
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
    expect(final.timeline).toEqual([{ atMs: 9000, goal: "wooden_pickaxe", inventory: null, slots: null, health: 16, food: 12, deaths: 1, won: false }]);
    await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, strategy: undefined }));
    expect((await history.replay(run)).run.strategy).toBe("deterministic");
    await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, strategy: { strategy: "terra", model: "historical-model" } }));
    expect((await history.replay(run)).run).toMatchObject({ strategy: "model", model: "historical-model" });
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

test("a LAN goal report is replayable without granting a verified win or a local continuation", async () => {
  const root = await mkdtemp(join(tmpdir(), "history-lan-"));
  try {
    const dir = await fixture(root);
    await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, claimScope: "local-lan", campaignProof: false,
      world: { type: "vanilla-lan", mode: "survival", fresh: false } }));
    await writeFile(join(dir, "outcome.json"), JSON.stringify({ schemaVersion: 1, startedAt, goal: declaration.goal, status: "goal_reported" }));
    const history = new RunHistory(root);
    expect((await history.replay(run)).run).toMatchObject({ result: "goal_reported", won: false, canContinue: false });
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

test("an interrupted portal run can retry, but a portal win needs a preserved world", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-portal-history-"));
  try {
    const history = new RunHistory(root);
    const { name } = await cleanWorld(root, "nether_portal", "interrupted");
    expect(await history.canContinue(name)).toBe(true);
    expect(await history.canContinue(name, "nether_portal")).toBe(true);
    expect(await history.canContinue(name, "diamond_pickaxe")).toBe(false);
    await cleanWorld(root, "nether_portal", "won");
    expect((await history.list("nether_portal", null)).items[0]).toMatchObject({ won: true, canContinue: false });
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
          GAMEHARNESS_DESKTOP: "0", GUI_JEV_FIXTURE_ROOT: root },
        stdout: "pipe", stderr: "pipe",
      });
      const [exit, stdout, stderr] = await Promise.all([
        child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
      ]);
      expect({ exit, stdout, stderr }).toEqual({ exit: 0, stdout: "", stderr: "" });
    } finally { await rm(root, { recursive: true, force: true }); }
  });
}

test("unfinished history and replay follow a matching goal receipt without inventing success", async () => {
  const root = await mkdtemp(join(tmpdir(), "active-goal-history-"));
  try {
    const dir = await fixture(root);
    const history = new RunHistory(root);
    await writeFile(join(dir, "progress.json"), JSON.stringify({ goal: "iron_pickaxe", goalRevision: 1, tick: 20 }));
    const ack = { run, goal: "iron_pickaxe", revision: 1 };
    await writeFile(join(dir, "active-goal.json"), JSON.stringify(ack));
    expect((await history.list("iron_pickaxe", null)).items).toMatchObject([{ goal: "iron_pickaxe", result: "unknown", won: null }]);
    expect((await history.replay(run)).run.goal).toBe("iron_pickaxe");
    await rm(join(dir, "progress.json"));
    const outcome = { schemaVersion: 1, startedAt, initialGoal: declaration.goal, goal: "iron_pickaxe", goalRevision: 1, status: "interrupted" };
    await writeFile(join(dir, "outcome.json"), JSON.stringify({ ...outcome, startedAt: "2026-12-01T10:01:00Z" }));
    expect((await history.replay(run)).run.goal).toBe("wooden_pickaxe");
    await writeFile(join(dir, "outcome.json"), JSON.stringify(outcome));
    expect((await history.replay(run)).run.goal).toBe("iron_pickaxe");
    await rm(join(dir, "outcome.json"));
    await writeFile(join(dir, "history.jsonl"), [
      { event: "sample", elapsedMs: 100, progress: { inventory: { "minecraft:oak_log": 1 } } },
      { event: "goal_changed", elapsedMs: 200, from: "wooden_pickaxe", goal: "iron_pickaxe", revision: 1 },
      { event: "sample", elapsedMs: 300, progress: { inventory: {} } },
    ].map(row => JSON.stringify(row)).join("\n") + "\n");
    const replay = await history.replay(run);
    expect(replay.timeline.map(point => point.goal)).toEqual(["wooden_pickaxe", "iron_pickaxe"]);
    expect(replay.goals).toEqual([{ atMs: 0, goal: "wooden_pickaxe" }, { atMs: 200, goal: "iron_pickaxe" }]);
    for (const invalid of [{ ...ack, run: "another" }, { ...ack, revision: 2 }, { ...ack, goal: "diamond" }]) {
      await writeFile(join(dir, "active-goal.json"), JSON.stringify(invalid));
      expect((await history.list("iron_pickaxe", null)).items).toHaveLength(0);
      expect((await history.replay(run)).run.result).toBe("unknown");
    }
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("explicit server save failure blocks GUI and CLI continuation for every stop reason", async () => {
  const root = await mkdtemp(join(tmpdir(), "bad-save-history-"));
  try {
    const { name, dir, outcome } = await cleanWorld(root, "wooden_pickaxe", "interrupted");
    const history = new RunHistory(root);
    for (const status of ["interrupted", "server_exit", "heartbeat_lost"]) {
      await writeFile(join(dir, "outcome.json"), JSON.stringify({ ...outcome, status, serverSaved: false }));
      await writeFile(join(dir, "history.jsonl"), JSON.stringify({ event: "closed", status, at: outcome.finishedAt }) + "\n");
      expect(await history.canContinue(name, "stone_pickaxe")).toBe(false);
      await expect(savedWorld(name, "stone_pickaxe", new AbortController().signal, [history.runs])).rejects.toThrow("Cannot continue");
    }
    await writeFile(join(dir, "outcome.json"), JSON.stringify(outcome));
    await writeFile(join(dir, "history.jsonl"), JSON.stringify({ event: "closed", status: outcome.status, at: outcome.finishedAt }) + "\n");
    expect(await history.canContinue(name, "stone_pickaxe")).toBe(true);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("history and replay stop at the committed goal when the next change was interrupted", async () => {
  const root = await mkdtemp(join(tmpdir(), "partial-goal-history-"));
  try {
    const dir = await fixture(root, run, "diamond");
    const history = new RunHistory(root);
    const first = { event: "goal_changed", elapsedMs: 200, from: "diamond", goal: "iron_pickaxe", revision: 1 };
    const second = { event: "goal_changed", elapsedMs: 400, from: "iron_pickaxe", goal: "stone_pickaxe", revision: 2 };
    await writeFile(join(dir, "history.jsonl"), [first, second, {
      event: "sample", elapsedMs: 600, progress: { inventory: {} },
    }].map(row => JSON.stringify(row)).join("\n") + "\n");
    await writeFile(join(dir, "progress.json"), JSON.stringify({ goal: "stone_pickaxe", goalRevision: 2, tick: 40 }));
    await writeFile(join(dir, "active-goal.json"), JSON.stringify({ run, goal: "iron_pickaxe", revision: 1 }));
    expect((await history.list("iron_pickaxe", null)).items).toHaveLength(1);
    const partial = await history.replay(run);
    expect(partial.run).toMatchObject({ goal: "iron_pickaxe", result: "unknown", won: null });
    expect(partial.timeline[0]?.goal).toBe("iron_pickaxe");
    expect(partial.goals).toEqual([{ atMs: 0, goal: "diamond" }, { atMs: 200, goal: "iron_pickaxe" }]);
    await writeFile(join(dir, "active-goal.json"), JSON.stringify({ run, goal: "stone_pickaxe", revision: 2 }));
    expect((await history.list("stone_pickaxe", null)).items).toHaveLength(1);
    expect((await history.replay(run)).timeline[0]?.goal).toBe("stone_pickaxe");
    await writeFile(join(dir, "active-goal.json"), JSON.stringify({ run: "another", goal: "stone_pickaxe", revision: 2 }));
    expect((await history.list("diamond", null)).items).toHaveLength(1);
    expect((await history.replay(run)).goals).toEqual([{ atMs: 0, goal: "diamond" }]);
  } finally { await rm(root, { recursive: true, force: true }); }
});
