import { expect, test } from "bun:test";
import { chmod, cp, lstat, mkdir, mkdtemp, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { modelStopChannel, reconnectSource, savedWorld } from "../src/agent/run.ts";
import { collectWorldMemory, MODEL_STOP } from "../src/agent/world-memory.ts";
import { closedModelStop, reconnectLaunch, retryParent } from "../src/server/reconnect.ts";
import { survivalArguments } from "../src/server/survival-agent.ts";
import type { ObservationHistory } from "../src/strategist/observation-schema.ts";

const name = "2026-11-23T14-05-01.000Z-custom-Ab1Cd2";
const account = "f".repeat(64), other = "a".repeat(64);
const player = "12345678-1234-3456-8123-123456789abc";
const model = { provider: "fixture", modelId: "test", reasoning: "high" as const };
const task = "Look for a campsite";
const cursor = { tick: 40, life: 1, visit: 1, dimension: "minecraft:overworld",
  x: 25, y: 64, z: 7, actorSeq: 13, hostSeq: 21 };
const observations: ObservationHistory = {
  v: 1, places: [{ dimension: "minecraft:overworld", tick: 30, kind: "camp_bed", x: 23, y: 64, z: 7 }], passages: [],
};
const strategy = { v: 1 as const, notes: "Check the campsite.", recent: [],
  interrupted: [{ kind: "gather_wood", target: "logs", count: 2 }] };
const exit = { code: 0, signal: null };
const startedAt = "2026-11-23T14:05:01.000Z", finishedAt = "2026-11-23T14:06:01.000Z";
const drained = { event: "server_drained", at: finishedAt, dimensionsSaved: true, escalation: null };

async function fixture(dir: string, context = true, wikiEnabled?: boolean) {
  const runs = join(dir, "runs"), run = join(runs, name), world = join(run, "server/world");
  for (const child of ["region", "stats", "playerdata"])
    await mkdir(join(world, child), { recursive: true, mode: 0o700 });
  const put = (file: string, value: unknown) => writeFile(join(run, file),
    typeof value === "string" ? value : JSON.stringify(value), { mode: 0o600 });
  const read = (file: string) => readFile(join(run, file), "utf8");
  await put("server/world/level.dat", "vanilla");
  await put("server/world/session.lock", "lock");
  await put(`server/world/playerdata/${player}.dat`, "player");
  await put(`server/world/stats/${player}.json`, { stats: {} });
  await put("server/world/region/r.0.0.mca", "region");
  await put("screen.mp4", "recording");
  const declaration = {
    schemaVersion: 1, startedAt, goal: "custom" as const, minecraftVersion: "1.21.4",
    claimScope: "fresh-attempt", agentJarSha256: "b".repeat(64), executionSlot: "primary",
    connection: { host: "127.0.0.1", auth: "host-verified-official-launcher" }, recording: { file: "screen.mp4" },
    world: { type: "vanilla", mode: "survival", difficulty: "normal", fresh: true, seed: "random" },
    strategy: { strategy: "model" as const, model: "fixture/test", selection: model, task, wikiEnabled },
  };
  const status = "interrupted";
  const outcome = {
    ...declaration, status, finishedAt, finalStage: "playing", verification: null,
    modelStop: { v: 1, kind: "network", stage: "saved", serverSaved: true, reconnectable: false, hasContext: false },
    strategy: { ...declaration.strategy, admission: "admitted", drain: "closed", failureKind: "network" },
    lifecycle: { evidenceReadable: true, savedDeaths: { agreesWithObserved: true } },
    progress: { ...cursor, goal: declaration.goal, alive: true, won: false, health: 20 },
    exits: { server: exit, client: exit, recorder: exit },
  };
  const memory = collectWorldMemory();
  if (context) memory.bridge.finish(observations, cursor, strategy);
  const retry = (await memory.prepareReconnect(run, outcome, `${player}.json`, account))!;
  outcome.modelStop.reconnectable = true;
  outcome.modelStop.hasContext = retry.hasContext;
  const closed = { event: "closed", status, at: finishedAt, reconnect: retry };
  await put("declaration.json", declaration);
  await put("outcome.json", outcome);
  await put("history.jsonl", `${JSON.stringify(drained)}\n${JSON.stringify(closed)}\n`);
  await put(MODEL_STOP, outcome.modelStop);
  return { runs, run, world, declaration, outcome, put, read, closed };
}

test("the first failure stops the owner and publishes only a private saving notice", async () => {
  const dir = await mkdtemp(join(tmpdir(), "model-stop-"));
  try {
    const owner = new AbortController();
    const channel = modelStopChannel(dir, owner.signal, status => owner.abort(status));
    channel.onFailure("private detail", "network");
    channel.onFailure("second detail", "quota");
    expect(owner.signal.reason).toBe("interrupted");
    expect(await channel.result(true)).toMatchObject({ kind: "network", stage: "saved", serverSaved: true, reconnectable: false });
    const marker = join(dir, MODEL_STOP);
    expect((await lstat(marker)).mode & 0o777).toBe(0o600);
    expect(JSON.parse(await readFile(marker, "utf8"))).toEqual({ v: 1, kind: "network", stage: "saving",
      serverSaved: false, reconnectable: false, hasContext: false });
    for (const kind of ["authorization", "quota", "evidence", "provider"] as const) {
      const request = new AbortController();
      const blocked = modelStopChannel(dir, request.signal, status => request.abort(status));
      blocked.onFailure("private", kind);
      expect(request.signal.reason).toBe("failed");
      expect(await blocked.result(false)).toMatchObject({ kind, stage: "failed", serverSaved: false, reconnectable: false });
    }
    const operator = modelStopChannel(dir, owner.signal, () => { throw new Error("already stopped"); });
    operator.onFailure("late failure", "network");
    expect(await operator.result(true)).toBeUndefined();
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test.each([true, false])("Reconnect verifies the actual copy and original account with context = %p", async context => {
  const dir = await mkdtemp(join(tmpdir(), "model-stop-"));
  try {
    const { runs, run, world, read, outcome } = await fixture(dir, context);
    const signal = new AbortController().signal;
    const retry = (await savedWorld(name, "custom", signal, [runs])).reconnect!;
    const source = () => reconnectSource(name, [runs]);
    expect(await source()).toEqual({ goal: "custom", model, task, rememberWorld: false, wikiEnabled: false, hasContext: context });
    const request = { run: name, hasContext: context };
    expect(await closedModelStop(runs, name, outcome.modelStop)).toMatchObject({ reconnectable: true, hasContext: context });
    expect(await reconnectLaunch(runs, { ...request, hasContext: !context })).toBeNull();
    const launch = (await reconnectLaunch(runs, request))!;
    expect(survivalArguments(launch)).toEqual(["--strategy", "model", "--model", "fixture/test", "--reasoning", "high",
      "--task", task, "custom", "--reconnect-from", name]);
    expect(await retryParent(runs, launch)).toEqual(request);
    const regular = { model, task, strategy: "model" as const };
    expect(retry.matches("primary", regular, false)).toBe(true);
    expect(retry.matches("primary", regular, false, true)).toBe(false);
    expect(retry.matches("parallel", regular, false)).toBe(false);
    expect(retry.matches("primary", regular, true)).toBe(false);
    expect(retry.matches("primary", { ...regular, task: "A new objective" }, false)).toBe(false);
    for (const change of [{ provider: "other" }, { modelId: "other" }, { reasoning: undefined }])
      expect(retry.matches("primary", { ...regular, model: { ...model, ...change } }, false)).toBe(false);
    const scope = (await retry.scope(read))!;
    expect(scope(account)).toBe(true);
    expect(scope(other)).toBe(false);
    expect(scope(undefined)).toBe(false);
    const copy = join(dir, "copy");
    await cp(world, copy, { recursive: true });
    const restore = (who: string) => retry.restore(read, copy, signal, who);
    expect(await restore(other)).toBeUndefined();
    expect(await restore(account)).toEqual({ initial: context ? observations : undefined, reconnect: context ? strategy : undefined });
    expect((await lstat(join(run, "reconnect.json"))).mode & 0o777).toBe(0o600);
    await expect(lstat(join(run, "world-memory.json"))).rejects.toMatchObject({ code: "ENOENT" });
    const text = await read("reconnect.json");
    for (const sensitive of [account, task, "fixture/test", name, "vanilla"]) expect(text).not.toContain(sensitive);
    await writeFile(join(copy, "level.dat"), "VANILLA");
    expect(await restore(account)).toBeUndefined();
    expect(await source()).not.toBeNull();
    await writeFile(join(world, "region/r.0.0.mca"), "REGION");
    expect(await source()).toBeNull();
    expect(await reconnectLaunch(runs, request)).toBeNull();
    expect(await reconnectSource(name, [runs], false)).toMatchObject({ hasContext: context });
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("a reconnect cannot borrow a sibling, operator stop, changed account record or incomplete save", async () => {
  const dir = await mkdtemp(join(tmpdir(), "model-stop-"));
  try {
    const { runs, run, put, read, outcome, declaration, closed } = await fixture(dir);
    const sibling = name.replace("Ab1Cd2", "Ab1Cd3");
    await cp(run, join(runs, sibling), { recursive: true });
    expect(await reconnectSource(sibling, [runs])).toBeNull();
    const source = () => reconnectSource(name, [runs]);
    for (const mismatch of [{ operatorStop: { serverSaved: true } }, { status: "failed" },
      { strategy: { ...outcome.strategy, failureKind: "authorization" } },
      { modelStop: { ...outcome.modelStop, kind: "quota" } }, { modelStop: { ...outcome.modelStop, serverSaved: false } },
      { modelStop: { ...outcome.modelStop, hasContext: false } }]) {
      await put("outcome.json", { ...outcome, ...mismatch });
      expect(await source()).toBeNull();
    }
    await put("outcome.json", outcome);
    await put("declaration.json", { ...declaration, rememberWorld: true });
    expect(await source()).toBeNull();
    await put("declaration.json", declaration);
    await put("history.jsonl", JSON.stringify(closed) + "\n");
    expect(await source()).toBeNull();
    await put("history.jsonl", `${JSON.stringify(drained)}\n${JSON.stringify(closed)}\n`);
    expect(await source()).not.toBeNull();
    const packet = join(run, "reconnect.json");
    const original = JSON.parse(await read("reconnect.json"));
    await put("reconnect.json", { ...original, account: other });
    expect(await source()).toBeNull();
    await put("reconnect.json", original);
    await chmod(packet, 0o644);
    expect(await source()).toBeNull();
    await rm(packet);
    await symlink(join(runs, sibling, "reconnect.json"), packet);
    expect(await source()).toBeNull();
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test.each([true, false])("a recorded wiki choice of %p binds the declaration, outcome and reconnect command", async enabled => {
  const dir = await mkdtemp(join(tmpdir(), "model-stop-"));
  try {
    const { runs, put, declaration, outcome } = await fixture(dir, true, enabled);
    const retry = (await savedWorld(name, "custom", new AbortController().signal, [runs])).reconnect!;
    const settings = { model, task, strategy: "model" as const };
    expect(await reconnectSource(name, [runs])).toMatchObject({ wikiEnabled: enabled });
    expect(retry.matches("primary", settings, false)).toBe(!enabled);
    expect(retry.matches("primary", settings, false, enabled)).toBe(true);
    expect(retry.matches("primary", settings, false, !enabled)).toBe(false);
    for (const wikiEnabled of [!enabled, null, "true", 1]) {
      await put("declaration.json", { ...declaration, strategy: { ...declaration.strategy, wikiEnabled } });
      expect(await reconnectSource(name, [runs])).toBeNull();
      await put("outcome.json", { ...outcome, strategy: { ...outcome.strategy, wikiEnabled } });
      expect(await reconnectSource(name, [runs])).toBeNull();
      await put("outcome.json", outcome);
    }
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("the desktop requires explicit wiki consent to restore a wiki-enabled run", async () => {
  const dir = await mkdtemp(join(tmpdir(), "model-stop-"));
  try {
    const { runs } = await fixture(dir, true, true);
    const request = { run: name, hasContext: true, wikiEnabled: true };
    expect(await reconnectLaunch(runs, { run: name, hasContext: true })).toBeNull();
    const launch = (await reconnectLaunch(runs, request))!;
    expect(launch.wiki).toBe(true);
    expect(survivalArguments(launch).slice(-3)).toEqual(["--reconnect-from", name, "--wiki"]);
    expect(await retryParent(runs, launch)).toEqual(request);
  } finally { await rm(dir, { recursive: true, force: true }); }
});
