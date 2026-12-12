import { Database } from "bun:sqlite";
import { spawn } from "node:child_process";
import { createWriterLease } from "../src/agent/writer-lease.ts";
import { Readiness } from "../src/server/readiness.ts";
import { expect, test } from "bun:test";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { eulaAccepted, laneBusy } from "../src/server/readiness.ts";

test("readiness excludes its own primary run but blocks CLI locks and stranded reservations", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-lane-"));
  const directory = join(root, "local/survival-pilot");
  await mkdir(directory, { recursive: true });
  const primary = new Database(join(directory, "owner.sqlite"), { create: true });
  const secondary = new Database(join(directory, "diagnostic-owner.sqlite"), { create: true });
  const ledger = new Database(join(directory, "admission.sqlite"), { create: true });
  try {
    ledger.run("CREATE TABLE reservations (id INTEGER PRIMARY KEY, survival INTEGER, diagnostic INTEGER)");
    ledger.run("INSERT INTO reservations VALUES (1, 0, 0)");
    expect(laneBusy(root)).toBe(false);
    primary.run("BEGIN IMMEDIATE");
    expect(laneBusy(root)).toBe(true);
    expect(laneBusy(root, true)).toBe(false);
    secondary.run("BEGIN IMMEDIATE");
    expect(laneBusy(root, true)).toBe(true);
    secondary.run("ROLLBACK");
    primary.run("ROLLBACK");
    ledger.run("UPDATE reservations SET survival=4096");
    expect(laneBusy(root)).toBe(true);
    expect(laneBusy(root, true)).toBe(false);
    ledger.run("UPDATE reservations SET survival=0, diagnostic=4096");
    expect(laneBusy(root, true)).toBe(true);
  } finally { ledger.close(); secondary.close(); primary.close(); await rm(root, { recursive: true, force: true }); }
});

test("readiness accepts the same existing EULA consent as the runner", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-consent-"));
  try {
    const directory = join(root, "data"), runtime = join(root, "local/runtime");
    await mkdir(runtime, { recursive: true });
    expect(await eulaAccepted(root, directory)).toBe(false);
    await writeFile(join(runtime, "provisioning-consent.json"), JSON.stringify({ eulaAccepted: true, minecraftVersion: "1.21.4", eulaUrl: "https://www.minecraft.net/en-us/eula" }));
    expect(await eulaAccepted(root, directory)).toBe(true);
    await writeFile(join(runtime, "provisioning-consent.json"), JSON.stringify({ eulaAccepted: true, minecraftVersion: "1.21.3", eulaUrl: "https://www.minecraft.net/en-us/eula" }));
    expect(await eulaAccepted(root, directory)).toBe(false);
  } finally { await rm(root, { recursive: true, force: true }); }
});

for (const lane of ["survival", "diagnostic"]) test.skipIf(process.platform !== "linux")("desktop reclaims only drained " + lane + " writers", async () => {
  const root = await mkdtemp(join(tmpdir(), "desktop-writer-"));
  const directory = join(root, "local/survival-pilot"), run = "2026-12-01T10-00-00.000Z-diamond-Ab1Cd2";
  const runDir = join(root, "local/survival-agent/runs", run);
  await mkdir(directory, { recursive: true }); await mkdir(runDir, { recursive: true, mode: 0o700 });
  const primary = new Database(join(directory, "owner.sqlite"));
  const secondary = new Database(join(directory, "diagnostic-owner.sqlite"));
  const ledger = new Database(join(directory, "admission.sqlite"));
  ledger.exec("CREATE TABLE reservations (id INTEGER, generation INTEGER, survival INTEGER, diagnostic INTEGER); INSERT INTO reservations VALUES(1,0,0,0); CREATE TABLE reservation_writers (lane TEXT, run TEXT, identity TEXT, bytes INTEGER)");
  const lease = await createWriterLease(runDir, AbortSignal.timeout(3000));
  const child = spawn("/usr/bin/sleep", ["30"], { stdio: ["ignore", "ignore", "ignore", lease.fd] });
  const exit = new Promise(resolve => child.once("close", resolve));
  try {
    ledger.query("INSERT INTO reservation_writers VALUES(?,?,?,?)").run(lane, run, lease.receipt.identity, 1);
    ledger.exec("UPDATE reservations SET " + lane + "=1");
    await lease.close();
    const ready = new Readiness(root, root);
    Object.assign(ready, { probes: async () => [] });
    expect((await ready.snapshot()).laneBusy).toBe(true);
    child.kill("SIGTERM"); await exit;
    expect((await ready.snapshot()).laneBusy).toBe(false);
    expect(laneBusy(root)).toBe(false);
    const { SurvivalAgent } = await import("../src/server/survival-agent.ts");
    const agent = new SurvivalAgent(root, root);
    Object.assign(agent, { prerequisites: async () => { throw new Error("fixture has no game"); } });
    expect((await agent.start({ goal: "diamond", strategy: "deterministic" })).phase).toBe("starting");
    await agent.close();
  } finally {
    child.kill("SIGTERM"); await exit;
    primary.close(); secondary.close(); ledger.close();
    await rm(root, { recursive: true, force: true });
  }
});
