#!/usr/bin/env bun
import { spawn, type ChildProcess } from "node:child_process";
import { constants, lstatSync, readFileSync } from "node:fs";
import { access, appendFile, lstat, mkdir, mkdtemp, open, readdir, readFile, realpath, rename, rm, stat, statfs, writeFile } from "node:fs/promises";
import { createServer } from "node:net";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { canSelectGoal, isCustomObjective, REASONING_LEVELS, SURVIVAL_AGENT_GOALS as GOALS,
  type SurvivalAgentGoal as Goal } from "../shared/goals.ts";
import { JAVA, MinecraftClient, privateJson, VIEW_CHUNKS } from "../minecraft/client.ts";
import { nativeLaunchFailure } from "../minecraft/launch-fault.ts";
import { osMonotonicNs } from "./paths.ts";
import { macRecorderProblem } from "./recorder-tools.ts";
import { macCapture, macRecordingFps } from "./mac-capture.ts";
import { macOS, toolPath } from "./platform.ts";
import { openEntry } from "./directory.ts";
import { assertLaunchMemory, watchMemory } from "./memory-pressure.ts";
import { AttemptClock } from "./attempt-clock.ts";
import { ModelActorCompatibilityError } from "../minecraft/mod-artifact.ts";
import { composePlayerStrategy } from "../player/strategy.ts";
import { PlayerTransport } from "../player/transport.ts";
import { explicitLimits } from "../player/strategy-policy.ts";
import type { PlayerStrategyOptions as StrategistOptions } from "../player/strategy.ts";
import { DiagnosticTrial, diagnosticOrderFor, type DiagnosticOrder } from "../diagnostics/orders.ts";
import { offlineUuid, poolDiagnosticServerProperties, poolDiagnosticWorld, provisionPoolDiagnostic } from "../diagnostics/pool.ts";
import { closedParentDeath, LIFE_RECEIPTS, LifeLedger, lifeReceiptReader,
  RESPAWN_MARKER, RESPAWN_TIMEOUT_MS } from "./lives.ts";
import { currentKernelBootMs, openOrphanAutosave, ordinaryRunBasename as RUN_BASENAME,
  orphanAutosaveProvenance, readCrashAutosave } from "./crash-autosave.ts";
import { admitRun, diskBytes } from "./storage.ts";
import { finalPauseEvidence, PAUSE_DIAGNOSTICS } from "./pause-evidence.ts";
import { readStrategy, reasoningStartupFailure, type StrategyOptions } from "./strategy-options.ts";
import { readSavedPlayerStats, resourcePickupDeltas, savedDeathDelta, verifySurvival } from "./verify.ts";
import { openOperatorStop, serverSaveEvidence } from "./operator-stop.ts";
import { closedReconnect, closedWorldMemory, collectWorldMemory, MODEL_STOP, type WorldMemory } from "./world-memory.ts";

const ROOT = path.resolve(import.meta.dir, "../..");
const RUNTIME = path.join(ROOT, "local/runtime");
const AGENT_LOCAL = path.join(ROOT, "local/survival-agent");
const RUNS = path.join(AGENT_LOCAL, "runs");
const LIVE = path.join(AGENT_LOCAL, "live.json");
const PARALLEL_LIVE = path.join(AGENT_LOCAL, "parallel-live.json");
const DIAGNOSTIC_RUNS = path.join(AGENT_LOCAL, "diagnostic-runs");
const DIAGNOSTIC_LIVE = path.join(AGENT_LOCAL, "diagnostic-live.json");
const HISTORIC_RUNS = path.join(ROOT, "local/survival-pilot/runs");
const SERVER_JAR = path.join(RUNTIME, "minecraft/server-1.21.4.jar");
const AGENT_JAR = path.join(ROOT, "mod/build/libs/survival-agent-1.0.jar");
const SCREEN = { width: 1280, height: 720 } as const;
const SIZE = `${SCREEN.width}x${SCREEN.height}`;
const STARTUP_MS = 300_000;
const HEARTBEAT_MS = 20_000;
const RUNNER_STOP_GRACE_MS = 1_500;
const STALL_MS = 180_000;
const GOAL_STALL_MS = 300_000;
const SERVER_SHUTDOWN_LIMITS = {
  stopAcknowledgementMs: 30_000,
  savePhaseMs: 110_000,
  finalExitMs: 30_000,
  gracefulTotalMs: 180_000,
  termMs: 10_000,
} as const;
type Exit = { code: number | null; signal: NodeJS.Signals | null };
type Owned = { child: ChildProcess; closed: Promise<Exit>; exit?: Exit };
type Progress = {
  failure?: string;
  visit?: number;
  stall_phase?: string;
  stall_detail?: string;
  dimension?: string;
  end_visited?: boolean;
  credits_seen?: boolean;
  custom_complete?: boolean;
  rock_broken?: number;
  armor_points?: number;
  frame_blocks?: number;
  ignited?: boolean;
  cast_frame_blocks?: number;
  tick: number;
  goal: string;
  status: string;
  won: boolean;
  wall_ms?: number;
  deaths?: number;
  respawns?: number;
  life?: number;
  life_phase?: "playing" | "death_screen" | "respawn_requested";
  macro_fallback_ticks?: number;
} & ({
  alive: true;
  inventory: Record<string, number>;
  x: number;
  y: number;
  z: number;
  health: number;
} | {
  alive: false;
  inventory?: Record<string, number>;
  x?: number;
  y?: number;
  z?: number;
  health?: number;
});
type PlayingProgress = Extract<Progress, { alive: true }>;
const STATUSES = ["won", "died", "respawn_timeout", "startup_limit", "heartbeat_lost",
  "stalled", "goal_stalled", "interrupted",
  "server_exit", "client_exit", "recorder_exit", "unverified", "failed"] as const;
type Status = (typeof STATUSES)[number];

class Stop extends Error {
  constructor(readonly status: Status, message: string) { super(message); }
}

type ModelFailure = "memory" | Parameters<NonNullable<StrategistOptions["onFailure"]>>[1];

// The actor atomically replaces progress.json and keeps a terminal win intact.
// Capture the publication present at failure, before any asynchronous shutdown.
function progressPublication(dir: string) {
  try {
    const file = lstatSync(path.join(dir, "progress.json"), { bigint: true });
    if (file.isFile() && file.nlink === 1n && file.uid === BigInt(process.getuid!()))
      return `${file.dev}:${file.ino}:${file.ctimeNs}:${file.size}`;
  } catch { /* No publication to recover. */ }
}

/** Abort immediately and let the existing owner drain the client and server.
 * The private status marker contains only categories, never provider text. */
export function modelStopChannel(dir: string, signal: AbortSignal,
    abort: (status: "interrupted" | "failed", reason: string) => void) {
  let kind: ModelFailure | undefined;
  let notice: Promise<void> | undefined;
  let atLoss: { publication: string; atMs: number } | undefined;
  const marker = (stage: "saving" | "saved" | "failed") =>
    ({ v: 1, kind, stage, serverSaved: stage === "saved", reconnectable: false, hasContext: false });
  return {
    get active() { return kind !== undefined; },
    onFailure(reason: string, failure: ModelFailure) {
      if (signal.aborted || kind) return;
      kind = failure;
      if (kind === "network" || kind === "memory") {
        const publication = progressPublication(dir);
        if (publication) atLoss = { publication, atMs: Date.now() };
      }
      notice = privateJson(path.join(dir, MODEL_STOP), marker("saving")).catch(() => {});
      abort(kind === "network" || kind === "memory" ? "interrupted" : "failed", reason);
    },
    // Called with the validated terminal file after the exact client has
    // exited and the lifecycle ledger has consumed its final receipts.
    priorVictory(goal: Goal, progress: Progress | null, ledger: LifeLedger) {
      if (!atLoss || !progress?.alive || progress.health <= 0 || progress.failure !== undefined ||
          !ledger.currentPlaying(progress) || goalSignal(goal, progress) !== "won" ||
          progressPublication(dir) !== atLoss.publication) return;
      return { progress, atMs: atLoss.atMs };
    },
    async result(serverSaved: boolean) {
      await notice;
      if (kind) return marker(serverSaved ? "saved" : "failed");
    },
  };
}

const usage = `GameHarness Survival

Usage: bun run play:agent [--parallel-world] [--remember-world] [--wiki] [--diagnostic-reveal-ores] --strategy model --model PROVIDER/MODEL [--reasoning LEVEL] [--task TEXT] GOAL [(--continue-from | --reconnect-from | --recover-crash-autosave | --recover-orphan-autosave) RUN_BASENAME]
       bun run play:agent GOAL --replay-incident RUN_BASENAME --diagnostic-order KIND:TARGET:COUNT
       bun run diagnose:pool

GOAL: ${GOALS.join(" | ")}
Ordinary play requires an explicit model and sends it gameplay observations. Only a fresh, unaided campaign can verify beat_game.
Use --task "Find a dungeon" custom for a one-line objective (up to 500 characters). Model reports are unverified.
--reasoning LEVEL: auto (default) | ${REASONING_LEVELS.join(" | ")}. Explicit levels require model support.
--continue-from copies an eligible closed Survival world or saved portal checkpoint.
--reconnect-from retries a saved network interruption with the original goal, model, account and options.
It restores the same world and available strategy context even without --remember-world.
--wiki enables background lookups of predefined public Minecraft Wiki topics. No coordinates or raw prompts are sent to the wiki.
--remember-world saves private observations for later reuse. With --continue-from it also shares matching
parent locations with the selected model, even if the account changed. Omit for a continuation without history.
--recover-crash-autosave explicitly copies an ordinary autosave after a host reboot.
--recover-orphan-autosave requires SURVIVAL_AGENT_ORPHAN_SCOPE and confirmed source closure.
--replay-incident tries one explicit order in a diagnostic copy, e.g. --diagnostic-order cast_portal:shore:1.
--diagnostic-reveal-ores exposes loaded ore coordinates and cannot establish campaign proof or be continued.
--parallel-world uses the second lane for ordinary fresh or clean continuation runs.
The player can finish active work and react to danger while waiting for the model.
Build with bun run build:agent first; requires Java 21, FFmpeg, EULA consent and an official Launcher session.
Stop with bun run stop:agent RUN_BASENAME. Only a verified goal exits 0.`;

type Diagnostic = "pool" | "incident-replay";

const parallelWorldUsage = "--parallel-world is only available for ordinary fresh or clean continuation runs.";

function readParallelWorld(rawArgs: string[]) {
  let parallelWorld = false;
  let revealOres = false;
  let rememberWorld = false;
  let wiki = false;
  let order: string | undefined;
  const args: string[] = [];
  for (let i = 0; i < rawArgs.length; i++) {
    const arg = rawArgs[i]!;
    if (arg === "--parallel-world") {
      if (parallelWorld) throw new Error("Repeated --parallel-world.");
      parallelWorld = true;
    } else if (arg === "--wiki") {
      if (wiki) throw new Error("Repeated --wiki.");
      wiki = true;
    } else if (arg === "--remember-world") {
      if (rememberWorld) throw new Error("Repeated --remember-world.");
      rememberWorld = true;
    } else if (arg === "--diagnostic-reveal-ores") {
      if (revealOres) throw new Error("Repeated --diagnostic-reveal-ores.");
      revealOres = true;
    } else if (arg === "--diagnostic-order") {
      if (order !== undefined || !rawArgs[i + 1]) throw new Error("Invalid or repeated --diagnostic-order.");
      order = rawArgs[++i];
    } else {
      args.push(arg);
      // Leave strategy option values intact, even when they look like lane flags.
      if ((arg === "--task" || arg === "--model" || arg === "--reasoning") && i + 1 < rawArgs.length)
        args.push(rawArgs[++i]!);
    }
  }
  if (parallelWorld && args[0]?.startsWith("--diagnostic-")) throw new Error(parallelWorldUsage);
  return { args, parallelWorld, revealOres, rememberWorld, wiki, order };
}

