#!/usr/bin/env bun
/** Single opt-in practice fight in a fresh loopback world. Never publishes a save or a campaign win. */
import { randomInt } from "node:crypto";
import { spawn, type ChildProcess } from "node:child_process";
import { access, mkdir, mkdtemp, open, readFile, statfs, writeFile } from "node:fs/promises";
import path from "node:path";
import { createInterface } from "node:readline";
import { setTimeout as delay } from "node:timers/promises";
import { parseArgs } from "node:util";
import { readModelSelection } from "../agent/strategy-options.ts";
import { JAVA, MinecraftClient } from "../minecraft/client.ts";
import { requireDragonArenaActor } from "../minecraft/arena-artifact.ts";
import { ARENA_PLAYER, arenaPlayerName, offlineUuid } from "../minecraft/arena-profile.ts";
import { composeMacroStrategist } from "../strategist/strategist.ts";
import { enterArena, fightEnd, prepareArena, practiceCommands, teamKit, trialKit, trialSetup, trialRespawn, trialWon, verifiedKill } from "./dragon-arena.ts";
import { teamScreens, recordingArgs } from "./dragon-video.ts";
import { allocateLoopbackPort, sendServerCommand, stopProcessGroup } from "./server.ts";

const { values } = parseArgs({ options: {
  model: { type: "string" }, mode: { type: "string", default: "practice" },
  agents: { type: "string", default: "1" },
  "no-potions": { type: "boolean", default: false },
  enchanted: { type: "boolean", default: false },
  seconds: { type: "string" }, seed: { type: "string" }, trial: { type: "boolean", default: false },
} });
const mode = values.trial ? "full" : values.mode;
const seed = values.seed ?? (values.trial ? String(randomInt(1, 2 ** 46)) : "421704");
const seconds = values.trial ? 45 * 60 : values.seconds === undefined ? null : Number(values.seconds);
const count = Number(values.agents);
const team = count > 1;
if (values.trial && (team || values.enchanted || values.seconds !== undefined))
  throw new Error("Random End trials use one player, the generated kit and the evaluator's fixed deadline.");
if (![1, 2, 4].includes(count) || team && (mode !== "full" || values.enchanted))
  throw new Error("Use --agents 2 or --agents 4 with --mode full and plain gear for team fights.");
if (!values.model || mode !== "practice" && mode !== "full" && mode !== "portal"
    || (seconds !== null && (!Number.isSafeInteger(seconds) || seconds < 1)) || !/^-?\d{1,18}$/.test(seed))
  throw new Error("Usage: bun run diagnose:dragon --model PROVIDER/MODEL [--trial | --mode practice|full|portal] [--enchanted] [--no-potions] [--agents 1|2|4] [--seconds N] [--seed N]");
const model = readModelSelection(values.model);
const display = process.env.DISPLAY, authority = process.env.XAUTHORITY;
if (!display || !authority) throw new Error("Run with diagnose:dragon on a private Xvfb display.");
const root = path.resolve(import.meta.dir, "../..");
const cache = path.join(root, "local/runtime");
const authDirectory = path.resolve(process.env.GAMEHARNESS_DATA_DIR ?? cache);
const consent = await readFile(path.join(authDirectory, "provisioning-consent.json"), "utf8")
  .then(text => JSON.parse(text)).catch(() => null);
if (consent?.eulaAccepted !== true || consent.minecraftVersion !== "1.21.4" ||
    consent.eulaUrl !== "https://www.minecraft.net/en-us/eula")
  throw new Error("Existing explicit Minecraft 1.21.4 EULA consent is required.");
const serverJar = path.join(cache, "minecraft/server-1.21.4.jar");
const modJar = path.join(root, "mod/build/libs/survival-agent-1.0.jar");
await Promise.all([access(serverJar), access(modJar), access(authority)]);
const out = path.join(root, "local/survival-agent/dragon-diagnostics");
await mkdir(out, { recursive: true, mode: 0o700 });
const disk = await statfs(out);
if (disk.bavail * disk.bsize < 1024 ** 3) throw new Error("Need at least 1 GiB free before starting a fight.");
const run = await mkdtemp(path.join(out, mode + "-"));
const file = (name: string) => path.join(run, name);
const save = (name: string, value: unknown) =>
  writeFile(file(name), JSON.stringify(value, null, 2) + "\n", { mode: 0o600 });
