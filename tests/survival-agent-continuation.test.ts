import { expect, test } from "bun:test";
import { chmod, cp, link, lstat, mkdir, mkdtemp, open, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir as systemTmpdir } from "node:os";
import { realpathSync } from "node:fs";
import { join } from "node:path";
import { preservePortalWorld, savedWorld } from "../src/agent/run.ts";
import { closedWorldMemory, collectWorldMemory } from "../src/agent/world-memory.ts";
import { isObservationHistory, type ObservationHistory } from "../src/agent/save-schema.ts";
import { RunHistory } from "../src/server/history.ts";
import { canSelectGoal } from "../src/shared/goals.ts";

// macOS exposes temporary paths through the /var symlink.
const tmpdir = () => realpathSync(systemTmpdir());

test("the open goals allow practice, not a way back to earlier verified milestones", () => {
  expect(canSelectGoal("diamond", false, "diamond")).toBe(true);
  expect(canSelectGoal("diamond", true, "diamond")).toBe(false);
  expect(canSelectGoal("diamond", false, "iron_pickaxe")).toBe(false);
  expect(canSelectGoal("nether_portal", true, "diamond")).toBe(true);
  expect(canSelectGoal("nether_portal", true, "nether_portal")).toBe(false);
  expect(canSelectGoal("nether_portal", true, "beat_game")).toBe(true);
  expect(canSelectGoal("beat_game", false, "beat_game")).toBe(true);
  expect(canSelectGoal("beat_game", true, "beat_game")).toBe(false);
  expect(canSelectGoal("beat_game", true, "custom")).toBe(true);
  expect(canSelectGoal("custom", false, "custom")).toBe(true);
  expect(canSelectGoal("custom", false, "beat_game")).toBe(true);
  expect(canSelectGoal("custom", false, "diamond")).toBe(false);
  expect(canSelectGoal("custom", true, "beat_game")).toBe(false);
});

function ordinaryDeclaration(goal: string) {
  return { schemaVersion: 1, goal, minecraftVersion: "1.21.4",
    agentJarSha256: "a".repeat(64), startedAt: "2026-11-23T14:05:01.000Z",
    connection: { host: "127.0.0.1", auth: "host-verified-official-launcher" },
    recording: { file: "screen.mp4" },
    world: { type: "vanilla", mode: "survival", difficulty: "normal", fresh: true, seed: "random" },
    claimScope: "fresh-attempt" };
}