function parseArgs(args: string[]) {
  const [rawGoal, flag, parentRun] = args;
  const pool = rawGoal === "--diagnostic-pool";
  const goal = pool ? "nether_portal" : GOALS.find((item) => item === rawGoal);
  if (!goal || (pool && args.length > 1) || (!pool && args.length !== 1 && (args.length !== 3 ||
      (flag !== "--continue-from" && flag !== "--reconnect-from" && flag !== "--recover-crash-autosave" &&
        flag !== "--recover-orphan-autosave" && flag !== "--replay-incident") ||
      !parentRun || !RUN_BASENAME.test(parentRun)))) {
    throw new Error(usage);
  }
  const diagnostic: Diagnostic | undefined = pool ? "pool" : flag === "--replay-incident" ? "incident-replay" : undefined;
  const recoveryMode = flag === "--recover-crash-autosave" ? "previous-boot" as const :
    flag === "--recover-orphan-autosave" ? "same-boot" as const : undefined;
  return { goal, parentRun, diagnostic, recoveryMode, reconnect: flag === "--reconnect-from" };
}

async function isolatedDisplay() {
  const display = process.env.DISPLAY;
  const authority = process.env.XAUTHORITY;
  const number = display?.match(/^:(\d+)$/)?.[1];
  const xServer = Bun.which("Xvfb");
  const rejected = () => new Error("Run this command under xvfb-run; refusing to use a desktop display.");
  if (!display || !number || !Number.isSafeInteger(Number(number)) || Number(number) < 90 || !authority || !xServer)
    throw rejected();
  try {
    const lockPath = `/tmp/.X${number}-lock`;
    const lock = (await readFile(lockPath, "utf8")).trim();
    if (!/^[1-9]\d*$/.test(lock)) throw rejected();
    const proc = `/proc/${lock}`;
    const [running, expected, cmdline, authFile, initialProc] = await Promise.all([
      realpath(`${proc}/exe`), realpath(xServer), readFile(`${proc}/cmdline`, "utf8"), realpath(authority),
      readFile(`${proc}/stat`, "utf8"),
    ]);
    const args = cmdline.split("\0");
    const authIndex = args.indexOf("-auth");
    const screen = args.indexOf("-screen");
    const offline = args.some((arg, index) => arg === "-nolisten" && args[index + 1] === "tcp");
    if (running !== expected || args[1] !== display || authIndex < 0 || screen < 0 ||
        args[screen + 1] !== "0" || args[screen + 2] !== `${SIZE}x24` || args.includes("-ac") ||
        args.some((arg, index) => arg === "-listen" && args[index + 1] === "tcp") ||
        !offline || await realpath(args[authIndex + 1]!) !== authFile) throw rejected();
    const procFields = (text: string) => text.slice(text.lastIndexOf(")") + 2).split(" ");
    const parent = process.ppid;
    const born = procFields(initialProc)[19];
    const authStat = await lstat(authFile, { bigint: true });
    const uid = BigInt(process.getuid!());
    const stillOwned = () => {
      try {
        const fields = procFields(readFileSync(`${proc}/stat`, "utf8"));
        const check = lstatSync(authFile, { bigint: true });
        return !!born && fields[0] !== "Z" && fields[0] !== "X" && fields[19] === born &&
          process.ppid === parent && Number(fields[1]) === parent &&
          readFileSync(lockPath, "utf8").trim() === lock && check.isFile() &&
          check.uid === uid && (check.mode & 0o077n) === 0n && check.size > 0n &&
          check.dev === authStat.dev && check.ino === authStat.ino && check.ctimeNs === authStat.ctimeNs;
      } catch { return false; }
    };
    if (!stillOwned()) throw rejected();
    return { display, authority: authFile, stillOwned };
  } catch {
    throw rejected();
  }
}

async function verifyInputs(actorJar: string) {
  const ffmpeg = Bun.which("ffmpeg");
  if (!ffmpeg) throw new Error("ffmpeg is required for the run recording.");
  if (macOS) {
    const problem = await macRecorderProblem(ffmpeg);
    if (problem) throw new Error(problem);
  }
  const hasConsent = async (directory: string) => {
    const consent = await readFile(path.join(directory, "provisioning-consent.json"), "utf8")
      .then((content) => JSON.parse(content)).catch(() => null);
    return consent?.eulaAccepted === true && consent.minecraftVersion === "1.21.4" &&
      consent.eulaUrl === "https://www.minecraft.net/en-us/eula";
  };
  if (!(await hasConsent(RUNTIME)) &&
      !(process.env.GAMEHARNESS_DATA_DIR && await hasConsent(process.env.GAMEHARNESS_DATA_DIR))) {
    throw new Error("Existing explicit Minecraft 1.21.4 EULA consent is required.");
  }
  await access(SERVER_JAR, constants.R_OK);
  await access(actorJar, constants.R_OK).catch(() => {
    throw new ModelActorCompatibilityError();
  });
  const java21 = "/usr/lib/jvm/java-21-openjdk-amd64/bin/java";
  const java = process.env.JAVA_HOME ? JAVA :
    await access(java21, constants.X_OK).then(() => java21, () => JAVA);
  return { java, ffmpeg };
}

// Let the kernel choose a temporary loopback port, then let only our new server
// claim it. A conflicting bind fails startup; clients wait for this server's log.
async function loopbackPort(): Promise<number> {
  const socket = createServer();
  return new Promise((resolve, reject) => {
    socket.once("error", reject);
    socket.listen({ host: "127.0.0.1", port: 0 }, () => {
      const address = socket.address();
      socket.close((error) => {
        if (error) reject(error);
        else if (address && typeof address !== "string") resolve(address.port);
        else reject(new Error("Could not allocate a loopback port."));
      });
    });
  });
}

function own(child: ChildProcess, closed?: Promise<Exit>): Owned {
  const owned: Owned = {
    child,
    closed: closed ?? new Promise((resolve) => {
      child.once("close", (code, signal) => resolve({ code, signal }));
    }),
  };
  child.on("error", () => {});
  child.stdin?.on("error", () => {});
  void owned.closed.then((exit) => { owned.exit = exit; });
  return owned;
}

function signalGroup(owned: Owned, signal: NodeJS.Signals) {
  const pid = owned.child.pid;
  if (pid !== undefined && !owned.exit) {
    try { process.kill(-pid, signal); }
    catch (error) {
      if ((error as NodeJS.ErrnoException).code !== "ESRCH") throw error;
    }
  }
}

