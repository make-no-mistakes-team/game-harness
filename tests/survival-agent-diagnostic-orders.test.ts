import { afterEach, expect, test } from "bun:test";
import { mkdir, mkdtemp, readFile, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { DiagnosticTrial, diagnosticAccepted, diagnosticOrderFor, writeArenaPlan } from "../src/diagnostics/orders.ts";
import { MinecraftClient } from "../src/minecraft/client.ts";
import { ModelActorCompatibilityError } from "../src/minecraft/mod-artifact.ts";

const roots: string[] = [];
afterEach(async () => {
  for (const dir of roots.splice(0)) await rm(dir, { recursive: true, force: true });
});

async function fixture() {
  const dir = await mkdtemp(join(tmpdir(), "gh-diagnostic-"));
  roots.push(dir);
  const channel = join(dir, "strategist");
  await mkdir(channel);
  const state = {
    v: 2, run: basename(dir), tick: 40, dimension: "minecraft:overworld", life: 1, visit: 1,
    goal: "nether_portal", recentReceipts: [],
  };
  const publish = (changes: object) => writeFile(join(channel, "state.json"), JSON.stringify({ ...state, ...changes }));
  const file = join(channel, "plan.json");
  const read = async () => JSON.parse(await readFile(file, "utf8"));
  return { dir, publish, file, read };
}

test("only incident replay takes an operator order, and only one bounded skill", () => {
  expect(diagnosticOrderFor(undefined, undefined, true)).toBeUndefined();
  expect(diagnosticOrderFor("pool", undefined, false)).toEqual({ kind: "cast_portal", target: "shore", count: 1 });
  expect(diagnosticOrderFor("incident-replay", "explore_cave:lava:-54", false))
    .toEqual({ kind: "explore_cave", target: "lava", count: -54 });
  for (const invalid of [undefined, "", "gather_wood:logs:0", "constructor:logs:3", "mine_ore:iron:2:3",
    "mine_ore:gold:2", "cast_portal:shore:2", "explore:surface:513", "craft:pick:-2",
    "cast_portal:shore:1,gather_wood:logs:2", "navigate:ridge:4", "descend_drop:auto:-65"])
    expect(() => diagnosticOrderFor("incident-replay", invalid, false)).toThrow("--diagnostic-order");
  for (const lane of [undefined, "pool"] as const)
    expect(() => diagnosticOrderFor(lane, "gather_wood:logs:3", false)).toThrow("--replay-incident");
  for (const lane of ["pool", "incident-replay"] as const)
    expect(() => diagnosticOrderFor(lane, undefined, true)).toThrow("--diagnostic-reveal-ores");
});

test("replay uses the observed visit and keeps the same plan through a repair", async () => {
  const { dir, publish, read, file } = await fixture();
  const trial = new DiagnosticTrial(dir, diagnosticOrderFor("incident-replay", "mine_ore:iron:2", false)!);
  expect(trial.command).toBe("mine_ore:iron:2");
  expect(await trial.observe(10)).toBeUndefined();
  expect(await trial.accepted()).toBeFalse();
  const visit = { life: 2, visit: 3, goal: "iron_pickaxe", dimension: "minecraft:the_nether" };
  await publish(visit);
  expect(await trial.observe(40)).toBeUndefined();
  expect(await read()).toMatchObject({
    v: 2, planId: "diagnostic", run: basename(dir), basisTick: 40, basisLife: 2, basisVisit: 3,
    basisDimension: "minecraft:the_nether", basisWorkIds: [], goalComplete: false, replaceQueue: true,
    tasks: [{ kind: "mine_ore", target: "iron", count: 2, x: null, y: null, z: null, dependsOnPrevious: false }],
  });
  const initialPlan = await stat(file);
  expect(initialPlan.mode & 0o077).toBe(0);
  const appliedPlan = { planId: "diagnostic", accepted: true };
  const repair = { id: "diagnostic-1", outcome: "interrupted", tick: 43 };
  const local = { id: "local-5", outcome: "completed", tick: 48 };
  await publish({ ...visit, tick: 100, appliedPlan, recentReceipts: [repair, local] });
  expect(await trial.observe(100)).toBeUndefined();
  expect(await trial.accepted()).toBeTrue();
  const result = { id: "diagnostic-1", outcome: "partial", tick: 110 };
  await publish({ ...visit, tick: 110, appliedPlan, recentReceipts: [repair, local, result] });
  expect(await trial.observe(110)).toBeUndefined();
  expect(await trial.observe(140)).toContain("partial");
  expect((await stat(file)).ino).toBe(initialPlan.ino);
});

test("a refusal, stale state, or lost life never causes a second grant", async () => {
  const { dir, publish, read } = await fixture();
  const trial = new DiagnosticTrial(dir, diagnosticOrderFor("pool", undefined, false)!);
  await publish({});
  await trial.observe(40);
  const initial = await read();
  await publish({ appliedPlan: { planId: "diagnostic", accepted: false } });
  expect(await trial.observe(41)).toContain("declined");
  expect(await trial.accepted()).toBeFalse();
  await publish({ tick: 42, life: 2, visit: 2 });
  expect(await trial.observe(42)).toContain("life ended");
  await publish({ tick: 43, visit: 2 });
  expect(await trial.observe(43)).toContain("visit ended");
  expect(await trial.observe(444)).toContain("No current observation");
  await publish({ tick: 445 });
  expect(await trial.observe(445)).toContain("No acknowledgment");
  expect(await read()).toEqual(initial);
});

test("the prepared pool can finish its Nether landing before the goal claim", async () => {
  const { dir, publish, read } = await fixture();
  const trial = new DiagnosticTrial(dir, diagnosticOrderFor("pool", undefined, false)!);
  await publish({});
  await trial.observe(40);
  expect((await read()).tasks).toMatchObject([{ kind: "cast_portal", target: "shore", count: 1 }]);
  await publish({ tick: 3500, dimension: "minecraft:the_nether", visit: 2,
    appliedPlan: { planId: "diagnostic", accepted: true } });
  expect(await trial.observe(3500)).toBeUndefined();
  expect(await trial.accepted()).toBeTrue();
});

test("arena fixtures only declare defensive reflexes or one explicit descent", async () => {
  const combat = await fixture();
  expect(await writeArenaPlan(combat.dir)).toBe("combat:auto");
  expect(await combat.read()).toMatchObject({ combatStance: "auto", replaceQueue: false, goalComplete: false, tasks: [] });
  expect(await diagnosticAccepted(combat.dir)).toBeFalse();
  await combat.publish({ appliedPlan: { planId: "unrelated", accepted: true } });
  expect(await diagnosticAccepted(combat.dir)).toBeFalse();
  await combat.publish({ appliedPlan: { planId: "diagnostic", accepted: true } });
  expect(await diagnosticAccepted(combat.dir)).toBeTrue();
  const cliff = await fixture();
  const order = { target: "water_clutch", descentMethod: "water_clutch", targetFloorY: 64, rationale: "clutch test" };
  expect(await writeArenaPlan(cliff.dir, order)).toBe("descend_drop:water_clutch:64");
  expect(await cliff.read()).toMatchObject({ descentMethod: "water_clutch", replaceQueue: true, goalComplete: false,
    tasks: [{ kind: "descend_drop", target: "water_clutch", count: 64 }] });
});

test("staging always rejects an actor without the required work contract", async () => {
  const { dir } = await fixture();
  const actor = join(dir, "incompatible.jar");
  await writeFile(actor, "no work contract");
  const launcher = new MinecraftClient(dir, { dataDir: dir });
  await expect(launcher.stageAgentArtifact(actor)).rejects.toBeInstanceOf(ModelActorCompatibilityError);
});

test("the CLI isolates the two prepared diagnostics before any account or display setup", async () => {
  const parent = "2026-11-23T14-05-01.000Z-diamond-Ab1Cd2";
  const replay = ["diamond", "--replay-incident", parent];
  const order = ["--diagnostic-order", "mine_ore:diamond:1"];
  const model = ["--strategy", "model", "--model", "fixture/model"];
  async function invoke(...args: string[]) {
    const child = Bun.spawn([process.execPath, "--no-env-file", join(import.meta.dir, "../src/agent/run.ts"), ...args], {
      stdout: "pipe", stderr: "pipe", env: { PATH: process.env.PATH, DISPLAY: "" },
    });
    const [code, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
    expect(code).toBe(1);
    expect(stdout).toBe("");
    return stderr;
  }
  expect(await invoke(...replay)).toContain("--diagnostic-order KIND:TARGET:COUNT");
  expect(await invoke(...replay, ...order)).toContain("refusing to use a desktop display");
  expect(await invoke("--diagnostic-pool")).toContain("refusing to use a desktop display");
  expect(await invoke(...replay, ...order, ...order)).toContain("repeated --diagnostic-order");
  expect(await invoke(...replay, ...order, "--diagnostic-reveal-ores")).toContain("requires an explicit model");
  expect(await invoke(...model, ...replay, ...order)).toContain("incident replay");
  expect(await invoke(...model, "diamond", ...order)).toContain("only available with --replay-incident");
  expect(await invoke("--diagnostic-pool", ...order)).toContain("only available with --replay-incident");
  expect(await invoke(...model, "--task", "--diagnostic-order", "custom")).toContain("refusing to use a desktop display");
});