test.each(["custom", "beat_game"] as const)("a closed %s world can be copied for practice, without inheriting a claim", async goal => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-continuation-"));
  const runs = join(root, "runs"), name = `2026-11-23T14-05-01.000Z-${goal}-Ab1Cd2`;
  const run = join(runs, name), world = join(run, "server/world");
  try {
    for (const dir of ["region", "playerdata", "stats"]) await mkdir(join(world, dir), { recursive: true, mode: 0o700 });
    const declaration = { ...ordinaryDeclaration(goal), strategy: { strategy: "model",
      task: goal === "custom" ? "Find a dungeon" : null } };
    const outcome = { schemaVersion: 1, startedAt: declaration.startedAt, finishedAt: "2026-11-23T14:06:01.000Z",
      goal, status: "unverified", progress: { goal, won: false, custom_complete: goal === "custom" },
      exits: { server: { code: 0, signal: null } } };
    const declare = (value: unknown) => writeFile(join(run, "declaration.json"), JSON.stringify(value));
    const close = async (value: { status: string }) => {
      await writeFile(join(run, "outcome.json"), JSON.stringify(value));
      await writeFile(join(run, "history.jsonl"), JSON.stringify({
        event: "closed", status: value.status, at: outcome.finishedAt,
      }) + "\n");
    };
    for (const file of ["screen.mp4", "server/world/level.dat", "server/world/session.lock"])
      await writeFile(join(run, file), "record");
    const resume = (next: "custom" | "beat_game" | "diamond") =>
      savedWorld(name, next, new AbortController().signal, [runs]);
    await declare(declaration);
    await close(outcome);
    expect((await resume("beat_game")).world).toBe(world);
    expect((await resume("custom")).world).toBe(world);
    await expect(resume("diamond")).rejects.toThrow("Cannot continue");
    await declare({ ...declaration, strategy: { strategy: "deterministic" } });
    await expect(resume("custom")).rejects.toThrow("Cannot continue");
    if (goal === "custom") {
      await declare({ ...declaration, strategy: { strategy: "model", task: " " } });
      await expect(resume("custom")).rejects.toThrow("Cannot continue");
      await declare(declaration);
      const forged = { ...outcome, status: "won", verification: { verified: true } };
      await close(forged);
      await expect(resume("beat_game")).rejects.toThrow("Cannot continue");
    }
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("ordinary continuation refuses ore-assisted or explicitly non-campaign parents", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-continuation-"));
  const runs = join(root, "runs"), name = "2026-11-23T14-05-01.000Z-diamond-Ab1Cd2";
  const run = join(runs, name), world = join(run, "server/world");
  try {
    await mkdir(join(world, "region"), { recursive: true, mode: 0o700 });
    const declaration = ordinaryDeclaration("diamond");
    const outcome = { schemaVersion: 1, goal: "diamond", startedAt: declaration.startedAt,
      finishedAt: "2026-11-23T14:06:01.000Z", status: "interrupted", progress: null,
      exits: { server: { code: 0, signal: null } } };
    for (const [file, content] of Object.entries({
      "outcome.json": JSON.stringify(outcome),
      "history.jsonl": JSON.stringify({ event: "closed", status: "interrupted", at: outcome.finishedAt }) + "\n",
      "screen.mp4": "recording", "server/world/level.dat": "world", "server/world/session.lock": "lock",
    })) await writeFile(join(run, file), content);
    const signal = new AbortController().signal;
    await writeFile(join(run, "declaration.json"), JSON.stringify(declaration));
    expect((await savedWorld(name, "diamond_pickaxe", signal, [runs])).world).toBe(world);
    for (const changed of [{ claimScope: "ore-assisted-diagnostic" }, { campaignProof: false }]) {
      await writeFile(join(run, "declaration.json"), JSON.stringify({ ...declaration, ...changed }));
      await expect(savedWorld(name, "diamond_pickaxe", signal, [runs])).rejects.toThrow("Cannot continue");
    }
  } finally { await rm(root, { recursive: true, force: true }); }
});

const portalName = "2026-11-23T14-05-01.000Z-nether_portal-Ab1Cd2";
const player = "12345678-1234-3456-8123-123456789abc";
const inventoryFile = `playerdata/${player}.dat`;

async function portalFixture(root: string) {
  const agent = join(root, "local/survival-agent");
  const runs = join(agent, "runs"), run = join(runs, portalName);
  const world = join(run, "server/world"), checkpoint = join(agent, "checkpoints", portalName);
  const declaration = ordinaryDeclaration("nether_portal");
  const { goal, startedAt, claimScope } = declaration;
  const exit = { code: 0, signal: null };
  const outcome = { schemaVersion: 1, goal, startedAt, claimScope, world: declaration.world,
    finishedAt: "2026-11-23T14:35:01.000Z", status: "won",
    progress: { goal, status: "won", won: true, alive: true, tick: 35000, x: 2, y: 64, z: 3, health: 20,
      dimension: "minecraft:the_nether", frame_blocks: 10, ignited: true,
      inventory: { "minecraft:flint_and_steel": 1, "minecraft:bread": 3 } },
    verification: { verified: true, scope: claimScope },
    exits: { server: exit, client: exit, recorder: exit },
    clientDiagnostics: ["x".repeat(66_000)] };
  const drained = { event: "server_drained", at: "2026-11-23T14:35:00.000Z", dimensionsSaved: true, escalation: null };
  const closed = { event: "closed", at: outcome.finishedAt, status: "won" };
  const files = {
    "level.dat": "level", "session.lock": "lock", "region/r.0.0.mca": "overworld",
    "DIM-1/region/r.0.0.mca": "nether", [inventoryFile]: "flint and steel, three bread",
    [`stats/${player}.json`]: JSON.stringify({ stats: {
      "minecraft:used": { "minecraft:obsidian": 10, "minecraft:flint_and_steel": 1 },
    } }),
    [`advancements/${player}.json`]: JSON.stringify({
      "minecraft:story/enter_the_nether": { done: true, criteria: { entered_nether: "2026-11-23 14:34:55 +0000" } },
    }),
  };
  for (const dir of ["region", "DIM-1/region", "playerdata", "stats", "advancements"])
    await mkdir(join(world, dir), { recursive: true, mode: 0o700 });
  for (const [file, content] of Object.entries(files))
    await writeFile(join(world, file), content, { mode: 0o600 });
  const history = `${JSON.stringify(drained)}\n${JSON.stringify(closed)}\n`;
  for (const [file, content] of Object.entries({
    "declaration.json": JSON.stringify(declaration), "outcome.json": JSON.stringify(outcome),
    "history.jsonl": history, "screen.mp4": "recording",
  })) await writeFile(join(run, file), content, { mode: 0o600 });
  return { runs, run, world, checkpoint, files, declaration, outcome, drained, closed };
}

const observations: ObservationHistory = {
  v: 1, places: [{ dimension: "minecraft:the_nether", tick: 35_000, kind: "arrival", x: 2, y: 64, z: 3 }],
  passages: [{ dimension: "minecraft:overworld", tick: 1200, kind: "navigate", outcome: "partial",
    from: [100, 64, -15], to: [150, 70, -11] }],
};
const cursor = { tick: 35_000, life: 1, visit: 2, dimension: "minecraft:the_nether",
  x: 2, y: 64, z: 3, actorSeq: 13, hostSeq: 21 };

async function rememberedPortal(root: string) {
  const parent = await portalFixture(root);
  const { run, declaration, drained, closed } = parent;
  const scope = { executionSlot: "primary", rememberWorld: true,
    strategy: { strategy: "model", model: "fixture/old", task: "private task", admission: "admitted", drain: "closed" } };
  const outcome = { ...parent.outcome, ...scope, lifecycle: { evidenceReadable: true, savedDeaths: { agreesWithObserved: true } },
    progress: { ...parent.outcome.progress, life: 1, visit: 2, x: 2.013 } };
  const memory = collectWorldMemory();
  memory.bridge.finish(observations, cursor);
  const prepared = (await memory.prepare(run, outcome))!;
  const file = join(run, "world-memory.json");
  await expect(lstat(file)).rejects.toMatchObject({ code: "ENOENT" });
  await writeFile(join(run, "declaration.json"), JSON.stringify({ ...declaration, ...scope }));
  await writeFile(join(run, "outcome.json"), JSON.stringify(outcome));
  await writeFile(join(run, "history.jsonl"),
    `${JSON.stringify(drained)}\n${JSON.stringify({ ...closed, worldMemory: prepared.receipt })}\n`);
  await prepared.publish();
  return { ...parent, outcome, file, proof: prepared.receipt };
}

test("the optional history follows a rotated portal checkpoint only for the exact copied save and lane", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-memory-"));
  try {
    const { runs, run, file, checkpoint, proof, outcome } = await rememberedPortal(root);
    expect((await lstat(file)).mode & 0o777).toBe(0o600);
    expect(JSON.parse(await readFile(file, "utf8"))).toEqual(observations);
    await preservePortalWorld(portalName, runs);
    await rm(run, { recursive: true });
    const signal = new AbortController().signal;
    const source = await savedWorld(portalName, "custom", signal, [runs]);
    const copy = join(root, "vanilla");
    await cp(source.world, copy, { recursive: true });
    const reader = async (name: string, limit: number, privateMode: boolean) => {
      expect(privateMode).toBe(true);
      expect(limit).toBeLessThan(64_000);
      expect(name).toBe("world-memory.json");
      return readFile(join(checkpoint, name), "utf8");
    };
    const restore = () => source.memory?.restore(reader, copy, "primary", signal);
    expect(await restore()).toEqual(observations);
    const view = await restore();
    expect(isObservationHistory(view)).toBe(true);
    expect(view?.places[0]).toMatchObject({kind:"arrival",x:2,y:64,z:3});
    expect(view).not.toHaveProperty("unsettled");
    expect(JSON.stringify(view)).not.toContain(portalName);
    expect(JSON.stringify(view)).not.toContain(proof.save);
    expect(await source.memory?.restore(reader, copy, "parallel", signal)).toBeUndefined();
    const sibling = closedWorldMemory(portalName.replace("Ab1Cd2", "Ab1Cd3"), outcome, proof);
    expect(await sibling?.restore(reader, copy, "primary", signal)).toBeUndefined();
    const changed = closedWorldMemory(portalName, outcome, { ...proof, cursor: { ...cursor, hostSeq: 22 } });
    expect(await changed?.restore(reader, copy, "primary", signal)).toBeUndefined();
    const differentParent = closedWorldMemory(portalName, { ...outcome, claimScope: "continuation-chain",
      world: { ...outcome.world, fresh: false, parentRun: portalName.replace("Ab1Cd2", "Ab1Cd3") } }, proof);
    expect(await differentParent?.restore(reader, copy, "primary", signal)).toBeUndefined();
    await writeFile(join(copy, "DIM-1/region/r.0.0.mca"), "NETHER");
    expect(await restore()).toBeUndefined();
    await writeFile(join(copy, "DIM-1/region/r.0.0.mca"), "nether");
    expect(await restore()).toEqual(observations);
    await writeFile(join(checkpoint, "world-memory.json"), JSON.stringify({ ...observations, places: [] }));
    expect(await restore()).toBeUndefined();
    expect((await savedWorld(portalName, "custom", signal, [runs])).checkpoint).toBe(true);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("an invalid or missing memory companion never disqualifies a reusable checkpoint", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-memory-"));
  try {
    const { runs, run, file, checkpoint } = await rememberedPortal(root);
    const other = join(run, "other");
    await writeFile(other, JSON.stringify(observations), { mode: 0o600 });
    const reject = async () => {
      expect(await preservePortalWorld(portalName, runs)).toBe(checkpoint);
      await expect(lstat(join(checkpoint, "world-memory.json"))).rejects.toMatchObject({ code: "ENOENT" });
      await rm(checkpoint, { recursive: true });
    };
    await chmod(file, 0o644);
    await reject();
    await rm(file);
    await reject();
    await symlink(other, file);
    await reject();
    await rm(file);
    await link(other, file);
    await reject();
    await rm(file);
    await writeFile(file, "x".repeat(40_000), { mode: 0o600 });
    await reject();
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("the original run requires a clean drain and explicit declaration even when the observation file matches", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-memory-"));
  try {
    const { runs, run, outcome, drained, closed, file, declaration } = await rememberedPortal(root);
    const stop = { ...outcome, status: "interrupted", verification: null, operatorStop: { serverSaved: true },
      progress: { ...outcome.progress, won: false } };
    const memory = collectWorldMemory();
    memory.bridge.finish(observations, cursor);
    const prepared = (await memory.prepare(run, stop))!;
    const close = (dimensionsSaved: boolean) => writeFile(join(run, "history.jsonl"),
      `${JSON.stringify({ ...drained, dimensionsSaved })}\n${JSON.stringify({ ...closed, status: stop.status, worldMemory: prepared.receipt })}\n`);
    await writeFile(join(run, "outcome.json"), JSON.stringify(stop));
    const signal = new AbortController().signal;
    const resume = () => savedWorld(portalName, "nether_portal", signal, [runs]);
    await close(true);
    const source = await resume();
    expect(await source.memory?.restore(() => readFile(file, "utf8"), source.world, "primary", signal)).toEqual(observations);
    await close(false);
    expect((await resume()).memory).toBeUndefined();
    await close(true);
    await writeFile(join(run, "declaration.json"), JSON.stringify({ ...declaration, executionSlot: "primary",
      strategy: { strategy: "model" }, rememberWorld: false }));
    expect((await resume()).memory).toBeUndefined();
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("world history needs an opted-in, clean, ordinary closure and matching final actor and host evidence", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-memory-"));
  try {
    const { run, outcome, proof } = await rememberedPortal(root);
    const memory = collectWorldMemory();
    expect(await memory.prepare(run, outcome)).toBeUndefined();
    for (const mismatch of [{ tick: 34_999 }, { actorSeq: 0 }, { hostSeq: -1 }, { visit: 1 }, { life: 2 },
      { dimension: "minecraft:overworld" }, { z: 5 }]) {
      memory.bridge.finish(observations, { ...cursor, ...mismatch });
      expect(await memory.prepare(run, outcome)).toBeUndefined();
    }
    for (const unsafe of [{ ...observations, notes: "private" }, { ...observations, places: Array(65).fill(observations.places[0]) }]) {
      memory.bridge.finish(unsafe, cursor);
      expect(await memory.prepare(run, outcome)).toBeUndefined();
    }
    memory.bridge.finish(observations, cursor);
    for (const mismatch of [{ rememberWorld: false }, { status: "client_exit" }, { claimScope: "ore-assisted-diagnostic" },
      { lifecycle: { evidenceReadable: true, savedDeaths: { agreesWithObserved: false } } },
      { world: { ...outcome.world, crashAutosave: {} } }, { strategy: { ...outcome.strategy, drain: "failed" } },
      { exits: { ...outcome.exits, client: { code: null, signal: "SIGTERM" } } }]) {
      const bad = { ...outcome, ...mismatch };
      expect(await memory.prepare(run, bad)).toBeUndefined();
      expect(closedWorldMemory(portalName, bad, proof)).toBeUndefined();
    }
    expect(closedWorldMemory(portalName, outcome, { ...proof, v: 2 })).toBeUndefined();
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("a private portal checkpoint survives run rotation and takes precedence for a different goal", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-portal-"));
  try {
    const { runs, run, world, checkpoint, files } = await portalFixture(root);
    const saved = join(checkpoint, "server/world");
    const signal = new AbortController().signal;
    const resume = () => savedWorld(portalName, "diamond_pickaxe", signal, [runs]);
    expect(await preservePortalWorld(portalName, runs)).toBe(checkpoint);
    expect((await resume()).memory).toBeUndefined();
    expect((await lstat(checkpoint)).mode & 0o077).toBe(0);
    await expect(lstat(join(checkpoint, "screen.mp4"))).rejects.toMatchObject({ code: "ENOENT" });
    expect(await preservePortalWorld(portalName, runs)).toBe(checkpoint);
    expect((await resume()).world).toBe(saved);
    for (const goal of ["beat_game", "custom"] as const) {
      expect((await savedWorld(portalName, goal, signal, [runs])).world).toBe(saved);
    }
    const history = new RunHistory(root);
    expect(await history.canContinue(portalName)).toBe(true);
    expect(await history.canContinue(portalName, "nether_portal")).toBe(false);
    expect(await history.canContinue(portalName, "diamond_pickaxe")).toBe(true);
    expect((await history.list("nether_portal", null)).items).toMatchObject([{ run: portalName, canContinue: true }]);
    await writeFile(join(world, inventoryFile), "changed after preservation");
    await rm(run, { recursive: true });
    expect((await resume()).world).toBe(saved);
    for (const [file, content] of Object.entries(files))
      expect(await readFile(join(saved, file), "utf8")).toBe(content);
    await expect(savedWorld(portalName, "nether_portal", signal, [runs])).rejects.toThrow("Cannot continue");
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("a clean stop after ignition preserves the frame without claiming Nether entry", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-ignition-"));
  try {
    const { runs, run, world, outcome, drained, closed } = await portalFixture(root);
    await rm(join(world, "DIM-1"), { recursive: true });
    await rm(join(world, "advancements", `${player}.json`));
    const stopped = { ...outcome, status: "interrupted", verification: null, operatorStop: { serverSaved: true },
      progress: { ...outcome.progress, won: false, dimension: "minecraft:overworld" } };
    await writeFile(join(run, "history.jsonl"),
      `${JSON.stringify(drained)}\n${JSON.stringify({ ...closed, status: "interrupted" })}\n`);
    for (const change of [{ frame_blocks: 9 }, { ignited: false }, { alive: false }]) {
      await writeFile(join(run, "outcome.json"), JSON.stringify({ ...stopped, progress: { ...stopped.progress, ...change } }));
      await expect(preservePortalWorld(portalName, runs)).rejects.toThrow();
    }
    await writeFile(join(run, "outcome.json"), JSON.stringify(stopped));
    const checkpoint = await preservePortalWorld(portalName, runs);
    expect(JSON.parse(await readFile(join(checkpoint, "checkpoint.json"), "utf8")).entered).toBe(false);
    const source = await savedWorld(portalName, "diamond", new AbortController().signal, [runs]);
    expect(source.world).toBe(join(checkpoint, "server/world"));
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("portal preservation requires an unassisted verified win and a confirmed clean server drain", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-portal-"));
  try {
    const { runs, run, checkpoint, declaration, outcome, drained, closed } = await portalFixture(root);
    const reject = async (file: string, content: string) => {
      await writeFile(join(run, file), content);
      await expect(preservePortalWorld(portalName, runs)).rejects.toThrow();
      await expect(lstat(checkpoint)).rejects.toMatchObject({ code: "ENOENT" });
    };
    await reject("declaration.json", JSON.stringify({ ...declaration, claimScope: "ore-assisted-diagnostic" }));
    await writeFile(join(run, "declaration.json"), JSON.stringify(declaration));
    for (const change of [{ campaignProof: false }, { verification: { ...outcome.verification, verified: false } },
      { exits: { ...outcome.exits, server: { code: 1, signal: null } } }])
      await reject("outcome.json", JSON.stringify({ ...outcome, ...change }));
    await writeFile(join(run, "outcome.json"), JSON.stringify(outcome));
    await reject("history.jsonl", `${JSON.stringify(closed)}\n`);
    for (const change of [{ dimensionsSaved: false }, { escalation: "SIGTERM" }])
      await reject("history.jsonl", `${JSON.stringify({ ...drained, ...change })}\n${JSON.stringify(closed)}\n`);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("portal preservation rejects path aliases and symlinks inside the world", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-portal-"));
  try {
    const { runs, run, world, checkpoint } = await portalFixture(root);
    for (const alias of [`./${portalName}`, `../runs/${portalName}`])
      await expect(preservePortalWorld(alias, runs)).rejects.toThrow();
    await symlink(join(run, "screen.mp4"), join(world, "DIM-1/region/r.1.0.mca"));
    await expect(preservePortalWorld(portalName, runs)).rejects.toThrow();
    await expect(lstat(checkpoint)).rejects.toMatchObject({ code: "ENOENT" });
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("only a save-aligned continuation inherits indexed terrain, never live history", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-terrain-"));
  try {
    const { run, outcome, world } = await rememberedPortal(root);
    const archive = join(run, "player/world");
    const index = "index_minecraft@the_nether=gold_ore";
    const cell = "minecraft@the_nether_-2_0_3.section";
    await mkdir(join(archive, index), { recursive: true, mode: 0o700 });
    await writeFile(join(archive, cell), "section", { mode: 0o600 });
    await writeFile(join(archive, index, "-2_0_3.bits"), "bits", { mode: 0o600 });
    await writeFile(join(archive, "history.gz"), "must stay here");
    const m = collectWorldMemory();
    m.bridge.finish(observations, cursor);
    const closed = (await m.prepare(run, outcome))!;
    expect(closed.receipt.terrain).toHaveLength(64);
    const source = closedWorldMemory(portalName, outcome, closed.receipt)!;
    const reader = async () => JSON.stringify(observations);
    const signal = AbortSignal.timeout(8_000);
    const parent = await open(run, "r");
    try {
      const child = join(root, "child");
      expect(await source.terrain(observations, parent.fd, child, signal)).toBeFalse();
      expect(await source.restore(reader, world, "parallel", signal)).toBeUndefined();
      const verified = (await source.restore(reader, world, "primary", signal))!;
      expect(await source.terrain(verified, parent.fd, child, signal)).toBeTrue();
      expect(await readFile(join(child, "player/world", cell), "utf8")).toBe("section");
      expect(await readFile(join(child, "player/world", index, "-2_0_3.bits"), "utf8")).toBe("bits");
      await expect(lstat(join(child, "player/world/history.gz"))).rejects.toMatchObject({ code:"ENOENT" });
      await writeFile(join(archive, cell), "changed");
      expect(await source.terrain(verified, parent.fd, join(root, "other"), signal)).toBeFalse();
      await expect(lstat(join(root, "other/player/world"))).rejects.toMatchObject({ code:"ENOENT" });
      await writeFile(join(archive, "pending"), "");
      expect((await m.prepare(run, outcome))?.receipt.terrain).toBeUndefined();
      await rm(join(archive, "pending"));
      await rm(join(archive, cell));
      await symlink(join(archive, "history.gz"), join(archive, cell));
      expect((await m.prepare(run, outcome))?.receipt.terrain).toBeUndefined();
    } finally { await parent.close(); }
  } finally { await rm(root,{ recursive:true, force:true }); }
});