async function waitClosed(owned: Owned, ms: number) {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([
      owned.closed.then(() => true),
      new Promise<false>((resolve) => { timer = setTimeout(() => resolve(false), ms); }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}

async function drain(owned: Owned | undefined, command?: string, graceMs = 3_000) {
  if (!owned || owned.exit) return;
  if (command) owned.child.stdin?.write(command);
  else signalGroup(owned, "SIGTERM");
  if (await waitClosed(owned, graceMs)) return;
  if (command) {
    signalGroup(owned, "SIGTERM");
    if (await waitClosed(owned, 2_000)) return;
  }
  signalGroup(owned, "SIGKILL");
  await owned.closed;
}

function vanillaSavePhase(line: string) {
  const message = line.replace(/^.*\[Server thread\/INFO\]: /, "").trimEnd();
  if (message === "Stopping server") return "stop_acknowledged";
  if (message === "Saving players") return "saving_players";
  if (message === "Saving worlds") return "saving_worlds";
  if (message === "ThreadedAnvilChunkStorage: All dimensions are saved") return "dimensions_saved";
  const dimension = /^Saving chunks for level '[^']+'\/minecraft:(overworld|the_nether|the_end)$/.exec(message)?.[1];
  if (dimension) return `saving_${dimension}`;
  const storage = /^ThreadedAnvilChunkStorage \((world|DIM-1|DIM1)\): All chunks are saved$/.exec(message)?.[1];
  if (storage) return `saved_${storage}`;
}

async function drainVanillaServer(owned: Owned | undefined) {
  if (!owned || owned.exit) return null;
  const start = performance.now();
  const elapsedMs = () => Math.round(performance.now() - start);
  const hardDeadline = start + SERVER_SHUTDOWN_LIMITS.gracefulTotalMs;
  const phases: { phase: string; elapsedMs: number }[] = [];
  const seen = new Set<string>();
  const stdout = owned.child.stdout;
  const graceful = await new Promise<boolean>((resolve) => {
    let pending = "";
    let timer: ReturnType<typeof setTimeout> | undefined;
    let finished = false;
    const finish = (closed: boolean) => {
      if (finished) return;
      finished = true;
      clearTimeout(timer);
      stdout?.off("data", onOutput);
      resolve(closed);
    };
    const arm = (ms: number) => {
      clearTimeout(timer);
      timer = setTimeout(() => finish(false), Math.max(0, Math.min(ms, hardDeadline - performance.now())));
    };
    const onOutput = (chunk: Buffer) => {
      const lines = (pending + chunk.toString("utf8")).split("\n");
      pending = (lines.pop() ?? "").slice(-2048);
      for (const line of lines) {
        const phase = vanillaSavePhase(line);
        if (!phase || seen.has("dimensions_saved") || seen.has(phase)) continue;
        seen.add(phase);
        phases.push({ phase, elapsedMs: elapsedMs() });
        // Chunk writes can be silent for seconds. Only a new vanilla save phase
        // earns more time, and no phase can extend the absolute shutdown cap.
        arm(phase === "dimensions_saved" ? SERVER_SHUTDOWN_LIMITS.finalExitMs : SERVER_SHUTDOWN_LIMITS.savePhaseMs);
      }
    };
    stdout?.on("data", onOutput);
    void owned.closed.then(() => finish(true));
    arm(SERVER_SHUTDOWN_LIMITS.stopAcknowledgementMs);
    owned.child.stdin?.write("stop\n");
  });
  let escalation: "SIGTERM" | "SIGKILL" | null = null;
  if (!graceful && !owned.exit) {
    escalation = "SIGTERM";
    signalGroup(owned, escalation);
    if (!await waitClosed(owned, SERVER_SHUTDOWN_LIMITS.termMs)) {
      escalation = "SIGKILL";
      signalGroup(owned, escalation);
      await owned.closed;
    }
  }
  return { shutdownMs: elapsedMs(), escalation, phases, dimensionsSaved: seen.has("dimensions_saved") };
}

export async function savedWorld(parentRun: string, goal: Goal, signal: AbortSignal,
    roots: readonly string[] = [RUNS, HISTORIC_RUNS]) {
  if (!RUN_BASENAME.test(parentRun)) throw new Error("Invalid Survival run identifier.");
  if (goal !== "nether_portal" && parentRun.includes("-nether_portal-") && roots[0]) {
    const checkpoints = path.join(path.dirname(roots[0]), "checkpoints");
    if (await existsDirectoryEntry(path.join(checkpoints, parentRun))) {
      return closedWorld(parentRun, signal, [checkpoints], "checkpoint");
    }
  }
  return closedWorld(parentRun, signal, roots, goal);
}

async function existsDirectoryEntry(file: string) {
  try { await lstat(file); return true; }
  catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return false;
    throw error;
  }
}

async function closedWorld(parentRun: string, signal: AbortSignal, roots: readonly string[],
    goal: Goal | "checkpoint" | "archive") {
  const portalSave = goal === "archive" || goal === "checkpoint";
  const invalid = () => new Error(`Cannot continue from ${parentRun}: expected a unique closed, recorded Survival attempt with a clean save and an eligible goal.`);
  try {
    let runsRoot: string | undefined;
    for (const candidate of roots) {
      signal.throwIfAborted();
      const found = await lstat(path.join(candidate, parentRun)).catch((error: NodeJS.ErrnoException) => {
        if (error.code !== "ENOENT") throw error;
      });
      if (!found) continue;
      if (runsRoot) throw invalid();
      runsRoot = candidate;
    }
    if (!runsRoot || await realpath(runsRoot) !== path.resolve(runsRoot)) throw invalid();
    const historic = runsRoot === HISTORIC_RUNS;
    const root = path.join(runsRoot, parentRun);
    const server = path.join(root, "server");
    const world = path.join(server, "world");
    const uid = process.getuid?.();
    const [privateRoot, runs] = await Promise.all([lstat(path.dirname(runsRoot)), lstat(runsRoot)]);
    if (!privateRoot.isDirectory() || privateRoot.uid !== uid || !runs.isDirectory() || runs.uid !== uid)
      throw invalid();
    const device = runs.dev;
    let rootInode = 0;
    for (const dir of [root, server, world, path.join(world, "region")]) {
      signal.throwIfAborted();
      const entry = await lstat(dir);
      if (!entry.isDirectory() || entry.dev !== device || entry.uid !== uid ||
          (dir === root && (entry.mode & 0o077))) throw invalid();
      if (dir === root) rootInode = entry.ino;
    }
    const regular = async (file: string) => {
      signal.throwIfAborted();
      const entry = await lstat(file);
      if (!entry.isFile() || entry.nlink !== 1 || entry.dev !== device || entry.uid !== uid || !entry.size) throw invalid();
      return entry;
    };
    const readRecord = async (name: string) => {
      const file = path.join(root, name);
      const entry = await regular(file);
      // Long runs include pause evidence in the final outcome.
      if (entry.size > (name === "outcome.json" ? 16 * 1024 * 1024 : 64_000)) throw invalid();
      return JSON.parse(await readFile(file, { encoding: "utf8", flag: constants.O_RDONLY | constants.O_NOFOLLOW, signal }));
    };
    const declaration = await readRecord("declaration.json");
    const outcome = await readRecord("outcome.json");
    if (declaration.claimScope === "ore-assisted-diagnostic" || declaration.campaignProof === false ||
        declaration.assistance || outcome.assistance || outcome.campaignProof === false)
      throw invalid();
    // Historical declarations keep their original field name; new runs never write it.
    const jarSha256 = historic ? declaration?.pilotJarSha256 : declaration?.agentJarSha256;
    const time = (value: unknown) => typeof value === "string" && Number.isFinite(Date.parse(value));
    const worldProof = declaration?.world;
    // Older fresh attempts recorded the world only in the declaration.
    const fresh = worldProof?.fresh === true && worldProof.seed === "random" &&
      (!outcome?.world || outcome.world.fresh === true);
    const continued = worldProof?.fresh === false && typeof worldProof.parentRun === "string" &&
      RUN_BASENAME.test(worldProof.parentRun) && outcome?.world?.fresh === false &&
      outcome.world.parentRun === worldProof.parentRun;
    const declaredRecovery = worldProof?.crashAutosave;
    const recordedRecovery = outcome?.world?.crashAutosave;
    let orphanProof: string | undefined;
    if (declaredRecovery?.kind === "same-boot-orphan-autosave" || recordedRecovery?.kind === "same-boot-orphan-autosave") {
      const declared = orphanAutosaveProvenance.parse(declaredRecovery);
      orphanProof = JSON.stringify(declared);
      if (!continued || historic || declaration.executionSlot !== "primary" || outcome.executionSlot !== "primary" ||
          declared.sourceRun !== worldProof.parentRun || declared.sourceRun.slice(0, 24) >= parentRun.slice(0, 24) ||
          Date.parse(declared.sourceLastActivityAt) > Date.parse(declaration.startedAt) ||
          Date.parse(declared.sourceSaveLastWriteAt) > Date.parse(declared.sourceLastActivityAt) ||
          JSON.stringify(orphanAutosaveProvenance.parse(recordedRecovery)) !== orphanProof) throw invalid();
    }
    const won = outcome?.status === "won";
    if (declaration?.schemaVersion !== 1 || !GOALS.includes(declaration.goal) || declaration.goal !== parentRun.slice(25, -7) ||
        (portalSave ? declaration.goal !== "nether_portal" :
          !canSelectGoal(declaration.goal, won, goal) ||
          // Backward steps require the separately validated portal checkpoint, never the ordinary parent.
          declaration.goal === "nether_portal" && GOALS.indexOf(goal) < GOALS.indexOf("nether_portal")) ||
        ((declaration.goal === "custom" || declaration.goal === "beat_game") && declaration.strategy?.strategy !== "model") ||
        (declaration.goal === "custom" && (!isCustomObjective(declaration.strategy.task) ||
          outcome?.progress?.won === true || outcome?.verification?.verified === true || outcome?.benchmark?.confirmed === true)) ||
        (declaration.goal === "beat_game" && won && !fresh) ||
        declaration.minecraftVersion !== "1.21.4" ||
        typeof jarSha256 !== "string" || !/^[a-f0-9]{64}$/.test(jarSha256) ||
        declaration.connection?.host !== "127.0.0.1" ||
        declaration.connection?.auth !== "host-verified-official-launcher" || declaration.recording?.file !== "screen.mp4" ||
        worldProof?.type !== "vanilla" || worldProof.mode !== "survival" || worldProof.difficulty !== "normal" ||
        !(fresh || continued) ||
        outcome?.schemaVersion !== 1 || outcome.goal !== declaration.goal || !time(declaration.startedAt) ||
        outcome.startedAt !== declaration.startedAt || !time(outcome.finishedAt) ||
        !STATUSES.includes(outcome.status) || (won && outcome.verification?.verified !== true) ||
        (outcome.operatorStop !== undefined && outcome.operatorStop?.serverSaved !== true) ||
        (outcome.modelStop !== undefined && outcome.modelStop?.serverSaved !== true) ||
        outcome.exits?.server?.code !== 0 || outcome.exits.server.signal !== null) throw invalid();
    if (portalSave) {
      const progress = outcome.progress;
      const entered = outcome.status === "won" && progress?.won === true &&
        progress.dimension === "minecraft:the_nether";
      const lit = outcome.status === "interrupted" && outcome.operatorStop?.serverSaved === true;
      if ((!entered && !lit) || progress?.alive !== true || progress.goal !== "nether_portal" ||
          progress.frame_blocks !== 10 || progress.ignited !== true ||
          !["fresh-attempt", "continuation-chain"].includes(declaration.claimScope) ||
          outcome.claimScope !== declaration.claimScope) throw invalid();
    }
    // An attempt that joined must have the vanilla player save directories.
    if (outcome.progress !== null) {
      for (const child of ["playerdata", "stats"]) {
        const entry = await lstat(path.join(world, child));
        if (!entry.isDirectory() || entry.dev !== device || entry.uid !== uid) throw invalid();
      }
    }
    const history = path.join(root, "history.jsonl");
    let memory: ReturnType<typeof closedWorldMemory>;
    let reconnect: ReturnType<typeof closedReconnect>;
    const { size } = await regular(history);
    const file = await open(history, constants.O_RDONLY | constants.O_NOFOLLOW);
    try {
      if (orphanProof) {
        const head = Buffer.alloc(Math.min(size, 4_096));
        const { bytesRead } = await file.read(head, 0, head.length, 0);
        const text = head.toString("utf8", 0, bytesRead);
        const rows = text.split("\n", 3);
        if (rows.length !== 3) throw invalid();
        const declared = JSON.parse(rows[0]!);
        const copied = JSON.parse(rows[1]!);
        if (declared?.event !== "declared" || copied?.event !== "world_copied" || copied.parentRun !== worldProof.parentRun ||
            !time(declared.at) || !time(copied.at) || Date.parse(copied.at) < Date.parse(declared.at) ||
            JSON.stringify(orphanAutosaveProvenance.parse(copied.crashAutosave)) !== orphanProof) throw invalid();
      }
      const tail = Buffer.alloc(Math.min(size, 4_096));
      const { bytesRead } = await file.read(tail, 0, tail.length, size - tail.length);
      const text = tail.toString("utf8", 0, bytesRead);
      if (bytesRead !== tail.length || !text.endsWith("\n")) throw invalid();
      const closed = JSON.parse(text.slice(text.lastIndexOf("\n", text.length - 2) + 1, -1));
      if (closed?.event !== "closed" || closed.status !== outcome.status || !time(closed.at)) throw invalid();
      const optedIn = !historic && declaration.rememberWorld === true && declaration.strategy?.strategy === "model" &&
        declaration.executionSlot === outcome.executionSlot && declaration.claimScope === outcome.claimScope &&
        !declaredRecovery && !recordedRecovery && closed.worldMemory;
      const network = !historic && !portalSave && !declaredRecovery && !recordedRecovery &&
        declaration.claimScope === outcome.claimScope && closed.reconnect;
      if (portalSave || optedIn || network) {
        const lines = text.trimEnd().split("\n");
        let drain;
        try { drain = JSON.parse(lines[lines.length - 2] ?? "null"); } catch {}
        const saved = drain?.event === "server_drained" && drain.dimensionsSaved === true && drain.escalation === null;
        if (portalSave && !saved) throw invalid();
        if (optedIn && saved) memory = closedWorldMemory(parentRun, outcome, closed.worldMemory);
        if (network && saved) reconnect = closedReconnect(parentRun, declaration, outcome, closed.reconnect);
      }
    } finally { await file.close(); }
    if (goal !== "checkpoint") await regular(path.join(root, "screen.mp4"));
    await regular(path.join(world, "level.dat"));
    await regular(path.join(world, "session.lock"));
    if (portalSave) {
      const advancements = await lstat(path.join(world, "advancements"));
      if (!advancements.isDirectory() || advancements.dev !== device || advancements.uid !== uid) throw invalid();
      const stats = await readSavedPlayerStats(path.join(world, "stats"));
      if (!stats || (outcome.status === "won" && !stats.netherCriterion)) throw invalid();
      await regular(path.join(world, "playerdata", stats.file.replace(/\.json$/, ".dat")));
      if (outcome.status === "won") {
        for (const name of ["DIM-1", "DIM-1/region"]) {
          const entry = await lstat(path.join(world, name));
          if (!entry.isDirectory() || entry.dev !== device || entry.uid !== uid) throw invalid();
        }
        const regions = path.join(world, "DIM-1/region");
        const chunk = (await readdir(regions)).find(name => /^r\.-?\d+\.-?\d+\.mca$/.test(name));
        if (!chunk) throw invalid();
        await regular(path.join(regions, chunk));
      }
      if (goal === "checkpoint") {
        const receipt = await readRecord("checkpoint.json");
        if (receipt.version !== 1 || receipt.run !== parentRun || receipt.startedAt !== declaration.startedAt ||
            receipt.finishedAt !== outcome.finishedAt || receipt.player !== stats.file ||
            receipt.entered !== (outcome.status === "won")) throw invalid();
      }
    }
    const hadDeath = outcome.status === "died" || (outcome.lifecycle?.deaths ?? 0) > 0;
    return { root, rootInode, device, world, historic, checkpoint: goal === "checkpoint", memory, reconnect,
      progress: hadDeath ? null : outcome.progress as Progress | null,
      parentDeath: closedParentDeath(parentRun, outcome) };
  } catch {
    signal.throwIfAborted();
    throw invalid();
  }
}

type SavedWorld = Awaited<ReturnType<typeof savedWorld>>;
type ReadAgentArtifact = (name: string, maxBytes: number, privateMode?: boolean) => Promise<string | undefined | null>;

// undefined means absent; null means present but unsuitable. Only absence permits legacy recovery.
async function readAgentArtifact(parent: number, device: number, name: string, maxBytes: number, signal: AbortSignal,
    privateMode = false): Promise<string | undefined | null> {
  signal.throwIfAborted();
  try {
    const file = await openEntry(parent, name);
    try {
      const entry = await file.stat();
      if (!entry.isFile() || entry.nlink !== 1 || entry.dev !== device || entry.uid !== process.getuid?.() ||
          entry.size < 1 || entry.size > maxBytes ||
          (privateMode ? (entry.mode & 0o7777) !== 0o600 : Boolean(entry.mode & 0o022))) return null;
      const buffer = Buffer.alloc(entry.size + 1);
      let read = 0;
      while (read < buffer.length) {
        signal.throwIfAborted();
        const { bytesRead } = await file.read(buffer, read, buffer.length - read, read);
        if (!bytesRead) break;
        read += bytesRead;
      }
      return read === entry.size ? buffer.toString("utf8", 0, read) : null;
    } finally {
      await file.close();
    }
  } catch (error) {
    signal.throwIfAborted();
    return (error as NodeJS.ErrnoException).code === "ENOENT" ? undefined : null;
  }
}

async function pinSavedRun(source: Pick<SavedWorld, "root" | "rootInode" | "device">, signal: AbortSignal) {
  const parent = await open(source.root, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_DIRECTORY)
    .catch(() => null);
  if (!parent) return;
  let keep = false;
  try {
    const entry = await parent.stat();
    if (!entry.isDirectory() || entry.ino !== source.rootInode || entry.dev !== source.device ||
        entry.uid !== process.getuid?.() || (entry.mode & 0o077)) return;
    const read: ReadAgentArtifact = (name, limit, privateMode) =>
      readAgentArtifact(parent.fd, source.device, name, limit, signal, privateMode);
    keep = true;
    return { read, fd: parent.fd, close: () => parent.close() };
  } finally {
    if (!keep) await parent.close();
  }
}

/** Reconnect never redirects to a portal checkpoint or a different goal.
 * History lists can defer the full save digest until the user chooses retry. */
export async function reconnectSource(run: string, roots: readonly string[], verifySave = true) {
  const goal = GOALS.find(value => value === run.slice(25, -7));
  if (!goal || !RUN_BASENAME.test(run)) return null;
  const signal = AbortSignal.timeout(STARTUP_MS);
  try {
    const source = await closedWorld(run, signal, roots, goal);
    if (!source.reconnect) return null;
    const pinned = await pinSavedRun(source, signal);
    if (!pinned) return null;
    try {
      return await source.reconnect.available(pinned.read, verifySave ? pinned.fd : undefined, signal)
        ? source.reconnect.request : null;
    } finally { await pinned.close(); }
  } catch { return null; }
}

async function checkWorldTree(world: string, device: number, signal: AbortSignal) {
  const uid = process.getuid?.();
  async function check(file: string) {
    signal.throwIfAborted();
    const entry = await lstat(file);
    if (entry.dev !== device || entry.uid !== uid ||
        !(entry.isDirectory() || file !== world && entry.isFile() && entry.nlink === 1)) {
      throw new Stop("failed", "Saved world must contain only owned directories and regular files with no hard links.");
    }
    if (entry.isDirectory()) {
      for (const child of await readdir(file)) await check(path.join(file, child));
    }
  }
  await check(world);
}

async function copyWorldTree(source: string, destination: string, signal: AbortSignal, env: NodeJS.ProcessEnv,
    inheritedFd?: number) {
  signal.throwIfAborted();
  // Reflink when supported, otherwise copy. Never follow links or share writable inodes.
  // Darwin cannot traverse /dev/fd/3. Enter the inherited directory before
  // exec so the source remains bound to the exact validated run inode.
  const pinned = macOS && inheritedFd !== undefined;
  const copier = own(spawn(pinned ? "/usr/bin/python3" : macOS ? "gcp" : "cp", [
    ...(pinned ? ["-I", "-S", "-c", "import os,sys; os.fchdir(3); os.execvp('gcp', ['gcp', *sys.argv[1:]])"] : []),
    "--recursive", "--no-dereference", "--reflink=auto", "--preserve=mode,timestamps", "--", pinned ? "server/world" : source, destination,
  ], { env: macOS ? { ...env, PATH: toolPath } : env, signal, stdio: inheritedFd === undefined ? "ignore" : ["ignore", "ignore", "ignore", inheritedFd] }));
  const exit = await copier.closed;
  signal.throwIfAborted();
  if (exit.code !== 0) throw new Stop("failed", "Could not copy the saved Survival world.");
}

/** Publish only after the vanilla save and the final close receipt. Unlike a run,
 * the checkpoint contains no client, recording, credentials or model transcripts. */
export async function preservePortalWorld(run: string, runs = RUNS): Promise<string> {
  if (!RUN_BASENAME.test(run) || !run.includes("-nether_portal-")) throw new Error("Invalid portal run identifier.");
  const signal = AbortSignal.timeout(STARTUP_MS);
  const checkpoints = path.join(path.dirname(runs), "checkpoints");
  const destination = path.join(checkpoints, run);
  if (await existsDirectoryEntry(destination)) {
    await closedWorld(run, signal, [checkpoints], "checkpoint");
    return destination;
  }
  const source = await closedWorld(run, signal, [runs], "archive");
  await mkdir(checkpoints, { recursive: true, mode: 0o700 });
  const root = await lstat(checkpoints);
  if (!root.isDirectory() || root.uid !== process.getuid?.() || (root.mode & 0o077) ||
      await realpath(checkpoints) !== path.resolve(checkpoints)) throw new Error("Expected private checkpoint storage.");
  await checkWorldTree(source.world, source.device, signal);
  const bytes = await diskBytes(source.world, signal);
  const space = await statfs(checkpoints, { bigint: true });
  if (space.bavail * space.bsize < BigInt(bytes) + 1024n ** 3n) throw new Error("Insufficient checkpoint space.");
  const pinned = await pinSavedRun(source, signal);
  if (!pinned) throw new Error("Portal save changed before checkpointing.");
  let staging: string | undefined;
  try {
    staging = await mkdtemp(path.join(checkpoints, ".saving-"));
    await mkdir(path.join(staging, "server"), { mode: 0o700 });
    const copy = path.join(staging, "server/world");
    await copyWorldTree("/proc/self/fd/3/server/world", copy, signal, { PATH: "/usr/bin:/bin" }, pinned.fd);
    await checkWorldTree(copy, root.dev, signal);
    const stats = await readSavedPlayerStats(path.join(copy, "stats"));
    if (!stats) throw new Error("Missing checkpoint player.");
    for (const name of ["declaration.json", "history.jsonl", "outcome.json"]) {
      const data = await pinned.read(name, 16 * 1024 * 1024);
      if (!data) throw new Error(`Missing checkpoint evidence: ${name}`);
      await writeFile(path.join(staging, name), data, { mode: 0o600, flag: "wx" });
      if (name === "outcome.json") {
        const { startedAt, finishedAt, status } = JSON.parse(data);
        await privateJson(path.join(staging, "checkpoint.json"), {
          version: 1, run, startedAt, finishedAt, player: stats.file, entered: status === "won",
        });
      }
    }
    // The optional companion can fail independently of the checkpoint.
    await source.memory?.preserve(pinned.read, staging, pinned.fd, signal).catch(() => {});
    await rename(staging, destination);
    staging = undefined;
    return destination;
  } finally {
    await pinned.close();
    if (staging) await rm(staging, { recursive: true, force: true });
  }
}

async function readProgress(file: string): Promise<Progress | null> {
  let text: string;
  try { text = await readFile(file, "utf8"); }
  catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return null;
    throw error;
  }
  const value = JSON.parse(text) as Progress;
  if (!Number.isSafeInteger(value?.tick) || typeof value.status !== "string" || typeof value.goal !== "string" ||
      typeof value.won !== "boolean" || typeof value.alive !== "boolean" || (!value.alive && value.won) ||
      (value.goal === "custom" && value.won) ||
      (value.visit !== undefined && (!Number.isSafeInteger(value.visit) || value.visit <= 0)) ||
      (value.custom_complete !== undefined && typeof value.custom_complete !== "boolean") ||
      (value.end_visited !== undefined && typeof value.end_visited !== "boolean") ||
      (value.credits_seen !== undefined && typeof value.credits_seen !== "boolean") ||
      (value.macro_fallback_ticks !== undefined &&
        (!Number.isSafeInteger(value.macro_fallback_ticks) || value.macro_fallback_ticks < 0)) ||
      ![value.x, value.y, value.z, value.health].every(v => !value.alive && v === undefined || Number.isFinite(v)) ||
      (value.alive || value.inventory !== undefined) &&
        (!value.inventory || typeof value.inventory !== "object" || Array.isArray(value.inventory) ||
        !Object.values(value.inventory).every((count) => Number.isSafeInteger(count) && count >= 0))) {
    throw new Error("The agent wrote an invalid progress snapshot.");
  }
  return value;
}

