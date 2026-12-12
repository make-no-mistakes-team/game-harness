import { expect, test } from "bun:test";
import { lstat, mkdir, mkdtemp, readFile, rename, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { preservePortalWorld, savedWorld } from "../src/agent/run.ts";
import { RunHistory } from "../src/server/history.ts";

function ordinaryDeclaration(goal: string) {
  return { schemaVersion: 1, goal, minecraftVersion: "1.21.4",
    agentJarSha256: "a".repeat(64), startedAt: "2026-11-23T14:05:01.000Z",
    connection: { host: "127.0.0.1", auth: "host-verified-official-launcher" },
    recording: { file: "screen.mp4" },
    world: { type: "vanilla", mode: "survival", difficulty: "normal", fresh: true, seed: "random" },
    claimScope: "fresh-attempt" };
}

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
    const changedGoal = { ...outcome, initialGoal: declaration.goal, goal: "stone_pickaxe", goalRevision: 1 };
    await writeFile(join(run, "outcome.json"), JSON.stringify(changedGoal));
    await expect(savedWorld(name, "stone_pickaxe", signal, [runs])).rejects.toThrow("Cannot continue");
    await writeFile(join(run, "active-goal.json"), JSON.stringify({ run: name, goal: changedGoal.goal, revision: 1 }), { mode: 0o600 });
    expect((await savedWorld(name, "stone_pickaxe", signal, [runs])).activeGoal).toBe("stone_pickaxe");
    await writeFile(join(run, "outcome.json"), JSON.stringify(outcome));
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

test("a private portal checkpoint survives run rotation and takes precedence for a different goal", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-portal-"));
  try {
    const { runs, run, world, checkpoint, files } = await portalFixture(root);
    const saved = join(checkpoint, "server/world");
    const signal = new AbortController().signal;
    const resume = () => savedWorld(portalName, "diamond_pickaxe", signal, [runs]);
    expect(await preservePortalWorld(portalName, runs)).toBe(checkpoint);
    expect((await lstat(checkpoint)).mode & 0o077).toBe(0);
    await expect(lstat(join(checkpoint, "screen.mp4"))).rejects.toMatchObject({ code: "ENOENT" });
    expect(await preservePortalWorld(portalName, runs)).toBe(checkpoint);
    expect((await resume()).world).toBe(saved);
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

test("a live change to the portal goal survives history filtering and checkpoint rotation", async () => {
  const root = await mkdtemp(join(tmpdir(), "portal-goal-change-"));
  try {
    const { runs, run, declaration, outcome } = await portalFixture(root);
    const name = portalName.replace("nether_portal", "diamond");
    const dir = join(runs, name);
    await rename(run, dir);
    await writeFile(join(dir, "declaration.json"), JSON.stringify({ ...declaration, goal: "diamond" }));
    await writeFile(join(dir, "outcome.json"), JSON.stringify({ ...outcome, initialGoal: "diamond", goalRevision: 1 }));
    const history = new RunHistory(root);
    expect((await history.replay(name)).run.result).toBe("unknown");
    await expect(preservePortalWorld(name, runs)).rejects.toThrow();
    await writeFile(join(dir, "active-goal.json"), JSON.stringify({ run: name, goal: outcome.goal, revision: 1 }));
    const checkpoint = await preservePortalWorld(name, runs);
    expect((await history.list("diamond", null)).items).toHaveLength(0);
    expect((await history.list("nether_portal", null)).items).toMatchObject([{ run: name, won: true, canContinue: true }]);
    await rm(dir, { recursive: true });
    const saved = await savedWorld(name, "diamond", new AbortController().signal, [runs]);
    expect(saved.world).toBe(join(checkpoint, "server/world"));
    expect(saved.activeGoal).toBe("nether_portal");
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