const port = await allocateLoopbackPort();
const serverDir = file("server");
await mkdir(serverDir, { mode: 0o700 });
await writeFile(file("server/eula.txt"), "eula=true\n");
await writeFile(file("server/server.properties"), [
  "server-ip=127.0.0.1", "server-port=" + port, "online-mode=false", "enforce-secure-profile=false",
  "gamemode=spectator", "difficulty=normal", "hardcore=false", "level-name=world", "level-seed=" + seed,
  "view-distance=8", "simulation-distance=6", "max-players=" + (count + 1), "spawn-protection=0", "log-ips=false",
  "enable-rcon=false", "enable-query=false", "",
].join("\n"));
const abort = new AbortController();
const goal = "ender_dragon";
const names = team ? Array.from({ length: count }, (_, i) => arenaPlayerName(i)) : [ARENA_PLAYER];
const trial = values.trial ? trialKit(seed, ARENA_PLAYER) : undefined;
const setup = trial ? trialSetup() : prepareArena(mode);
const objective = [
  "Defeat the Ender Dragon in a prepared Survival fight. Destroy every End crystal before killing the dragon. Choose your own tactics from arena observations.",
  mode === "practice" ? "The practice arena starts without healing crystals." : "A full fight starts with ten healing crystals. Use arena.clearedCrystals for observed disappearances.",
  "Arena skills only: hunt_entity target ender_dragon (track and shoot in flight, melee on landing),",
  "hunt_entity target end_crystal (count = crystals to destroy), explore target scan,",
  "navigate to a nearby safe position with integer x,y,z, use_item food. Do not set dependencies or fieldWork in the arena.",
  "A crystal hunt can search for unseen targets, approach witnessed pillars and use cobblestone to gain elevation,",
  "mine observed iron bars, fire from a safe distance or seek cover for a melee strike without ammunition. Prefer continuous hunts over many short walks. Reassess after progress stops. A committed climb finishes its safe descent before a new order.",
  "Check arena.towerAccess and arena.arenaStructures for current work and observed structures.",
  "Local controls aim, dodge and eat for survival. Reassess targets after failures. Never claim completion.",
].join(" ");
const members = names.map((name, slot) => {
  const dir = team ? file(name) : run;
  const kit = trial?.commands ?? (team ? teamKit(name, slot) : enterArena(mode, name, values.enchanted, mode === "practice" && !values["no-potions"]));
  const role = team ? `${objective} You are ${name}. Your teammates are ${names.filter(n => n !== name).join(", ")}. Avoid friendly fire.` : objective;
  const controller = new AbortController();
  const signal = AbortSignal.any([abort.signal, controller.signal]);
  const strategist = composeMacroStrategist({ model, dir, goal, objective: role, authDirectory,
    signal, assertDisplay() { signal.throwIfAborted(); } });
  const launcher = new MinecraftClient(root, { dataDir: path.join(dir, "client-data"), java: JAVA });
  return { name, slot, dir, kit, strategist, launcher, controller, signal, client: undefined as ChildProcess | undefined,
    joined: false, equipped: 0, deaths: 0, heartbeat: 0, tick: 0, dead: false };
});
let screens: Awaited<ReturnType<typeof teamScreens>> | undefined;
let server: ChildProcess | undefined, video: ChildProcess | undefined;
const log = await open(file("server.log"), "w", 0o600);
const encoder = await open(file("ffmpeg.log"), "w", 0o600);
const stop = () => abort.abort(new Error("Operator stop"));
process.on("SIGTERM", stop);
process.on("SIGINT", stop);
const ended = (p?: ChildProcess) => p && (p.exitCode !== null || p.signalCode !== null || !p.pid);
const command = (cmd: string) => sendServerCommand(server!, cmd);
let ready = false, kill = false, dragonHp: number | undefined, minHp = Infinity;
let crystals: number | undefined, initialCrystals: number | undefined, startHp: number | undefined, start = 0, deaths = 0;
let terrainReady = 0;
let gearLost = false, respawnSet = false;
let firstClearMs: number | undefined, killMs: number | undefined;
let reason = "incomplete", saved = false, finishAt = 0;
const end = "execute in minecraft:the_end run ";
function inspect(line: string) {
  void log.write(line + "\n").catch(() => {});
  const msg = line.match(/^\[[^\]]+\] \[Server thread\/INFO\]: (.*)$/)?.[1];
  if (!msg) return;
  if (/^Done \([^)]+\)! For help/.test(msg)) ready = true;
  for (const member of members) {
    if (msg === member.name + " joined the game") member.joined = true;
    if (msg.startsWith(`Replaced a slot on ${member.name} with `)) member.equipped++;
  }
  if (msg.startsWith("Successfully filled ") || msg === "No blocks were filled") terrainReady++;
  if (msg.endsWith("All dimensions are saved")) saved = true;
  const hp = msg.match(/^Ender Dragon has the following entity data: ([\d.]+)f$/);
  if (hp) {
    dragonHp = Number(hp[1]);
    minHp = Math.min(minHp, dragonHp);
  }
  const count = msg.match(/^Test passed, count: (\d+)$/);
  if (count) crystals = Number(count[1]);
  if (msg === "Test passed") crystals = 1;
  if (msg === "Test failed") crystals = 0;
  if (start && crystals === 0) firstClearMs ??= Date.now() - start;
  if (msg.startsWith("Set spawn point to ") && msg.endsWith(" in minecraft:the_end for " + ARENA_PLAYER)) respawnSet = true;
  if (names.some(name => msg.startsWith(name + " has ")) && / has [1-9]\d* \[ghKills\]$/.test(msg)) {
    kill = true;
    if (start) killMs ??= Date.now() - start;
  }
}
async function waitFor(test: () => boolean, timeout: number, label: string, poll?: () => void) {
  const deadline = Date.now() + timeout;
  let nextPoll = 0;
  while (!test()) {
    abort.signal.throwIfAborted();
    if (ended(server) || members.some(m => ended(m.client)) || ended(video)) throw new Error("Process exited during " + label);
    if (Date.now() > deadline) throw new Error("Timeout during " + label);
    if (poll && Date.now() >= nextPoll) {
      poll();
      nextPoll = Date.now() + 500;
    }
    await delay(150);
  }
}
function query() {
  command(end + "data get entity @e[type=minecraft:ender_dragon,limit=1] Health");
  command(end + "execute if entity @e[type=minecraft:end_crystal]");
  for (const name of names) command("scoreboard players get " + name + " ghKills");
  // Observers joining this private world start in the Overworld in spectator mode.
  const target = members.find(m => !m.dead);
  if (start && target) command(`execute as @a[gamemode=spectator,name=!${target.name}] at @s if dimension minecraft:overworld run tp @s ${target.name}`);
}
async function progress(dir: string) {
  return readFile(path.join(dir, "progress.json"), "utf8").then(text => JSON.parse(text)).catch(() => null);
}
console.log("Dragon diagnostic", run);
try {
  if (team) screens = await teamScreens(run, count);
  const displays = screens?.displays ?? [display];
  const auth = screens?.authority ?? authority;
  const actors = await Promise.all(members.map(async m => {
    const stagedHash = await m.launcher.stageAgentArtifact(modJar, true);
    return requireDragonArenaActor(path.join(m.launcher.directory, "mods/survival-agent.jar"), stagedHash);
  }));
  if (new Set(actors).size !== 1) throw new Error("Arena client artifacts differ");
  await save("declaration.json", { actor: actors[0], goal, mode, seed, seconds, model, objective,
    port, display: displays[0], kit: members[0]!.kit, enchanted: values.enchanted, setup, ...(trial ? { trial, respawn: trialRespawn(ARENA_PLAYER) } : {}),
    ...(team ? { agents: members.map(m => ({ name: m.name, display: displays[m.slot], kit: m.kit })) } : {}),
    assistance: mode === "practice" ? practiceCommands : [] });
  if (trial) await writeFile(file("allow-vanilla-respawn"), "", { mode: 0o600 });
  for (const m of members) await m.strategist.start();
  server = spawn(JAVA, ["-Xms256M", team ? "-Xmx1024M" : "-Xmx1536M", "-XX:-CreateCoredumpOnCrash", "-Duser.home=" + serverDir,
    "-jar", serverJar, "nogui"], { cwd: serverDir, detached: true, stdio: ["pipe", "pipe", log.fd] });
  server.on("error", stop);
  server.stdin?.on("error", () => {});
  createInterface({ input: server.stdout! }).on("line", inspect);
  await waitFor(() => ready, 100_000, "server startup");
  await waitFor(() => members.every(m => m.strategist.outcome().admission !== "not_opened"), 30_000, "model discovery");
  if (members.some(m => m.strategist.outcome().admission !== "admitted")) throw new Error("Selected model unavailable");
  command("scoreboard objectives add ghKills minecraft.killed:minecraft.ender_dragon");

  for (const cmd of setup) if (!cmd.includes(" run fill ")) command(cmd);
  const ffmpeg = Bun.which("ffmpeg");
  if (!ffmpeg) throw new Error("Missing ffmpeg");
  function record() {
    video = spawn(ffmpeg!, recordingArgs(displays, names, file("screen.mp4")),
      { detached: true, stdio: ["pipe", "ignore", encoder.fd], env: { ...process.env, XAUTHORITY: auth } });
    video.on("error", stop);
    video.stdin?.on("error", () => {});
  }
  if (!team) record();
  for (const m of members) {
    if (m.slot > 0) await delay(2400);
    const launched = await m.launcher.launchAgent({ runtimeCache: cache, port, goal, evidenceDir: m.dir,
      display: displays[m.slot]!, authority: auth,
      dragonArena: team ? m.slot : "solo", stillOwned: () => !m.signal.aborted }, m.signal);
    m.client = launched.child;
  }
  await waitFor(() => members.every(m => m.joined), team ? 150_000 : 90_000, "agent join");
  if (team) {
    record();
    await delay(1200);
  }
  await waitFor(() => crystals === 10, 20_000, "all ten End crystals", query);
  initialCrystals = crystals;
  const terrain = setup.filter(command => command.includes(" run fill "));
  for (const cmd of terrain) command(cmd);
  await waitFor(() => terrainReady === terrain.length, 5000, "arrival terrain");
  if (mode === "practice") {
    if (dragonHp !== undefined) throw new Error("Dragon already present before practice setup");
    for (const cmd of practiceCommands) command(cmd);
    await waitFor(() => crystals === 0, 5000, "practice setup", query);
  }
  for (const m of members) for (const cmd of m.kit.slice(0, -1)) command(cmd);
  await waitFor(() => members.every(m => m.equipped === m.kit.filter(cmd => cmd.startsWith("item replace ")).length),
    10_000, "equipment confirmation");
  for (const m of members) command(m.kit.at(-1)!);
  if (trial) {
    command(trialRespawn(ARENA_PLAYER));
    await waitFor(() => respawnSet, 5000, "End spawn point");
  }
  await waitFor(() => dragonHp !== undefined, 40_000, "natural dragon spawn", query);
  startHp = dragonHp;
  if (startHp !== 200 || crystals !== (mode === "practice" ? 0 : 10))
    throw new Error("Could not verify an undamaged dragon and expected crystal count");
  const allInEnd = async () => (await Promise.all(members.map(m => progress(m.dir))))
    .every(state => state?.dimension === "minecraft:the_end");
  for (let i = 0; i < 100 && !await allInEnd(); i++) await delay(100);
  if (!await allInEnd()) throw new Error("Not all agents reached the End");
  await Promise.all(members.map(m => writeFile(path.join(m.dir, "arena-ready"), "")));
  start = Date.now();
  for (const m of members) m.heartbeat = start;
  console.log("Arena ready", { mode, port, names, dragonHp, crystals, seconds });
  while (true) {
    abort.signal.throwIfAborted();
    if (members.some(m => ended(m.client)) || ended(server) || ended(video)) throw new Error("Arena process exited");
    for (const m of members) {
      if (m.dead) continue;
      const state = await progress(m.dir);
      if (state && state.tick > m.tick) {
        m.tick = state.tick;
        m.heartbeat = Date.now();
        m.deaths = state.deaths;
        if (trial && (state.gearLost || state.alive && m.deaths && state.dimension !== "minecraft:the_end"))
          gearLost = true;
        if (trial ? gearLost : !state.alive || m.deaths) {
          m.dead = true;
          m.controller.abort();
          console.log(m.name, "died", Math.round((Date.now() - start) / 1000));
        }
      }
      if (Date.now() - m.heartbeat > 12_000) throw new Error(m.name + " heartbeat lost");
    }
    deaths = members.reduce((n, m) => n + m.deaths, 0);
    if (await Bun.file(file("stop")).exists()) {
      reason = "operator stop";
      break;
    }
    const outcome = fightEnd(kill || dragonHp === 0 || finishAt > 0, members.every(m => m.dead),
      Date.now() - start, seconds);
    if (outcome === "defeat") { reason = gearLost ? "lost equipment" : team ? "team defeated" : "agent died"; break; }
    if (outcome === "timeout") { reason = "time elapsed"; break; }
    if (outcome === "dragon") {
      // Only after the boss dies, let the death animation and kill credit settle.
      if (!finishAt) finishAt = Date.now() + 12_000;
      if (Date.now() >= finishAt) { reason = "dragon death observed"; break; }
    }
    const space = await statfs(run);
    if (space.bavail * space.bsize < 256 * 1024 ** 2) throw new Error("Low disk space");
    query();
    await delay(1000);
  }
} catch (error) {
  reason = error instanceof Error ? error.message : "Fight failed";
} finally {
  const elapsed = start ? Math.round((Date.now() - start) / 1000) : 0;
  abort.abort();
  await Promise.allSettled(members.map(m => m.strategist.stop()));
  await Promise.allSettled(members.map(m => writeFile(path.join(m.dir, "runner-stop-" + path.basename(m.dir)), "")));
  if (members.some(m => m.client && !ended(m.client))) await delay(1000);
  await Promise.all(members.map(m => stopProcessGroup(m.client)));
  await stopProcessGroup(video, "q", 4500);
  await screens?.close();
  await stopProcessGroup(server, "stop\n", 45_000);
  await log.close();
  await encoder.close();
  const players = await Promise.all(members.map(async m => {
    const stats = await readFile(file(`server/world/stats/${offlineUuid(m.name)}.json`), "utf8")
      .then(text => JSON.parse(text)).catch(() => null);
    return { name: m.name, joined: m.joined, deaths: m.deaths, equipped: m.equipped,
      credited: verifiedKill(stats), outcome: m.strategist.outcome() };
  }));
  const credited = players.some(p => p.credited);
  const passed = (trial ? trialWon(firstClearMs, killMs, gearLost, credited) : credited && (team || !deaths)) && saved && server?.exitCode === 0 && video?.exitCode === 0
    && players.every(p => p.outcome.plansApplied > 0 && p.outcome.drain === "closed");
  if (passed) reason = "agent credited with dragon kill in saved server statistics";
  else if (trial && credited && (firstClearMs === undefined || killMs !== undefined && firstClearMs >= killMs))
    reason = "dragon killed before all crystals were confirmed destroyed";
  else if (trial && credited && killMs !== undefined && killMs > 2700000)
    reason = "time elapsed";
  const result = { mode, seed, firstClearMs, killMs, gearLost, enchanted: values.enchanted, passed, credited, reason, elapsed, deaths, initialCrystals,
    crystals, startHp, minHp, dragonHp, saved, ...(team ? { players } : { outcome: players[0]!.outcome }) };
  await save("result.json", result);
  console.log(JSON.stringify(result));
  process.exit(passed ? 0 : 1);
}