function materialChange(current: PlayingProgress, prior: PlayingProgress) {
  if (Math.hypot(current.x - prior.x, current.y - prior.y, current.z - prior.z) >= 1 ||
      current.health !== prior.health || current.life !== prior.life) return true;
  const items = Object.entries(current.inventory);
  return items.length !== Object.keys(prior.inventory).length ||
    items.some(([item, count]) => count !== prior.inventory[item]);
}

function retainsGoal(goal: Goal, progress: PlayingProgress) {
  if (goal === "custom") return false;
  if (goal === "beat_game") return progress.won && progress.end_visited === true &&
    progress.credits_seen === true && progress.dimension === "minecraft:the_end";
  return goal === "nether_portal" ? progress.dimension === "minecraft:the_nether" :
    (progress.inventory[`minecraft:${goal}`] ?? 0) > 0;
}

/** A provisional stop signal, never proof. Only the closed vanilla save can verify a win. */
export function goalSignal(goal: Goal, progress: PlayingProgress) {
  if (goal !== progress.goal) return null;
  if (goal === "custom") return !progress.won && progress.custom_complete === true ? "unverified" : null;
  return progress.won && retainsGoal(goal, progress) ? "won" : null;
}

type NativeRecording = {
  firstFrameNs: bigint | undefined;
  claimNs: bigint | undefined;
  frames: number | null;
};

function recordingCoverage({ firstFrameNs, claimNs, frames }: NativeRecording) {
  const offset = firstFrameNs !== undefined && claimNs !== undefined ? claimNs - firstFrameNs : null;
  // Raw video has one packet per slot. Allow one frame of rounding at
  // shutdown, but never accept missing timing or a missing final count.
  const coversClaim = offset !== null && offset >= 0n && frames !== null && Number.isSafeInteger(frames) && frames > 0 &&
    offset * BigInt(macRecordingFps) <= (BigInt(frames) + 1n) * 1_000_000_000n;
  return { frames, fps: macRecordingFps, claimOffsetNs: offset?.toString() ?? null, coversClaim };
}

/** A failed final storage scan must still block a win, but cannot erase saved-world evidence. */
export async function finalRunEvidence(dir: string, video: string, recorderCode: number | null | undefined,
    verify: (() => ReturnType<typeof verifySurvival>) | null, measure = diskBytes, recording?: NativeRecording) {
  const verification = verify ? await verify() : null;
  const coverage = recording && recordingCoverage(recording);
  const recordingBytes = await stat(video).then(entry => entry.isFile() ? entry.size : null, () => null);
  let measuredBytes: number | null = null;
  let storageFailure: string | null = null;
  try { measuredBytes = await measure(dir); }
  catch (error) {
    storageFailure = error instanceof Error ? error.message : "Could not measure final run storage.";
  }
  const rejection = storageFailure !== null ? new Stop("failed", storageFailure) :
    !verification?.verified ? new Stop("unverified", verification?.reason ?? "Missing verified goal evidence.") :
    !recordingBytes || recorderCode !== 0 ? new Stop("recorder_exit", "The verified goal has no completed screen recording.") :
    coverage && !coverage.coversClaim ? new Stop("recorder_exit", "The recording does not cover the verified goal.") :
    null;
  return { verification, recordingBytes, measuredBytes, storageFailure, rejection, coverage };
}

export function goalMilestones(goal: Goal, progress: PlayingProgress, highWater: Map<string, number>) {
  const changes: Record<string, number> = {};
  if (goal === "custom") return changes;
  const tier = GOALS.indexOf(goal);
  const count = (item: string) => progress.inventory[`minecraft:${item}`] ?? 0;
  const capped = (key: string, amount: number, target: number) => {
    const milestone = Math.min(amount, target);
    if (milestone > (highWater.get(key) ?? 0)) {
      highWater.set(key, milestone);
      changes[key] = milestone;
    }
  };
  let logs = 0;
  let planks = 0;
  for (const [item, qty] of Object.entries(progress.inventory)) {
    if (/_(?:log|wood|stem|hyphae)$/.test(item)) logs += qty;
    else if (item.endsWith("_planks")) planks += qty;
  }
  capped("logs", logs, 8);
  capped("planks", planks, 16);
  capped("sticks", count("stick"), 8);
  capped("table", count("crafting_table"), 1);
  capped("woodenPickaxe", count("wooden_pickaxe"), 1);
  if (tier >= 1) {
    capped("buildingStone", count("cobblestone") + count("cobbled_deepslate") + count("blackstone"), tier === 1 ? 3 : 16);
    capped("stonePickaxe", count("stone_pickaxe"), 1);
  }
  if (tier >= 2) {
    capped("furnace", count("furnace"), 1);
    capped("coal", count("coal") + count("charcoal"), 8);
    capped("torches", count("torch"), 16);
    capped("rawIron", count("raw_iron"), 3);
    capped("ironIngots", count("iron_ingot"), 3);
    capped("ironPickaxe", count("iron_pickaxe"), 1);
    capped("armor", progress.armor_points ?? 0, 20);
    capped("shield", count("shield"), 1);
    if (tier >= 3) capped("diamond", count("diamond"), tier === 3 ? 1 : 3);
    if (goal === "diamond_pickaxe") {
      capped("diamondPickaxe", count("diamond_pickaxe"), 1);
    }
    if (progress.y <= 20 && progress.rock_broken && progress.status.startsWith("branch mining ")) {
      // A horizontal prospecting tunnel can legitimately run longer than the stall
      // window. Count rock actually broken, not requested digs or repeated rotations.
      capped("prospectingBlocks", 16 * Math.floor(progress.rock_broken / 16), Number.MAX_SAFE_INTEGER);
    }
    if (goal === "nether_portal" || goal === "beat_game") {
      capped("diamondPickaxe", count("diamond_pickaxe"), 1);
      capped("obsidian", count("obsidian"), 10);
      capped("bucket", count("bucket") + count("water_bucket"), 1);
      capped("waterBucket", count("water_bucket"), 1);
      capped("igniter", count("flint_and_steel"), 1);
      capped("portalFrame", progress.frame_blocks ?? 0, 10);
      capped("castFrame", progress.cast_frame_blocks ?? 0, 10);
    }
    if (goal === "beat_game") {
      if (progress.dimension === "minecraft:the_nether") capped("netherEntered", 1, 1);
      if (progress.end_visited) capped("endVisited", 1, 1);
      if (progress.credits_seen) capped("creditsSeen", 1, 1);
    }
    const depthBand = -Math.floor(Math.max(-64, progress.y) / 8);
    const best = highWater.get("minedDepthBand");
    if (best === undefined) highWater.set("minedDepthBand", depthBand);
    else if (depthBand > best && (progress.status === "descending a mined staircase" ||
      progress.status.startsWith("digging staircase to y=") || progress.status.startsWith("descending to y=") ||
      progress.status.startsWith("branch mining "))) {
      highWater.set("minedDepthBand", depthBand);
      changes.minedDepthY = -depthBand * 8;
    }
  }
  return changes;
}

