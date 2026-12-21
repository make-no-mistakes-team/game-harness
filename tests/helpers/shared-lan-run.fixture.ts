import assert from "node:assert/strict";
import * as childProcess from "node:child_process";
import { EventEmitter } from "node:events";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { mock } from "bun:test";
import { LAN_GUEST_NAME, offlineUuid } from "../../src/minecraft/local-profile.ts";
import { LanHostPresence } from "../../src/server/managed-lan.ts";
import type { AgentDisplay } from "../../src/server/video.ts";

// Exercise the desktop supervisor with synthetic runner output and local world
// state. No Minecraft accounts, live game clients, or model calls are involved.
const scenario = process.argv[2];
const directory = await mkdtemp(path.join(tmpdir(), "shared-lan-run-"));
const runs = path.join(directory, "local/survival-agent/runs");
const settings = path.join(directory, "settings");
const source = path.join(directory, "original");
const checkpoint = path.join(directory, "checkpoint");
const hostId = "5b9e71e3-ea29-4e96-841c-421dda290614";
const agentId = "c50706b0-3ab7-4c89-8bb2-0721b4b1dbaf";
const guest = scenario?.startsWith("guest-") ?? false;
const localName = "HostFixture";
const profile = guest ? { id: offlineUuid(LAN_GUEST_NAME), name: LAN_GUEST_NAME, authentication: "local-lan-guest" } :
  { id: agentId, name: "AgentFixture" };
const presence = guest ? new LanHostPresence(offlineUuid(localName), localName) : new LanHostPresence(hostId);
const shutdown = new AbortController();
const limitReason = "The shared world reached its storage limit.";
let launches = 0;
let secondRun = "";
let published = 0;
let healthy = true;
let stop: (() => Promise<string>) | undefined;

const serverArtifacts = await import("../../src/minecraft/server-artifact.ts");
const operator = await import("../../src/agent/operator-stop.ts");
mock.module("../../src/agent/operator-stop.ts", () => ({ ...operator, requestOperatorStop: async () => await stop?.() ?? null }));
mock.module("../../src/minecraft/server-artifact.ts", () => ({ ...serverArtifacts, prepareAgentServerArtifact: async () => "/fixture" }));
mock.module("../../src/minecraft/lan-host.ts", () => ({ bindLanHost: async () => ({
  folder: source, identity: "fixture", hostName: async () => scenario === "guest-no-name" ? undefined : localName,
  observe: async () => {
    if (launches > 0 && (scenario === "observer-failure" || scenario === "replaced-before-progress")) throw new Error("session replaced");
    return launches === 0 ? "open" : "saved";
  }, acquire: async () => ({ settings: { gameType: 0, hardcore: false }, close: async () => {} }), close: async () => {},
}) }));
mock.module("../../src/server/managed-lan.ts", () => ({ startManagedLan: async () => ({
  port: 25566, shutdown: shutdown.signal, saveHealthy: () => healthy,
  get hostDeparture() { return presence.nextDeparture; },
  hostPresent: async () => guest && scenario === "guest-stop",
  async close(...args: unknown[]) {
    assert.notEqual(args[0], false, "A ready world must be saved even when the agent never played");
    if (!healthy) return false;
    await writeFile(source, await readFile(checkpoint));
    published++;
    return true;
  },
}) }));

mock.module("node:child_process", () => ({ ...childProcess, spawn(command: string, args: string[], options: { env: NodeJS.ProcessEnv }) {
  assert.equal(command, "fixture-xvfb");
  assert.equal(args.includes("--lan-guest"), guest);
  if (guest) assert.equal(options.env.GAMEHARNESS_LAN_PROFILE_ID, undefined);
  const index = ++launches;
  const name = `2026-12-01T12-00-00.000Z-diamond-${String(index).padStart(6, "0")}`;
  const run = path.join(runs, name);
  const child = Object.assign(new EventEmitter(), { stdout: new PassThrough(), stderr: new PassThrough(), exitCode: null as number | null, signalCode: null });
  const attempt = (agent as unknown as { active: { display: AgentDisplay } }).active;
  attempt.display = { display: ":111", authority: "fixture", ffmpeg: "fixture", live: () => child.exitCode === null };
  const finish = async (status: string) => {
    stop = undefined;
    await writeFile(path.join(run, "outcome.json"), JSON.stringify({ schemaVersion: 1, goal: "diamond", status, drained: true, claimScope: "local-lan", operatorStop: { source: ["operator-stop", "heartbeat-stop"].includes(scenario ?? "") ? "operator" : "handoff" },
      progress: { playerTaskStop: scenario === "player-stop" } }));
    child.exitCode = 1;
    child.stdout.end();
    child.stderr.end();
    child.emit("close", 1);
    return name;
  };
  void (async () => {
    await mkdir(run, { recursive: true, mode: 0o700 });
    await writeFile(path.join(run, "lan-profile.json"), JSON.stringify(scenario === "guest-wrong-profile"
      ? { ...profile, name: "AnotherPlayer" } : profile));
    await writeFile(path.join(run, "joined-player.json"), JSON.stringify({ run: name, id: scenario === "wrong-player" ? hostId : profile.id }));
    stop = () => finish(scenario === "heartbeat-stop" ? "heartbeat_lost" : "interrupted");
    if ((index === 1 || guest) && scenario !== "replaced-before-progress") await writeFile(path.join(run, "progress.json"), JSON.stringify({ goal: "diamond", tick: 1 }));
    child.stdout.write(`${run}\n`);
    if (index !== 2) return;
    secondRun = run;
    await writeFile(checkpoint, "human changed the world during reconnect");
    if (scenario === "guest-stop") return;
    if (!guest) presence.observe(`[12:00:00] [User Authenticator #1/INFO]: UUID of player HostFixture is ${hostId}`);
    presence.observe("[12:00:01] [Server thread/INFO]: HostFixture[/127.0.0.1:41320] logged in with entity id 7 at (0.0, 65.0, 0.0)");
    presence.observe("[12:00:02] [Server thread/INFO]: HostFixture lost connection: Disconnected");
    if (scenario === "human-save") await finish("failed");
    if (scenario === "repeat-save-failure") {
      healthy = false;
      await finish("interrupted");
    }
  })().catch(error => { console.error(error); child.emit("close", 1); });
  return child;
} }));