export function serverProperties(port: number, provisioned = false) {
  return [
        "server-ip=127.0.0.1", `server-port=${port}`, "online-mode=false",
        "enforce-secure-profile=false", "gamemode=survival", "difficulty=normal",
        "hardcore=false", "level-name=world", `view-distance=${VIEW_CHUNKS}`, "simulation-distance=6", "spawn-protection=0",
        "max-players=1", "log-ips=false", "enable-rcon=false", "enable-query=false",
        ...(provisioned ? poolDiagnosticServerProperties : []), "",
  ].join("\n");
}

async function run(goal: Goal, parentRun: string | undefined, diagnostic: Diagnostic | undefined,
    strategyOptions?: StrategyOptions,
    { recoveryMode, orphanScope, parallelWorld = false, revealOres = false, rememberWorld = false, wiki = false, reconnect = false, diagnosticOrder }: {
      diagnosticOrder?: DiagnosticOrder;
      rememberWorld?: boolean;
      wiki?: boolean;
      reconnect?: boolean;
      recoveryMode?: "previous-boot" | "same-boot"; orphanScope?: string; parallelWorld?: boolean; revealOres?: boolean;
    } = {}) {
  if (diagnostic ? !diagnosticOrder || strategyOptions : diagnosticOrder || !strategyOptions)
    throw new Error("Choose an explicit model for ordinary play or one isolated diagnostic order.");
  assertLaunchMemory();
  const x11 = macOS ? null : await isolatedDisplay();
  if (diagnostic || revealOres) throw new Error("Old prepared actor orders and ore reveal are retired. Use a model-led Survival world.");
  const actorJar = AGENT_JAR;
  const localOptions = strategyOptions;
  const { java, ffmpeg } = await verifyInputs(actorJar);
  const executionSlot = diagnostic ? undefined : parallelWorld ? "parallel" : "primary";
  const runs = diagnostic ? DIAGNOSTIC_RUNS : RUNS;
  const liveFile = diagnostic ? DIAGNOSTIC_LIVE : parallelWorld ? PARALLEL_LIVE : LIVE;
  const provisioned = diagnostic === "pool";
  const artifactCampaign = process.env.SURVIVAL_AGENT_ARTIFACT_CAMPAIGN;
  if (artifactCampaign !== undefined && artifactCampaign !== "recovery-development")
    throw new Error("Unknown Survival artifact campaign.");
  if (artifactCampaign && diagnostic)
    throw new Error("The recovery-development artifact campaign is only available for ordinary Survival runs.");
  const claimScope = revealOres ? "ore-assisted-diagnostic" : diagnostic === "incident-replay" ? "incident-replay" :
    provisioned ? "prepared-diagnostic" : parentRun ? "continuation-chain" : "fresh-attempt";
  const oreAssistance = revealOres
    ? { kind: "diagnostic-loaded-ore-coordinates" as const, ores: ["coal", "iron", "diamond"] as const, campaignProof: false as const }
    : undefined;
  const controller = new AbortController();
  const signal = controller.signal;
  const abort = (status: Status, message: string) => controller.abort(new Stop(status, message));
  const ownerPipe = macOS && process.env.GAMEHARNESS_DESKTOP_OWNER_PIPE === "1" ? process.stdin : null;
  const ownerLost = () => abort("interrupted", "The desktop backend exited.");
  ownerPipe?.once("end", ownerLost).once("error", ownerLost).once("close", ownerLost).resume();
  let receivedSignal: NodeJS.Signals | undefined;
  function interrupt(name: NodeJS.Signals) {
    receivedSignal ??= name;
    abort("interrupted", `Received ${name}.`);
  }
  const interrupts = (["SIGINT", "SIGTERM", "SIGHUP"] as const).map(
    (name) => ({ name, listener: () => interrupt(name) }),
  );
  for (const { name, listener } of interrupts) process.on(name, listener);
  let release: (() => void) | undefined;
  let orphanFence: Awaited<ReturnType<typeof openOrphanAutosave>> | undefined;
  let capture: Awaited<ReturnType<typeof macCapture>> | undefined;
  let canRelease = true;
  try {
    const display = x11 ?? (capture = await macCapture());
    const bootMs = recoveryMode === "previous-boot" ? await currentKernelBootMs() : undefined;
    const readRecovery = bootMs !== undefined && parentRun ? () => readCrashAutosave({
      runs: RUNS, historicRuns: HISTORIC_RUNS, live: LIVE, run: parentRun, goal, bootMs, signal,
    }) : undefined;
    const initialRecovery = await readRecovery?.();
    const orphan = orphanFence = recoveryMode === "same-boot" && parentRun ? await openOrphanAutosave({
      runs: RUNS, historicRuns: HISTORIC_RUNS, live: LIVE, run: parentRun, goal, scope: orphanScope, signal,
    }) : undefined;
    const initialSource = orphan ?? initialRecovery;
    if (initialSource?.normalParentRun)
      await savedWorld(initialSource.normalParentRun, initialSource.goal, signal);
    // "diagnostic" is the existing second physical lock and reservation column;
    // its holder's run class, claim, and live descriptor remain independent.
    release = await admitRun(0, diagnostic || parallelWorld ? "diagnostic" : "survival", orphan ? {
      ...orphan.reservation, sourceRun: orphan.provenance.sourceRun, signal,
      assertSource: () => { orphan.assertSource(); orphan.assertLatestPrimary(); },
      assertQuiescent: proofSignal => orphan.assertQuiescent(proofSignal),
    } : initialRecovery?.reservation, artifactCampaign ? { campaign: artifactCampaign } : undefined);
    signal.throwIfAborted();
    await mkdir(runs, { recursive: true, mode: 0o700 });
    // The disk scan can take seconds on a large library. Recheck before any JVM or model work.
    assertLaunchMemory();
    // Reconfirm the source once this run owns the lane, before opening writers.
    const crash = await readRecovery?.();
    if (crash && initialRecovery && crash.rootInode !== initialRecovery.rootInode)
      throw new Error("Crash autosave source changed during exclusive admission.");
    const recovery = orphan ?? crash;
    const source = recovery ? {
      ...recovery, historic: false, checkpoint: false, progress: null, parentDeath: null, memory: undefined, reconnect: undefined,
    } : !parentRun ? null : reconnect ? await closedWorld(parentRun, signal, [RUNS], goal) :
      await savedWorld(parentRun, goal, signal);
    let reconnectScope: StrategistOptions["reconnectScope"];
    if (reconnect) {
      if (!executionSlot || !localOptions || !source?.reconnect ||
          source.reconnect.request.goal !== goal || !source.reconnect.matches(executionSlot, localOptions, rememberWorld, wiki))
        throw new Error("Reconnect requires the original interrupted run, slot, goal, task, model and history choice.");
      const pinned = await pinSavedRun(source, signal);
      try {
        reconnectScope = pinned && await source.reconnect.scope(pinned.read).catch(() => undefined);
        if (!reconnectScope) throw new Error("Reconnect requires the original private retry record.");
      } finally { await pinned?.close(); }
    }
    const dir = await mkdtemp(path.join(runs, `${new Date().toISOString().replaceAll(":", "-")}-${goal}-`));
    const runDevice = (await lstat(dir)).dev;
    console.log(dir);
    const startedAt = new Date().toISOString();
    const clock = new AttemptClock();
    const runStartedNs = clock.startedNs;
    const record = (event: string, fields: Record<string, unknown> = {}) => appendFile(
      path.join(dir, "history.jsonl"),
      `${JSON.stringify({ at: new Date().toISOString(), ...clock.stamp(), event, ...fields })}\n`,
      { mode: 0o600 },
    );
    const trial = diagnosticOrder && new DiagnosticTrial(dir, diagnosticOrder);
    const progressFile = path.join(dir, "progress.json");
    const ledger = new LifeLedger(!provisioned);
    const readLifeReceipts = lifeReceiptReader(path.join(dir, LIFE_RECEIPTS));
    const deathPolicy = {
      mode: provisioned ? "strict-no-death" : "vanilla-respawn",
      legacyJar: "strict-no-death",
      receipts: LIFE_RECEIPTS,
      ...(provisioned ? {} : {
        pendingTimeoutMs: RESPAWN_TIMEOUT_MS,
      }),
      ...(source && !recovery ? { inheritedInitialScreen: "closed parent, matching saved player and first native DeathScreen required" } : {}),
    };
    const video = path.join(dir, "screen.mp4");
    const live = { run: path.basename(dir), display: display.display, authority: display.authority };
    const benchmark = diagnostic ? undefined : { goal, verifier: goal === "custom" ? "model-report" : "vanilla-survival", claimScope,
      ...(goal === "beat_game" && claimScope !== "fresh-attempt" ? { practice: true } : {}),
      ...(oreAssistance ? { campaignProof: false, assistance: oreAssistance.kind } : {}) };
    const memory = localOptions && !revealOres && !recovery ? collectWorldMemory() : undefined;
    let restored: Pick<WorldMemory, "initial" | "reconnect"> | undefined;
    const modelChannel = modelStopChannel(dir, signal, abort);
    const link = localOptions ? new PlayerTransport(dir, signal, process.env.GAMEHARNESS_DATA_DIR ?? RUNTIME,
      explicitLimits(localOptions.task ?? ""), reason => modelChannel.onFailure(reason, "evidence")) : undefined;
    const expeditionAdvisor = localOptions && link && composePlayerStrategy({
      link, systemOne:()=>link.stats(),
      model: localOptions.model,
      ...(capture ? { elapsedMs: () => clock.stamp().elapsedMs } : {}),
      wiki, worldMemory: memory?.bridge,
      reconnect, reconnectScope,
      onFailure: modelChannel.onFailure,
      dir, goal, startedAt, objective: localOptions.task ?? "", authDirectory: process.env.GAMEHARNESS_DATA_DIR ?? RUNTIME,
      signal,
      assertDisplay: () => {
        if (!display.stillOwned()) throw new Error("The run no longer owns its private Minecraft display.");
      },
    });
    const world = diagnostic === "pool" ? poolDiagnosticWorld : {
      type: diagnostic === "incident-replay" ? "vanilla-incident-replay" : "vanilla",
      mode: "survival", difficulty: "normal",
      ...(parentRun ? { fresh: false, parentRun, ...(recovery ? { crashAutosave: recovery.provenance } : {}) } :
        { fresh: true, seed: "random" }),
    };
    let mayUpdateLive = false;
    let stage = "declaration";
    let server: Owned | undefined;
    let client: Owned | undefined;
    let recorder: Owned | undefined;
    let recordingStartedNs: bigint | undefined;
    let claimNs: bigint | undefined;
    let clientClosedNs: bigint | undefined;
    let runnerStopRequestedNs: bigint | undefined;
    let diagnostics: Set<string> | undefined;
    let lastProgress: Progress | null = null;
    let claimProgress: PlayingProgress | null = null;
    let goalClaim: { life: number; tick: number; wall_ms: number | null; deaths: number } | null = null;
    let endPlayerFile: string | undefined;
    let verifiedPlayerFile: string | undefined;
    let firstEndTick: number | null = null;
    let creditsAtMs = 0;
    const statsDirectory = path.join(dir, "server/world/stats");
    let beforeStats: Awaited<ReturnType<typeof readSavedPlayerStats>> = null;
    let measuredBytes: number | null = null;
    let meter: Promise<void> | undefined;
    let stopChannel: Awaited<ReturnType<typeof openOperatorStop>> | undefined;
    let stopWatch: Promise<void> | undefined;
    let operatorStop: Stop | undefined;
    let result = new Stop("failed", "Run ended without a recorded outcome.");
    const startupDeadline = AbortSignal.timeout(STARTUP_MS);
    const startup = AbortSignal.any([signal, startupDeadline]);
    const env = { PATH: "/usr/bin:/bin", HOME: dir, LANG: "C.UTF-8" };
    const worldDir = path.join(dir, "server");
    const destination = path.join(worldDir, "world");
    const startMeter = () => (async () => {
      while (!signal.aborted) {
        measuredBytes = await diskBytes(dir, signal);
        await delay(5_000, undefined, { signal });
      }
    })().catch(() => {});
    const launcher = new MinecraftClient(ROOT, { dataDir: path.join(dir, "client"), java });
    const observeLife = async (progress: Progress | null, now: number, closed = false) => {
      let hasMore = await readLifeReceipts(sample => ledger.receipt(sample, now), closed);
      if (closed) {
        while (hasMore) hasMore = await readLifeReceipts(sample => ledger.receipt(sample, now), true);
      }
      if (progress) {
        if (progress.goal !== goal) throw new Error("The agent reported a different goal.");
        ledger.snapshot(progress, now);
      }
      return hasMore;
    };
    canRelease = false;
    try {
      watchMemory(signal, (trigger, sample) => {
        if (signal.aborted) return;
        const reason = trigger === "unavailable" ? "System memory monitoring failed." : "Low system memory.";
        modelChannel.onFailure(reason, "memory");
        console.warn(reason + " Stopping Minecraft and requesting a clean save.");
        void record("memory_stop", { trigger, sample }).catch(() => {});
      });
      startup.throwIfAborted();
      const agentJarSha256 = await launcher.stageAgentArtifact(actorJar);
      const port = await loopbackPort();
      await privateJson(path.join(dir, "declaration.json"), {
        schemaVersion: 1, startedAt, goal, minecraftVersion: "1.21.4", agentJarSha256,
        ...(rememberWorld ? { rememberWorld: true } : {}),
        ...(reconnect ? { reconnectFrom: parentRun } : {}),
        world, claimScope, deathPolicy,
        ...(diagnosticOrder ? { diagnosticOrder, campaignProof: false } : {}),
        ...(oreAssistance ? { assistance: oreAssistance, campaignProof: false } : {}),
        ...(executionSlot ? { executionSlot } : {}),
        playerArchitecture:"continuous-v1",
        pauseDiagnostics: PAUSE_DIAGNOSTICS,
        ...(benchmark ? { benchmark, strategy: expeditionAdvisor?.declaration } : {}),
        inactivity: { unchangedMs: STALL_MS, ...(goal === "custom" ? {} : { noGoalMilestoneMs: GOAL_STALL_MS }),
          action: trial ? "end_diagnostic" : "record_only" },
        connection: { host: "127.0.0.1", port, auth: "host-verified-official-launcher" },
        limits: {
          startupMs: STARTUP_MS, heartbeatMs: HEARTBEAT_MS,
          ...(trial ? { stallMs: STALL_MS, goalStallMs: GOAL_STALL_MS } : {}),
          ...(artifactCampaign ? { artifactCampaign } : {}),
          serverShutdown: SERVER_SHUTDOWN_LIMITS,
        },
        recording: { file: "screen.mp4", size: SIZE, fps: 30, codec: "h264", cursor: !macOS, audio: false,
          ...(capture ? { backend: "mac-frame-pipe", startUptimeNs: runStartedNs.toString() } : {}) },
      });
      if (orphan) {
        // Do not publish a live run, start an advisor, or start Minecraft until
        // the fenced copy is complete. Nothing except the vanilla world is copied.
        stage = "world_copy";
        await record("declared");
        await mkdir(worldDir, { mode: 0o700 });
        meter = startMeter();
        const worldDevice = (await lstat(worldDir)).dev;
        await checkWorldTree(`/proc/self/fd/${orphan.worldFd}/.`, orphan.device, startup);
        await orphan.assertQuiescent(startup);
        orphan.assertSource();
        await copyWorldTree("/proc/self/fd/3/.", destination, startup, env, orphan.worldFd);
        await checkWorldTree(destination, worldDevice, startup);
        beforeStats = await readSavedPlayerStats(statsDirectory);
        if (beforeStats?.file !== `${offlineUuid(orphan.profileName)}.json`)
          throw new Stop("failed", "The orphan autosave copy did not retain the original vanilla player baseline.");
        measuredBytes = await diskBytes(dir, startup);
        await orphan.assertQuiescent(startup);
        orphan.assertSource();
        startup.throwIfAborted();
        await record("world_copied", { parentRun, crashAutosave: orphan.provenance });
        await orphan.close();
        orphanFence = undefined;
        startup.throwIfAborted();
        stage = "server_startup";
      }
      mayUpdateLive = !orphan;
      if (executionSlot) stopChannel = await openOperatorStop(dir, {
        slot: executionSlot, display: live.display, authority: live.authority,
      });
      mayUpdateLive = true;
      await privateJson(liveFile, { ...live, active: true, ...(stopChannel ? { operatorStop: stopChannel.scope } : {}) });
      if (stopChannel) {
        const channel = stopChannel;
        stopWatch = (async () => {
          while (!signal.aborted) {
            if (await channel.requested() && !signal.aborted) {
              clock.acceptOperatorStop();
              operatorStop = new Stop("interrupted", "Stopped by operator.");
              controller.abort(operatorStop);
              return;
            }
            await delay(250, undefined, { signal }).catch(() => {});
          }
        })();
      }
      console.log(diagnostic
        ? "Diagnostic live view: http://127.0.0.1:4382/ (start with `bun run watch:agent --diagnostic` if needed)"
        : parallelWorld
          ? "Parallel live view: http://127.0.0.1:4383/ (start with `bun run watch:agent --parallel-world` if needed)"
          : "Live view: http://127.0.0.1:4379/ (start with `bun run watch:agent` if needed)");
      if (!orphan) await record("declared");
      if (!provisioned) await writeFile(path.join(dir, RESPAWN_MARKER), "", { mode: 0o600, flag: "wx" });
      meter ??= startMeter();
      if (trial) await mkdir(path.join(dir, "strategist"), { mode: 0o700 });
      if (expeditionAdvisor) {
        stage = "expedition_startup";
        startup.throwIfAborted();
        await expeditionAdvisor.prepare();
        startup.throwIfAborted();
        await record("expedition_authenticated");
      }
      stage = source && !orphan ? "world_copy" : "server_startup";
      if (!orphan) await mkdir(worldDir, { mode: 0o700 });
      const worldDevice = (await lstat(worldDir)).dev;
      if (source && !orphan) {
        await checkWorldTree(source.world, source.device, startup);
        const pinned = await pinSavedRun(source, startup);
        try {
          const copyFd = pinned?.fd;
          if ((recovery || source.checkpoint || reconnect) && copyFd === undefined)
            throw new Stop("failed", "Could not pin the original saved world.");
          startup.throwIfAborted();
          await copyWorldTree(copyFd === undefined ? source.world : "/proc/self/fd/3/server/world",
            destination, startup, env, copyFd);
          await checkWorldTree(destination, worldDevice, startup);
          if (reconnect && pinned) {
            restored = await source.reconnect?.restore(pinned.read, destination, startup, expeditionAdvisor?.accountScope())
              .catch(() => undefined);
            startup.throwIfAborted();
            if (!restored) throw new Stop("failed", "Reconnect requires the original account, unchanged save and intact retry record.");
            if (rememberWorld && executionSlot && source.memory) {
              const initial = await source.memory.restore(pinned.read, destination, executionSlot, startup).catch(() => undefined);
              if (initial) restored.initial = initial;
            }
          } else if (rememberWorld && pinned && executionSlot) {
            restored = { initial: await source.memory?.restore(pinned.read, destination, executionSlot, startup)
              .catch(() => undefined) };
          }
        } finally { await pinned?.close(); }
        beforeStats = await readSavedPlayerStats(statsDirectory);
        startup.throwIfAborted();
        measuredBytes = await diskBytes(dir, startup);
        await record("world_copied", { parentRun, ...(recovery ? { crashAutosave: recovery.provenance } : {}) });
        stage = "server_startup";
      }
      const serverTmp = path.join(worldDir, "tmp");
      await mkdir(serverTmp, { mode: 0o700 });
      await writeFile(path.join(worldDir, "eula.txt"), "eula=true\n");
      await writeFile(path.join(worldDir, "server.properties"), serverProperties(port, provisioned));
      const serverErr = await open(path.join(dir, "server.stderr.log"), "wx", 0o600);
      try {
        startup.throwIfAborted();
        server = own(spawn(java, [
          "-Xms512M", "-Xmx2048M", "-XX:-CreateCoredumpOnCrash",
          `-Duser.home=${worldDir}`, `-Djava.io.tmpdir=${serverTmp}`, "-jar", SERVER_JAR, "nogui",
        ], {
          cwd: worldDir, env: { ...env, HOME: worldDir, TMPDIR: serverTmp },
          detached: true, stdio: ["pipe", "pipe", serverErr.fd],
        }));
        let pending = "";
        let ready = false;
        server.child.stdout!.on("data", (chunk: Buffer) => {
          const text = pending + chunk.toString("utf8");
          ready ||= /Done \([^)]+\)! For help, type "help"/.test(text);
          pending = text.slice(-150);
        });
        await record("server_started");
        while (!ready) {
          if (server.exit) throw new Stop("server_exit", "Vanilla server exited before it was ready.");
          await delay(200, undefined, { signal: startup });
        }
      } finally {
        await serverErr.close();
      }
      await record("server_ready");

      stage = "recorder_startup";
      const ffmpegErr = await open(path.join(dir, "ffmpeg.log"), "wx", 0o600);
      try {
        startup.throwIfAborted();
        if (!display.stillOwned()) throw new Stop("failed", "The run no longer owns its private recording display.");
        if (capture) {
          recorder = own(capture.startRecorder(ffmpeg, video, dir, env, ffmpegErr.fd));
        } else {
          recordingStartedNs = osMonotonicNs();
          recorder = own(spawn(ffmpeg, [
            "-hide_banner", "-loglevel", "warning", "-nostats",
            "-f", "x11grab", "-draw_mouse", "1", "-framerate", "30", "-video_size", SIZE,
            "-i", `${display.display}+0,0`, "-an",
            "-c:v", "libx264", "-threads", "4", "-preset", "veryfast", "-crf", "23",
            "-maxrate", "3500k", "-bufsize", "3500k", "-pix_fmt", "yuv420p", "-g", "60",
            "-movflags", "+frag_keyframe+empty_moov+default_base_moof",
            video,
          ], {
            cwd: dir, env: { ...env, DISPLAY: display.display, XAUTHORITY: display.authority },
            detached: true, stdio: ["pipe", "ignore", ffmpegErr.fd],
          }));
        }
      } finally {
        await ffmpegErr.close();
      }
      await record("recorder_started");

      stage = "client_startup";
      // Abort in-flight authentication and downloads if any dependency exits before the client joins.
      const runningServer = server;
      void runningServer.closed.then(() => abort("server_exit", "Vanilla server exited unexpectedly."));
      void recorder.closed.then(async () => {
        if (signal.aborted) return;
        abort("recorder_exit", "The screen recorder exited unexpectedly.");
      });
      const parentDeath = source?.parentDeath;
      const launched = await launcher.launchAgent({
        runtimeCache: RUNTIME, port, goal, evidenceDir: dir, ...display,
        diagnosticOrder: trial?.command,
        onSetup: (phase) => { stage = phase; },
        beforeConnect: provisioned ? async (profileName) => {
          stage = "diagnostic_provisioning";
          await provisionPoolDiagnostic(runningServer.child, worldDir, profileName, startup);
          await record("diagnostic_sealed");
          stage = "client_startup";
        } : async (profileName) => {
          if (memory && /^[A-Za-z0-9_]{1,16}$/.test(profileName))
            verifiedPlayerFile = `${offlineUuid(profileName)}.json`;
          if (memory && source && (rememberWorld || reconnect)) {
            const matches = verifiedPlayerFile && beforeStats?.file === verifiedPlayerFile;
            if (reconnect && !matches) throw new Stop("failed", "Reconnect requires the original Launcher profile.");
            if (matches && restored) {
              Object.assign(memory.bridge, restored);
              if (rememberWorld && restored.initial && source.memory) {
                const parent = await pinSavedRun(source, startup);
                try {
                  const loaded = parent && await source.memory.terrain(restored.initial, parent.fd, dir, startup)
                    .catch(() => false);
                  startup.throwIfAborted();
                  await record("terrain_memory", { loaded: !!loaded });
                } finally { await parent?.close(); }
              }
            }
            if (reconnect) {
              await record("reconnect_ready", { parentRun, hasContext: !!memory.bridge.reconnect });
              console.log(memory.bridge.reconnect ? "Reconnecting with the saved observations and strategy." :
                "Reconnecting to the saved world only. Strategy context was unavailable.");
            } else console.log(memory.bridge.initial ? "World memory loaded from the selected save." :
              "World history did not match or was unavailable. Starting with current observations only.");
          }
          if (goal === "beat_game") {
            endPlayerFile = `${offlineUuid(profileName)}.json`;
            if (beforeStats && beforeStats.file !== endPlayerFile)
              throw new Stop("failed", "Use the official Launcher profile that owns the continued campaign.");
          }
          if (recovery) {
            if (profileName !== recovery.profileName || beforeStats?.file !== `${offlineUuid(profileName)}.json`)
              throw new Stop("failed", "The verified official profile does not own the copied autosave player.");
          } else if (source?.checkpoint) {
            if (beforeStats?.file !== `${offlineUuid(profileName)}.json`)
              throw new Stop("failed", "Use the official Launcher profile that owns the portal checkpoint.");
          } else if (parentDeath) {
            const baseline = savedDeathDelta(null, beforeStats);
            if (baseline && /^[A-Za-z0-9_]{1,16}$/.test(profileName)) {
              ledger.expectInheritedDeath(parentDeath, {
                savedDeaths: baseline.after, matchesProfile: beforeStats?.file === `${offlineUuid(profileName)}.json`,
              });
            }
          }
          // Run only after all profile, ownership and copied-save checks.
          // The model can prepare first work while the client is loading.
          if (expeditionAdvisor) {
            stage = "expedition_startup";
            startup.throwIfAborted();
            await link?.open();
            await expeditionAdvisor.start();
            startup.throwIfAborted();
            await record("expedition_ready");
            stage = "client_startup";
          }
        },
      }, startup);
      client = own(launched.child, launched.closed);
      void launched.closed.then(() => { clientClosedNs = osMonotonicNs(); });
      diagnostics = launched.diagnostics;
      await record("client_started");

      let tickAt = performance.now();
      let changedAt = tickAt;
      let goalChangedAt = tickAt;
      let materialWarning = false, goalWarning = false;
      const highWater = new Map<string, number>();
      let anchor: PlayingProgress | null = null;
      while (!signal.aborted) {
        const problem = capture?.problem();
        if (problem) throw new Stop("recorder_exit", problem);
        const progress = await readProgress(progressFile);
        const observedNs = capture && progress?.won ? osMonotonicNs() : undefined;
        const now = performance.now();
        const hasMoreLifeReceipts = await observeLife(progress, now);
        if (progress) {
          if (!lastProgress) {
            startup.throwIfAborted();
            if (capture) {
              recordingStartedNs = capture.startTime();
              if (recordingStartedNs < runStartedNs || recordingStartedNs > osMonotonicNs())
                throw new Stop("recorder_exit", "Invalid Minecraft recording time.");
              // Keep history append times ordered. The first frame preceded this
              // observation, so store its replay offset as a separate sample.
              await record("first_frame", { videoOffsetMs: clock.stamp(recordingStartedNs).elapsedMs });
            }
            stage = "playing";
            goalChangedAt = now;
            await record("agent_ready", { tick: progress.tick, ...clock.ready() });
          }
          if (!lastProgress || progress.tick !== lastProgress.tick) tickAt = now;
        }
        const previous: Progress | null = lastProgress;
        lastProgress = progress ?? previous;
        const lifeStop = ledger.stop(now);
        if (lifeStop) throw new Stop(lifeStop.status, lifeStop.reason);
        signal.throwIfAborted();
        const current = progress?.alive && !hasMoreLifeReceipts && ledger.currentPlaying(progress);
        const transfer = clock.observe(current && !client.exit ? progress : null);
        if (transfer) await record("first_nether_transfer", transfer);
        if (current) {
          if (!previous || progress.tick !== previous.tick || progress.life !== previous.life || !previous.alive) {
            const milestones = goalMilestones(goal, progress, highWater);
            const names = Object.keys(milestones);
            if ((!source || anchor) && names.length) {
              goalChangedAt = now;
              goalWarning = false;
              ledger.milestone(names);
              await record("goal_progress", { tick: progress.tick, life: ledger.life, milestones });
            }
          }
          if (!anchor || materialChange(progress, anchor)) {
            anchor = progress;
            changedAt = now;
            materialWarning = false;
          }
          if (provisioned && progress.stall_phase === "blocked")
            throw new Stop("stalled", progress.stall_detail || "Local recovery could not complete the diagnostic.");
          if (goal === "beat_game" && progress.dimension === "minecraft:the_end" && progress.end_visited &&
              !progress.credits_seen) firstEndTick ??= progress.tick;
          const stop = goalSignal(goal, progress);
          if (stop === "unverified") {
            throw new Stop(stop, "The model reported the custom objective complete. This report is not independently verified.");
          }
          if (stop === "won") {
            if (goal === "beat_game") creditsAtMs = Date.now();
            claimProgress = progress;
            claimNs = observedNs;
            goalClaim = { life: ledger.life!, tick: progress.tick, wall_ms: progress.wall_ms ?? null, deaths: ledger.deaths };
            throw new Stop("won", diagnostic === "pool" ? "The agent cast and lit a portal and entered the Nether."
              : goal === "beat_game" ? "The agent defeated the Ender Dragon and reached the credits."
              : goal === "nether_portal" ? "The agent built a portal and entered the Nether." : `The agent obtained ${goal}.`);
          }
          if (trial) {
            const reason = await trial.observe(progress.tick);
            if (reason) throw new Stop("unverified", reason);
          }
        }
        if (typeof progress?.failure === "string") {
          throw new Stop(provisioned ? "stalled" : "failed", progress.failure);
        }
        if (client.exit) throw new Stop("client_exit", "Minecraft client exited before reporting success.");
        if (!lastProgress && startup.aborted) {
          if (signal.aborted) signal.throwIfAborted();
          throw new Stop("startup_limit", "The agent did not report progress before the startup limit.");
        }
        if (lastProgress && now - tickAt >= HEARTBEAT_MS) {
          throw new Stop("heartbeat_lost", "Agent ticks stopped advancing.");
        }
        if (lastProgress?.alive && !materialWarning && now - changedAt >= STALL_MS) {
          if (trial) throw new Stop("stalled", "The agent stopped moving or changing inventory and health.");
          materialWarning = true;
          await record("no_material_change", { tick: lastProgress.tick, unchangedMs: Math.round(now - changedAt) });
        }
        if (goal !== "custom" && lastProgress?.alive && !goalWarning && now - goalChangedAt >= GOAL_STALL_MS) {
          if (trial) throw new Stop("goal_stalled", "The agent reached no new goal milestone for five minutes.");
          goalWarning = true;
          await record("no_goal_milestone", { tick: lastProgress.tick, unchangedMs: Math.round(now - goalChangedAt) });
        }
        await delay(350, undefined, { signal });
      }
      signal.throwIfAborted();
    } catch (error) {
      if (operatorStop) result = operatorStop;
      else if (modelChannel.active && signal.reason instanceof Stop) result = signal.reason;
      else if (error instanceof Stop) result = error;
      else if (signal.reason instanceof Stop) result = signal.reason;
      else if (error instanceof ModelActorCompatibilityError) result = new Stop("failed", error.message);
      else if (startupDeadline.aborted && stage !== "playing") {
        result = new Stop("startup_limit", "Minecraft did not start before the startup limit.");
      } else if (stage === "expedition_startup" && expeditionAdvisor &&
          expeditionAdvisor.outcome().admission === "unavailable") {
        result = new Stop("failed", reasoningStartupFailure(expeditionAdvisor.declaration.model,
          expeditionAdvisor.declaration.selection.reasoning));
      } else if (orphan && stage === "world_copy" && error instanceof Error) {
        result = new Stop("failed", error.message);
      } else {
        const auth = nativeLaunchFailure(error);
        const clientTimeout = error instanceof Error && error.name === "TimeoutError"
          ? stage === "client_session_check" ? "Official Minecraft profile verification timed out before client launch."
          : stage === "client_dependencies" ? "Minecraft client dependency setup timed out before launch." : undefined
          : undefined;
        result = new Stop("failed", auth?.error ?? clientTimeout ?? `Run failed during ${stage}.`);
        if (!auth && error instanceof Error)
          await record("failure", { stage, category: error.name }).catch(() => {});
      }
    } finally {
      // A stop can arrive while the launcher is still resolving. Only this owner
      // can attest that no Java client was spawned or join its exact close event.
      const provisionalWin = result.status === "won";
      clock.beginShutdown();
      controller.abort();
      // Only the run owner may request gameplay shutdown. Macro revocation
      // alone is not a gameplay boundary. Keep the vanilla server and footage
      // running until the exact client process exits or is drained.
      const clientDrain = (async () => {
        try {
          if (client && !client.exit) {
            const grace = modelChannel.active ? 10_000 : RUNNER_STOP_GRACE_MS;
            const deadline = performance.now() + grace;
            const requestedAt = osMonotonicNs();
            const published = await writeFile(path.join(dir, `runner-stop-${path.basename(dir)}`), "", {
              mode: 0o600, flag: "wx", signal: AbortSignal.timeout(grace),
            }).then(() => true, () => false);
            if (published) {
              runnerStopRequestedNs = requestedAt;
              await waitClosed(client, Math.max(0, deadline - performance.now()));
            }
          }
        } finally {
          await drain(client);
        }
      })();
      // The abort above fences publication; the advisor reads any last applied
      // advice receipt after the exact client has drained.
      const strategyDrain = expeditionAdvisor
        ? clientDrain.catch(() => {}).then(() => expeditionAdvisor.stop()).finally(() => link?.close())
        : undefined;
      const serverDrainTask = (async () => {
        let cleanupError: unknown;
        try {
          await clientDrain;
        } catch (error) { cleanupError = error; }
        const result = await drainVanillaServer(server);
        if (cleanupError) throw cleanupError;
        return result;
      })();
      const settled = await Promise.allSettled([
        clientDrain, serverDrainTask, clientDrain.finally(async () => {
          if (!capture) return drain(recorder, "q\n");
          try { await capture.finish(); }
          finally {
            if (recorder && !await waitClosed(recorder, 5_000)) await drain(recorder);
          }
        }), meter, strategyDrain,
        Promise.resolve(stopWatch).finally(() => stopChannel?.close()),
        operatorStop && record("operator_stop_accepted", {
          run: live.run, acceptedMonotonicNs: clock.operatorStop?.monotonicNs,
          acceptedReadyElapsedMs: clock.operatorStop?.readyElapsedMs,
        }),
      ]);
      const drained = [client, server, recorder].every(owned => !owned || owned.exit !== undefined) &&
        settled.every(step => step.status === "fulfilled");
      let serverDrain = settled[1].status === "fulfilled" ? settled[1].value : null;
      if (settled[4].status === "rejected") {
        result = new Stop("failed", expeditionAdvisor ? "The Model expedition advisor did not drain cleanly." :
          "The Model strategist did not drain cleanly.");
      } else if (!drained) {
        result = new Stop("failed", "An owned process could not be drained cleanly.");
      }
      let recordedDrain = false;
      if (serverDrain) await record("server_drained", serverDrain).then(() => { recordedDrain = true; }).catch(() => {
        if (operatorStop) serverDrain = null;
        if (result === operatorStop) result = new Stop("failed", "Could not record the vanilla server drain.");
      });
      let liveClosed = !mayUpdateLive;
      if (mayUpdateLive) {
        try {
          await privateJson(liveFile, { ...live, active: false });
          liveClosed = true;
        } catch {
          result = new Stop("failed", "Could not mark the live view inactive.");
        }
      }
      let lifeEvidenceReadable = !client;
      let finalProgress: Progress | null = null;
      if (client?.exit) {
        try {
          let progressError = false;
          finalProgress = await readProgress(progressFile).catch(() => { progressError = true; return null; });
          await observeLife(finalProgress, performance.now(), true);
          if (progressError || (goal === "beat_game" && !finalProgress)) throw new Error("Final progress was unreadable.");
          lastProgress = finalProgress ?? lastProgress;
          lifeEvidenceReadable = true;
        } catch {
          await record("life_evidence_unreadable").catch(() => {});
        }
      }
      const saveEvidence = serverSaveEvidence(server, serverDrain);
      const serverSaved = saveEvidence === true;
      const modelStop = await modelChannel.result(serverSaved);
      if (modelStop && !serverSaved && result.status === "interrupted")
        result = server ? new Stop("server_exit", result.message + " The server save could not be confirmed.") :
          new Stop("failed", result.message);
      if (operatorStop && result === operatorStop && saveEvidence === false)
        result = new Stop("server_exit", "Operator stop could not confirm a clean vanilla server save.");
      const finalStats = serverSaved ? await readSavedPlayerStats(statsDirectory).catch(() => null) : null;
      const recordedDeaths = savedDeathDelta(beforeStats, finalStats);
      const life = ledger.summary();
      const strictDeath = provisioned && (ledger.deaths > 0 || (recordedDeaths?.attempt ?? 0) > 0);
      const priorVictory = result.status === "interrupted" && !operatorStop && !receivedSignal &&
        lifeEvidenceReadable && serverSaved && recordedDeaths?.attempt === ledger.deaths
        ? modelChannel.priorVictory(goal, finalProgress, ledger) : undefined;
      if (priorVictory) {
        claimProgress = priorVictory.progress;
        creditsAtMs = priorVictory.atMs;
        goalClaim = { life: ledger.life!, tick: claimProgress.tick, wall_ms: claimProgress.wall_ms ?? null, deaths: ledger.deaths };
      }
      const retainedClaim = (provisionalWin || priorVictory) && !strictDeath && lifeEvidenceReadable && lastProgress?.alive &&
        retainsGoal(goal, lastProgress) && ledger.currentPlaying(lastProgress) && goalClaim &&
        ledger.life === goalClaim.life && goalClaim.deaths === ledger.deaths &&
        (recordedDeaths?.attempt ?? 0) <= ledger.deaths;
      if (strictDeath) {
        result = new Stop("died", `The agent died during the prepared ${diagnostic} proof.`);
      } else if (result.status === "won" && trial && !await trial.accepted().catch(() => false)) {
        result = new Stop("unverified", "The actor did not confirm the requested diagnostic order.");
      } else if (result.status === "won" && !retainedClaim) {
        result = new Stop("unverified", "The run did not retain a live, current-life goal claim through shutdown.");
      }
      if ((result.status === "won" || (goal === "custom" && result.status === "unverified")) && !serverSaved) {
        result = new Stop("server_exit", "The vanilla server did not stop cleanly after the goal.");
      }
      // Assess a retained claim even if a separate drain failed. Never promote a failure.
      const evidence = await finalRunEvidence(dir, video, recorder?.exit?.code, retainedClaim && serverSaved
        ? () => verifySurvival(statsDirectory, goal, claimProgress, diagnostic === "pool", beforeStats,
          endPlayerFile ? { endAttempt: { scope: claimScope, playerFile: endPlayerFile, firstEndTick,
            startedAtMs: Date.parse(startedAt), creditsAtMs } } : {})
        : null, diskBytes, capture && goalClaim ? {
          firstFrameNs: recordingStartedNs, claimNs, frames: capture.finalFrameCount(),
        } : undefined);
      const { verification, recordingBytes, storageFailure } = evidence;
      measuredBytes = evidence.measuredBytes;
      if (storageFailure !== null) await record("final_storage_unreadable", { reason: storageFailure }).catch(() => {});
      if (result.status === "won" && evidence.rejection) result = evidence.rejection;
      if (priorVictory && retainedClaim && result.status === "interrupted" && !evidence.rejection &&
          drained && liveClosed && recordedDrain && client?.exit?.code === 0 && !receivedSignal)
        result = new Stop("won", "The agent reached the goal before the model connection failed.");
      const strategy = expeditionAdvisor?.outcome();
      const completionReport = goal === "custom" && result.status === "unverified"
        ? expeditionAdvisor?.completionReport() : null;
      if (goal === "custom" && result.status === "unverified" && !completionReport)
        result = new Stop("unverified", "The client stopped without a confirmed model completion report.");
      const pauseEvidence = await finalPauseEvidence(dir, {
        runStartedNs, cutoffNs: clientClosedNs ?? osMonotonicNs(), recordingStartedNs, runnerStopRequestedNs,
        providerSpans: expeditionAdvisor?.providerTimeline() ?? [],
      });
      const benchmarkConfirmed = result.status === "won";
      const outcome = {
        schemaVersion: 1, status: result.status, reason: result.message, goal, startedAt, world, claimScope, deathPolicy,
        ...(modelStop && !benchmarkConfirmed ? { modelStop } : {}),
        ...(reconnect ? { reconnectFrom: parentRun, restoredContext: !!memory?.bridge.reconnect } : {}),
        ...(rememberWorld ? { rememberWorld: true, worldHistory: !source ? "fresh" :
          memory?.bridge.initial ? "inherited" : "history-not-aligned" } : {}),
        ...(completionReport ? { completionReport } : {}),
        ...(diagnosticOrder ? { diagnosticOrder, campaignProof: false } : {}),
        ...(oreAssistance ? { assistance: oreAssistance, campaignProof: false } : {}),
        ...(executionSlot ? { executionSlot } : {}),
        finishedAt: new Date().toISOString(), durationMs: clock.stamp().elapsedMs, timing: clock.summary(),
        finalStage: stage, measuredBytes, recordingBytes, progress: lastProgress,
        ...(evidence.coverage ? { recordingCoverage: evidence.coverage } : {}),
        ...(operatorStop ? { operatorStop: { serverSaved: saveEvidence } } : {}),
        ...(pauseEvidence ? { pauseEvidence } : {}),
        ...(benchmark ? { benchmark: { ...benchmark, confirmed: benchmarkConfirmed }, strategy } : {}),
        lifecycle: { ...life, receiptFile: LIFE_RECEIPTS, evidenceReadable: lifeEvidenceReadable,
          savedDeaths: recordedDeaths && { ...recordedDeaths, agreesWithObserved: recordedDeaths.attempt === ledger.deaths },
          goalClaim: goalClaim && { ...goalClaim, monotonicNs: claimNs?.toString() },
          goalBearingLives: benchmarkConfirmed && goalClaim ? [goalClaim.life] : [],
        },
        verification: verification && { ...verification, scope: claimScope },
        resourcePickups: resourcePickupDeltas(beforeStats, finalStats),
        exits: { server: server?.exit ?? null, client: client?.exit ?? null, recorder: recorder?.exit ?? null },
        clientDiagnostics: [...(diagnostics ?? [])],
      };
      const savedSnapshot = drained && liveClosed && serverSaved && recordedDrain && recordingBytes &&
        storageFailure === null ? finalProgress : null;
      let retry = savedSnapshot && memory && modelStop?.kind === "network" && verifiedPlayerFile &&
        verifiedPlayerFile === finalStats?.file
        ? await memory.prepareReconnect(dir, outcome, verifiedPlayerFile, expeditionAdvisor?.accountScope())
          .catch(() => undefined) : undefined;
      if (modelStop) {
        modelStop.reconnectable = !!retry;
        modelStop.hasContext = !!retry?.hasContext;
        try { await privateJson(path.join(dir, MODEL_STOP), modelStop); }
        catch {
          // A stale saving notice must never lead to a retry offer.
          retry = undefined;
          modelStop.reconnectable = modelStop.hasContext = false;
        }
      }
      await privateJson(path.join(dir, "outcome.json"), outcome);
      const prepared = rememberWorld && memory && savedSnapshot && ledger.currentPlaying(savedSnapshot)
        ? await memory.prepare(dir, outcome, retry?.save).catch(() => undefined) : undefined;
      await record("closed", { status: outcome.status, ...(prepared ? { worldMemory: prepared.receipt } : {}),
        ...(retry ? { reconnect: retry } : {}) });
      canRelease = drained && liveClosed;
      if (retry) console.log(`Retry the same model and goal using --reconnect-from ${live.run}`);
      if (rememberWorld) {
        const published = await prepared?.publish().then(() => true, () => false);
        console.log(published ? "Private world memory saved." : "World memory was not saved.");
      }
      if (canRelease && serverSaved && goal === "nether_portal" && !diagnostic && !revealOres &&
          (benchmarkConfirmed || (result === operatorStop && lastProgress?.alive &&
            lastProgress.ignited && lastProgress.frame_blocks === 10))) {
        try {
          await preservePortalWorld(live.run);
          console.log(`Portal checkpoint saved. Continue with a different goal using --continue-from ${live.run}`);
        } catch (error) {
          console.error(`Portal checkpoint failed; keep original run ${live.run}:`,
            error instanceof Error ? error.message : "unknown error");
        }
      }
      console.log(JSON.stringify(outcome));
    }
    return receivedSignal === "SIGINT" ? 130 : receivedSignal === "SIGTERM" ? 143 :
      receivedSignal === "SIGHUP" ? 129 :
      result.status === "won" ? 0 : 1;
  } finally {
    try {
      try {
        await Promise.all([orphanFence?.close(), capture?.close().catch(() => {
          // A refused directory cleanup must not overturn an already-published
          // result or invalidate its checkpoint. Leave all unknown files intact.
          console.warn("Capture cleanup incomplete. Private temporary files were preserved.");
        })]);
      }
      finally {
        if (canRelease) {
          release?.();
        }
      }
    } finally {
      ownerPipe?.off("end", ownerLost).off("error", ownerLost).off("close", ownerLost).destroy();
      for (const { name, listener } of interrupts) process.off(name, listener);
    }
  }
}