const { SurvivalAgent } = await import("../../src/server/survival-agent.ts");
const agent = new SurvivalAgent(directory, settings);
Object.assign(agent, { prerequisites: async () => ({ wrapper: "fixture-xvfb", xvfb: "fixture", ffmpeg: "fixture", java: "fixture" }) });

async function waitFor(match: (state: ReturnType<typeof agent.snapshot>) => boolean) {
  const deadline = AbortSignal.timeout(3500);
  while (true) {
    const state = agent.snapshot();
    if (match(state)) return state;
    deadline.throwIfAborted();
    await Bun.sleep(10);
  }
}

try {
  await mkdir(settings);
  await writeFile(path.join(settings, "provisioning-consent.json"), JSON.stringify({ eulaAccepted: true,
    minecraftVersion: "1.21.4", eulaUrl: "https://www.minecraft.net/en-us/eula" }));
  await writeFile(source, "original save");
  await agent.start({ goal: "diamond", strategy: "deterministic", lanPort: 25565, lanGuest: guest,
    lanHandoff: { folder: source, policy: scenario === "guest-end" ? "end" : guest && scenario !== "guest-ask" ? "continue" : "ask" } });
  if (guest) {
    if (scenario === "guest-ask") {
      const first = await waitFor(s => !!s.hostChoice);
      assert.equal(launches, 1);
      agent.answerHostChoice({ id: first.hostChoice!, choice: "continue", remember: false });
      const second = await waitFor(s => !!s.hostChoice && s.hostChoice !== first.hostChoice);
      assert.equal(launches, 2);
      agent.answerHostChoice({ id: second.hostChoice!, choice: "end", remember: false });
    }
    if (scenario === "guest-stop") {
      await waitFor(s => s.phase === "playing" && !!s.worldPort);
      agent.stop();
      const open = await waitFor(s => s.phase === "hosting");
      assert.equal(published, 0);
      agent.finishWorld(open.worldPort!);
    }
    const result = await waitFor(s => s.phase === "ended");
    const shared = scenario === "guest-stop" || scenario === "guest-ask";
    assert.equal(launches, shared ? 2 : scenario === "guest-no-name" ? 0 : 1);
    assert.equal(published, shared ? 1 : 0);
    if (shared) assert.match(result.status, /Changes saved/);
    if (scenario === "guest-wrong-profile") assert.match(result.status, /identity/);
  } else if (["observer-failure", "replaced-before-progress", "operator-stop", "player-stop", "heartbeat-stop"].includes(scenario ?? "")) {
    await waitFor(state => state.phase === "ended");
    assert.equal(launches, 1);
    assert.equal(published, 0);
    assert.equal(await readFile(source, "utf8"), "original save");
  } else {
  const original = await waitFor(state => state.hostChoice !== undefined);
  agent.answerHostChoice({ id: original.hostChoice!, choice: "continue", remember: scenario !== "early-departure" });
  if (scenario === "wrong-player") {
    const ended = await waitFor(state => state.phase === "ended");
    assert(ended.status.includes("identity"));
    assert.equal(launches, 1);
    assert.equal(published, 0);
  } else if (scenario === "early-departure") {
    const again = await waitFor(state => state.hostChoice !== undefined && state.hostChoice !== original.hostChoice);
    assert.equal(again.phase, "awaiting_host_choice");
    assert(secondRun);
    assert.equal(await Bun.file(path.join(secondRun, "progress.json")).exists(), false);
    shutdown.abort(new Error(limitReason));
  }
  const result = await waitFor(state => state.phase === "ended");
  if (scenario === "repeat-save-failure") {
    assert.equal(launches, 2);
    assert.equal(published, 0);
    assert.equal(await readFile(source, "utf8"), "original save");
    assert(result.status.includes("Could not confirm"));
  } else if (scenario !== "wrong-player") {
  assert.equal(launches, 2);
  assert.equal(published, 1);
  assert.equal(result.hostChoice, undefined);
  assert.match(result.status, /Changes saved to the original world/);
  if (scenario === "early-departure") assert(result.status.includes(limitReason));
  assert.equal(await readFile(source, "utf8"), "human changed the world during reconnect");
  }
  }
} finally {
  await agent.close();
  await rm(directory, { recursive: true, force: true });
}