if (import.meta.main) try {
  const { args, parallelWorld, revealOres, rememberWorld, wiki, order } = readParallelWorld(process.argv.slice(2));
  if (args.length === 1 && args[0] === "--help") console.log(usage);
  else {
    const { game, model } = readStrategy(args);
    const { goal, parentRun, diagnostic, recoveryMode, reconnect } = parseArgs(game);
    if (wiki && (!model || diagnostic || revealOres)) throw new Error("--wiki requires ordinary model play.");
    if (reconnect && (revealOres || !model)) throw new Error("--reconnect-from requires ordinary model play.");
    if (rememberWorld && (!model || diagnostic || revealOres || recoveryMode))
      throw new Error("--remember-world requires ordinary model play on a fresh world or clean continuation.");
    if (parallelWorld && (diagnostic || recoveryMode))
      throw new Error(parallelWorldUsage);
    const diagnosticOrder = diagnosticOrderFor(diagnostic, order, revealOres);
    const orphanScope = recoveryMode === "same-boot" ? process.env.SURVIVAL_AGENT_ORPHAN_SCOPE : undefined;
    if (recoveryMode === "same-boot" && !orphanAutosaveProvenance.shape.sourceScope.safeParse(orphanScope).success)
      throw new Error("Set SURVIVAL_AGENT_ORPHAN_SCOPE to the source systemd user .scope unit.");
    process.umask(0o077);
    process.exitCode = await run(goal, parentRun, diagnostic, model,
      { recoveryMode, orphanScope, parallelWorld, revealOres, rememberWorld, wiki, reconnect, diagnosticOrder });
  }
} catch (error) {
  console.error(error instanceof Error ? error.message : "Run failed.");
  process.exitCode = 1;
}
