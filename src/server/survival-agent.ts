import { execFile, spawn } from "node:child_process";
import { constants, readFileSync, readlinkSync } from "node:fs";
import { access, mkdtemp, open, realpath, rm, stat, type FileHandle } from "node:fs/promises";
import { macRecorderProblem } from "../agent/recorder-tools.ts";
import { captureTools, macOS, minecraftHome, minecraftVersion, toolPath } from "../agent/platform.ts";
import { osMonotonicNs } from "../agent/paths.ts";
import { macDisplay } from "../agent/mac-capture.ts";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { promisify } from "node:util";
import { readOrdinaryLiveRun, requestOperatorStop } from "../agent/operator-stop.ts";
import { MODEL_STOP } from "../agent/world-memory.ts";
import { reasoningStartupFailure } from "../agent/strategy-options.ts";
import { isCustomObjective, survivalModelIdentity, SURVIVAL_AGENT_STRATEGY_OUTCOMES,
  type SurvivalAgentStrategy, type SurvivalAgentSnapshot, type SurvivalThoughts } from "../shared/goals.ts";
import { modelStopNotice } from "../shared/model-stop.ts";
import { prepareAgentServerArtifact } from "../minecraft/server-artifact.ts";
import { MODEL_ACTOR_REBUILD } from "../minecraft/mod-artifact.ts";
import { AgentVideo, type AgentDisplay } from "./video.ts";
import { ThoughtLog } from "./thoughts.ts";
import { completionReport, inventory, machineResult, replayPoint, RunHistory, runNameValid, slots } from "./history.ts";
import { closedModelStop, retryParent, savingModelStop, type DesktopLaunch } from "./reconnect.ts";
import { MEMORY_BUSY, MEMORY_UNAVAILABLE } from "../agent/memory-pressure.ts";
import { laneBusy } from "./readiness.ts";

type RunTools = { kind: "mac"; ffmpeg: string } |
  { kind: "x11"; wrapper: string; xvfb: string; ffmpeg: string };
const IDLE: SurvivalAgentSnapshot = {
  phase: "idle", goal: null, strategy: null, model: null, strategyOutcome: null,
  status: "Ready to start a new Survival world.",
  won: null, run: null, elapsedMs: 0, health: null, food: null, deaths: null,
  slots: null, craftingSlots: null, thoughtCount: 0, inventory: null, result: null, continuedFrom: null, canContinue: false,
};
const LAUNCHER_REQUIRED = "Sign in and launch Minecraft 1.21.4 in the official Launcher, then try again.";
const EULA_REQUIRED = "Accept the Minecraft EULA in GameHarness settings, then try again.";
const LANE_BUSY = "A Minecraft Survival Agent run is already active. Stop it before starting another run.";
const isReadable = (file: string) => access(file, constants.R_OK).then(() => true, () => false);
const inspect = promisify(execFile);

export class AgentRequestFault extends Error {
  constructor(readonly status: number, readonly code: string, message: string) { super(message); }
}

class AgentLaunchFault extends Error {}

const OBJECTIVE_REQUIRED = "Enter a custom goal on one line, up to 500 characters.";

export function validateStart({ goal, strategy, model, objective, rememberWorld, wiki, continueFrom, reconnect }: DesktopLaunch) {
  if (strategy !== "model")
    throw new AgentRequestFault(400, "invalid_request", "Choose a model to start a Survival run.");
  if (rememberWorld !== undefined && typeof rememberWorld !== "boolean")
    throw new AgentRequestFault(400, "invalid_request", "Choose whether to remember this world.");
  if (wiki !== undefined && typeof wiki !== "boolean")
    throw new AgentRequestFault(400, "invalid_request", "Choose whether to allow Minecraft Wiki lookups.");
  if (reconnect && (continueFrom !== undefined || !runNameValid(reconnect.run) || typeof reconnect.hasContext !== "boolean" ||
      (reconnect.wikiEnabled ?? false) !== (wiki ?? false) || goal === "custom" && reconnect.task !== objective))
    throw new AgentRequestFault(400, "invalid_request", "Reconnect requires the original save and goal.");
  if (goal === "custom") {
    if (!isCustomObjective(objective)) throw new AgentRequestFault(400, "invalid_request", OBJECTIVE_REQUIRED);
  } else if (objective !== undefined) {
    throw new AgentRequestFault(400, "invalid_request", "Only custom goals accept an objective.");
  }
  try { return survivalModelIdentity(model); }
  catch { throw new AgentRequestFault(400, "model_required", "Choose a model and a supported reasoning level."); }
}

export function survivalArguments(input: DesktopLaunch) {
  const { model, goal, objective, continueFrom, rememberWorld, reconnect } = input;
  const args = ["--strategy", "model", "--model", validateStart(input)];
  if (model.reasoning) args.push("--reasoning", model.reasoning);
  const task = reconnect?.task ?? objective;
  if (task !== undefined) args.push("--task", task);
  args.push(goal);
  if (reconnect) args.push("--reconnect-from", reconnect.run);
  else if (continueFrom) args.push("--continue-from", continueFrom);
  if (rememberWorld) args.push("--remember-world");
  if (input.wiki) args.push("--wiki");
  return args;
}

type Attempt = DesktopLaunch & {
  joined?: boolean;
  began: number;
  stop: AbortController;
  done: Promise<void>;
  view: SurvivalAgentSnapshot;
  display: AgentDisplay | null;
  video: AgentVideo;
  thoughts: ThoughtLog | null;
  timeline: FileHandle | null;
  timelineStart: number | null;
  startUptimeNs?: bigint;
  timelineLast: string | null;
  timelineFailed: boolean;
};

async function readJson(file: string, maxBytes = 64 * 1024, privateFile = false): Promise<Record<string, unknown> | null> {
  try {
    const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    try {
      const info = await handle.stat();
      if (!info.isFile() || info.size > maxBytes || info.uid !== process.getuid?.()) return null;
      if (privateFile && (info.nlink !== 1 || info.mode & 0o077)) return null;
      const result = JSON.parse(await handle.readFile("utf8"));
      return result && typeof result === "object" && !Array.isArray(result) ? result : null;
    } finally { await handle.close(); }
  } catch { return null; }
}

function readProcess(pid: number) {
  try {
    const text = readFileSync(`/proc/${pid}/stat`, "utf8");
    const fields = text.slice(text.lastIndexOf(")") + 2).split(" ");
    const [state, parent, group] = fields;
    const started = fields[19]; // proc(5): field 22, with fields 1 and 2 removed.
    if (state === "Z" || state === "X" || !started) return;
    return { pid, parent: Number(parent), group: Number(group), started };
  } catch { return; }
}

function children(parent: number) {
  try {
    return readFileSync(`/proc/${parent}/task/${parent}/children`, "utf8").trim().split(/\s+/)
      .map(Number).filter((pid) => pid > 0);
  } catch { return []; }
}

function argv(pid: number) {
  try { return readFileSync(`/proc/${pid}/cmdline`, "utf8").split("\0").slice(0, -1); }
  catch { return []; }
}

function cleanSignal(pid: number, signal: NodeJS.Signals): boolean {
  try { return process.kill(pid, signal); }
  catch { return false; } // A child can exit between its identity check and delivery.
}

function agentVitals(attempt: Attempt, progress: Record<string, unknown> | null) {
  const { view } = attempt;
  if (progress?.goal !== view.goal || typeof progress.tick !== "number" || !Number.isSafeInteger(progress.tick) ||
      progress.tick < 1) return;
  attempt.joined = true;
  const { health, food, deaths, status } = progress;
  if (typeof deaths === "number" && Number.isSafeInteger(deaths) && deaths >= 0)
    view.deaths = deaths;
  view.health = typeof health === "number" && Number.isFinite(health) && health >= 0 && health <= 20 ? health : null;
  view.slots = slots(progress.slots);
  view.craftingSlots = slots(progress.craftingSlots, 5);
  view.inventory = inventory(progress.inventory);
  view.food = typeof food === "number" && Number.isInteger(food) && food >= 0 && food <= 20 ? food : null;
  if (view.phase === "stopping") return;
  if (view.goal === "custom" && progress.custom_complete === true) {
    view.phase = "stopping";
    view.status = "Saving the world after a model completion report.";
    return;
  }
  if (view.goal !== "custom" && progress.won === true) {
    view.phase = "stopping";
    view.status = "Saving the world and verifying the goal.";
    return;
  }
  view.phase = "playing";
  const activity = typeof status === "string" ? status.replace(/\b(\d+)\/(\d+)\b/g, "$1 of $2") : "";
  // The native mod supplies its own activity label, not logs or arbitrary file/connection details.
  view.status = /^[a-zA-Z0-9_:()'.,;!? -]{1,180}$/.test(activity) ? activity : "Playing Survival.";
}

function modelOutcome(outcome: Record<string, unknown>): SurvivalAgentSnapshot["strategyOutcome"] {
  const strategy = outcome.strategy as Record<string, unknown> | null | undefined;
  if (strategy?.strategy !== "model" || (typeof strategy.model !== "string" || !strategy.model.includes("/"))) return null;
  const status = SURVIVAL_AGENT_STRATEGY_OUTCOMES.find(value => value === strategy.outcome);
  if (status === "strategy_applied" || status === "no_advice_applied") {
    if (strategy.control !== "local") return null;
    if (status === "strategy_applied" && !(strategy.admission === "admitted" &&
        typeof strategy.plansApplied === "number" && Number.isSafeInteger(strategy.plansApplied) && strategy.plansApplied > 0 &&
        typeof strategy.plansPublished === "number" && Number.isSafeInteger(strategy.plansPublished) &&
        strategy.plansPublished >= strategy.plansApplied)) return null;
  }
  return status ?? null;
}

/** Vanilla goal proof and a model's contribution are different results. */
export function projectSurvivalResult(outcome: Record<string, unknown>, requested: SurvivalAgentStrategy,
    exitCode: number | null, selectedModel: string | null) {
  const recorded = outcome.strategy as { model?: unknown } | null;
  if (requested === "model" && (!selectedModel || recorded?.model !== selectedModel))
    return { strategyOutcome: null, won: false, local: false };
  const strategyOutcome = requested === "model" ? modelOutcome(outcome) : null;
  const strategy = outcome.strategy as { strategy?: unknown; control?: unknown; model?: unknown } | null;
  const local = strategy?.control === "local" && strategy.strategy === "model" && typeof strategy.model === "string" && strategy.model.includes("/");
  const won = exitCode === 0 && machineResult(outcome) === "won" &&
    (requested === "deterministic" || local);
  return { strategyOutcome, won, local };
}

export function applyClosedResult(view: Pick<SurvivalAgentSnapshot, "model" | "strategyOutcome" | "result" | "won" | "modelStop">,
    outcome: Record<string, unknown>, requested: SurvivalAgentStrategy, exitCode: number | null) {
  const { strategyOutcome, won } = projectSurvivalResult(outcome, requested, exitCode, view.model);
  view.strategyOutcome = strategyOutcome;
  view.result = machineResult(outcome);
  view.won = view.result === "unknown" ? null : won;
  if (view.result === "won" && !won) view.result = "unverified";
  // A network warning can race a goal already published by the actor.
  if (won) delete view.modelStop;
  return strategyOutcome;
}

function outcomeStatus(outcome: Record<string, unknown>) {
  switch (outcome.status) {
    case "won": return "Goal reached and verified.";
    case "died": return "The agent died before reaching the goal.";
    case "interrupted": return "Agent stopped.";
    case "wall_limit": return "The run reached its time limit.";
    case "startup_limit": return "Minecraft did not start in time. Check the installation and try again.";
    case "heartbeat_lost": return "Minecraft stopped reporting progress.";
    case "stalled": return "The agent could not continue.";
    case "goal_stalled": return "The agent reached no new goal milestone for five minutes.";
    case "storage_limit":
    case "recording_limit": return "The run reached its recording or storage limit.";
    case "server_exit": return "The local Minecraft server exited unexpectedly. Check Java 21 and try again.";
    case "client_exit": return "The Minecraft client exited unexpectedly. Check Minecraft 1.21.4 and try again.";
    case "recorder_exit": return macOS ? "Minecraft recording stopped. Check FFmpeg with libx264 and mjpeg." :
      "The screen recorder exited unexpectedly. Check FFmpeg with x11grab and libx264.";
    case "unverified": return completionReport(outcome) ?? "The agent’s goal could not be verified.";
    default:
      if (outcome.reason === MODEL_ACTOR_REBUILD) return MODEL_ACTOR_REBUILD;
      if (outcome.reason === "The official Launcher Minecraft session is unavailable. Sign in and launch Minecraft 1.21.4 with the official Launcher.")
        return LAUNCHER_REQUIRED;
      if (outcome.finalStage === "client_session_check")
        return "Minecraft could not verify the official Launcher session. Check the connection to Minecraft services.";
      if (outcome.finalStage === "client_dependencies")
        return "Minecraft client dependencies could not be prepared. Check the installation and Fabric download access.";
      return outcome.finalStage === "client_startup" ?
        "Minecraft could not launch. Check the official Launcher installation and Fabric download access." :
        "Minecraft Survival Agent could not finish the run.";
  }
}

function startupFailure(line: string) {
  if (line.startsWith(MEMORY_BUSY)) return MEMORY_BUSY;
  if (line === MEMORY_UNAVAILABLE) return MEMORY_UNAVAILABLE;
  if (line === "Invalid or repeated --task." || line.startsWith("custom requires --task ")) return OBJECTIVE_REQUIRED;
  if (/^The survival lane (?:already has an active run|is locked without a shared reservation)\b/.test(line)) return LANE_BUSY;
  if (/^The previous (?:survival|diagnostic) run left an unreleased reservation\b/.test(line))
    return "A previous agent run did not confirm cleanup. Resolve that local run before starting another.";
  if (line.startsWith("Insufficient storage:"))
    return "There is not enough disk space for a new agent run. Free space and try again.";
  if (line === MODEL_ACTOR_REBUILD) return MODEL_ACTOR_REBUILD;
  if (line === "Existing explicit Minecraft 1.21.4 EULA consent is required.") return EULA_REQUIRED;
  if (line.startsWith("xvfb-run: error:") || line.startsWith("Run this command under xvfb-run"))
    return "The isolated Minecraft display could not start. Check Xvfb and xauth.";
  return undefined;
}

/** Owns one desktop attempt; standalone CLI runs keep authority over their own processes. */
export class SurvivalAgent {
  private active: Attempt | null = null;
  private last = IDLE;
  private lastThoughts: ThoughtLog | null = null;
  private closed = false;
  private readonly runs: string;

  constructor(private readonly root: string, private readonly dataDir: string) {
    this.runs = path.join(root, "local/survival-agent/runs");
  }

  busy(): boolean { return this.active !== null; }

  private async pollThoughts(attempt: Attempt) {
    const run = attempt.view.run;
    if (!run) return;
    if (!attempt.thoughts) {
      const declaration = await readJson(path.join(this.runs, run, "declaration.json"));
      const start = typeof declaration?.startedAt === "string" ? Date.parse(declaration.startedAt) : NaN;
      if (!Number.isFinite(start)) return;
      attempt.thoughts = new ThoughtLog(path.join(this.runs, run), start);
    }
    await attempt.thoughts.poll();
    attempt.view.thoughtCount = attempt.thoughts.items.length;
  }

  /** Model thoughts after the given index, plus the summary currently being written, if any. */
  thoughts(run: string | null, after: number): SurvivalThoughts {
    const log = this.active ? this.active.thoughts : this.lastThoughts;
    if (!run || run !== (this.active ? this.active.view.run : this.last.run)) return { items: [], live: null };
    if (!log) return { items: [], live: null };
    return { items: log.items.slice(Math.max(0, after)), live: this.active ? log.live : null };
  }

  snapshot(): SurvivalAgentSnapshot {
    const attempt = this.active;
    if (!attempt) return { ...this.last };
    return { ...attempt.view, elapsedMs: Math.round(performance.now() - attempt.began) };
  }

  start(input: DesktopLaunch): SurvivalAgentSnapshot {
    if (this.closed) throw new AgentRequestFault(503, "unavailable", "Minecraft Survival Agent is shutting down.");
    if (this.active) throw new AgentRequestFault(409, "busy", "Stop the current agent run first.");
    const identity = validateStart(input);
    const { goal, strategy, model, continueFrom, objective, reconnect } = input;
    this.assertOrdinaryLaneAvailable();
    const attempt: Attempt = {
      ...input, model: { ...model },
      began: performance.now(), stop: new AbortController(), done: Promise.resolve(),
      view: { ...IDLE, goal, strategy, model: identity,
        ...(objective !== undefined ? { objective } : {}),
        ...(model.reasoning ? { reasoning: model.reasoning } : {}),
        ...(input.wiki ? { wikiEnabled: true } : {}),
        ...(reconnect ? { reconnectFrom: reconnect.run, reconnectContext: reconnect.hasContext } : {}),
        continuedFrom: reconnect?.run ?? continueFrom ?? null, phase: "starting", status: "Checking Minecraft prerequisites." },
      display: null, video: new AgentVideo(), thoughts: null, timeline: null, timelineStart: null, timelineLast: null, timelineFailed: false,
    };
    this.active = attempt;
    attempt.done = this.execute(attempt);
    return this.snapshot();
  }

  stop(): SurvivalAgentSnapshot {
    if (this.active && !this.active.view.modelStop && !this.active.stop.signal.aborted) {
      this.active.view.phase = "stopping";
      this.active.view.status = "Stopping the agent and saving the world.";
      this.active.stop.abort();
    }
    return this.snapshot();
  }

  async close(): Promise<void> {
    this.closed = true;
    this.stop();
    await this.active?.done;
  }

  video(request: Request, sessionExpires: number, requestedRun: string | null, headers: Record<string, string>): Response {
    const attempt = this.active;
    if (!attempt?.display || !attempt.view.run || attempt.view.phase !== "playing" ||
        requestedRun !== null && requestedRun !== attempt.view.run)
      throw new AgentRequestFault(409, "video_unavailable", "The requested agent run is not currently streaming.");
    try {
      const response = attempt.video.open(attempt.display, request.signal, sessionExpires, headers);
      if (response) return response;
    } catch { /* Keep capture diagnostics private. */ }
    throw new AgentRequestFault(409, "video_unavailable", "The isolated agent display is unavailable or already has two viewers.");
  }

  private assertOrdinaryLaneAvailable() {
    // The runner still owns atomic admission, including races after this probe.
    if (laneBusy(this.root)) throw new AgentRequestFault(409, "busy", LANE_BUSY);
  }

  private async prerequisites(attempt: Attempt): Promise<RunTools> {
    if (attempt.continueFrom && !await new RunHistory(this.root).canContinue(attempt.continueFrom, attempt.goal))
      throw new AgentLaunchFault("This world is not eligible for clean continuation with the selected goal.");
    const tools = captureTools();
    if (tools.kind === "mac") {
      if (!tools.du || !Bun.which("gcp", { PATH: toolPath }) || !tools.ffmpeg)
        throw new AgentLaunchFault("Install FFmpeg and GNU coreutils with Homebrew, then try again.");
      const problem = await macRecorderProblem(tools.ffmpeg, attempt.stop.signal);
      if (problem) throw new AgentLaunchFault(problem);
      if (!await isReadable(path.join(minecraftHome, "launcher_accounts.json"))) throw new AgentLaunchFault(LAUNCHER_REQUIRED);
    } else if (!tools.wrapper || !tools.xvfb || !tools.xauth || !tools.ffmpeg) {
      throw new AgentLaunchFault("Install Xvfb, xauth and FFmpeg with x11grab and libx264, then try again.");
    }
    const consentPaths = new Set([this.dataDir, path.join(this.root, "local/runtime")]);
    const consents = await Promise.all([...consentPaths].map((directory) => readJson(path.join(directory, "provisioning-consent.json"))));
    if (!consents.some((consent) => consent?.eulaAccepted === true && consent.minecraftVersion === "1.21.4" &&
        consent.eulaUrl === "https://www.minecraft.net/en-us/eula")) throw new AgentLaunchFault(EULA_REQUIRED);
    if (!await isReadable(path.join(this.root, "mod/build/libs/survival-agent-1.0.jar")))
      throw new AgentLaunchFault(MODEL_ACTOR_REBUILD);
    const version = minecraftVersion;
    if (!await isReadable(`${version}.jar`) || !await isReadable(`${version}.json`))
      throw new AgentLaunchFault(LAUNCHER_REQUIRED);
    const java21 = "/usr/lib/jvm/java-21-openjdk-amd64/bin/java";
    const java = process.env.JAVA_HOME ? path.resolve(process.env.JAVA_HOME, "bin/java") :
      (await isReadable(java21) ? java21 : Bun.which("java", { PATH: toolPath }) ?? "java");
    const installed = await inspect(java, ["-version"], { timeout: 5000, signal: attempt.stop.signal, maxBuffer: 8192 })
      .then(({ stdout, stderr }) => /\bversion "21(?:[."])/.test(`${stdout}\n${stderr}`), () => false);
    if (!installed) throw new AgentLaunchFault("Install Java 21 or set JAVA_HOME to its installation, then restart GameHarness.");
    attempt.stop.signal.throwIfAborted();
    attempt.view.status = "Preparing the vanilla Minecraft server.";
    await prepareAgentServerArtifact(this.root, attempt.stop.signal).catch(() => {
      throw new AgentLaunchFault("Could not prepare the verified Minecraft server file. Check download access and disk space.");
    });
    return tools.kind === "mac" ? { kind: "mac", ffmpeg: tools.ffmpeg } :
      { kind: "x11", wrapper: tools.wrapper!, xvfb: await realpath(tools.xvfb!), ffmpeg: tools.ffmpeg };
  }

  private async execute(attempt: Attempt) {
    let temporary: string | undefined;
    let status: string;
    try {
      const tools = await this.prerequisites(attempt);
      attempt.stop.signal.throwIfAborted();
      let authority = "";
      if (tools.kind === "x11") {
        temporary = await mkdtemp("/tmp/gameharness-survival-agent-");
        authority = path.join(temporary, "Xauthority");
        await (await open(authority, "wx", 0o600)).close();
      }
      attempt.stop.signal.throwIfAborted();
      attempt.view.status = attempt.reconnect ? "Checking the original model and loading the saved world."
        : attempt.continueFrom ? "Loading the saved Survival world." : "Starting Minecraft in a fresh Normal Survival world.";
      status = await this.run(attempt, tools, authority);
    } catch (error) {
      attempt.view.result = attempt.stop.signal.aborted ? "interrupted" : "failed";
      status = attempt.stop.signal.aborted ? "Agent stopped before Minecraft started." :
        error instanceof AgentLaunchFault ? error.message : "Minecraft Survival Agent could not start. Check the local setup and try again.";
    } finally {
      attempt.display = null;
      await attempt.video.close();
      await attempt.timeline?.close().catch(() => { attempt.timelineFailed = true; });
      if (temporary) await rm(temporary, { recursive: true, force: true }).catch(() => {});
    }
    const canContinue = attempt.view.run ? await new RunHistory(this.root).canContinue(attempt.view.run) : false;
    const retryReconnect = attempt.reconnect && !attempt.joined ? await retryParent(this.runs, attempt) : undefined;
    if (attempt.view.modelStop?.stage === "saving") attempt.view.modelStop.stage = "failed";
    if (attempt.view.modelStop && !retryReconnect) {
      const notice = modelStopNotice(attempt.view.modelStop);
      status = `${notice.title}. ${notice.detail}`;
    }
    this.last = { ...this.snapshot(), ...(attempt.view.elapsedMs > 0 ? { elapsedMs: attempt.view.elapsedMs } : {}),
      ...(retryReconnect ? { retryReconnect } : {}),
      phase: "ended", status, canContinue, result: attempt.view.result ?? "unknown" };
    this.lastThoughts = attempt.thoughts;
    this.active = null;
  }

  private async run(attempt: Attempt, tools: RunTools, authority: string) {
    const command = [process.execPath, path.join(this.root, "src/agent/run.ts"), ...survivalArguments(attempt)];
    const env: NodeJS.ProcessEnv = { PATH: toolPath, GAMEHARNESS_DATA_DIR: this.dataDir, GAMEHARNESS_GUI_TELEMETRY: "1" };
    for (const key of ["HOME", "LANG", "JAVA_HOME", "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY",
      "http_proxy", "https_proxy", "no_proxy", "ALL_PROXY", "all_proxy", "SURVIVAL_AGENT_ARTIFACT_CAMPAIGN",
      "NODE_EXTRA_CA_CERTS", "SSL_CERT_FILE", "SSL_CERT_DIR", "TYPESAFE_API_KEY", "TYPESAFE_API_URL", "TYPESAFE_JEV_MODEL"])
      if (process.env[key] !== undefined) env[key] = process.env[key];
    // Fedora's xvfb-run exports XAUTHORITY to clients but does not pass -auth
    // to the server. Supply the same private file explicitly on both sides.
    const launch = tools.kind === "mac" ? command : [tools.wrapper, "-a", "-f", authority, "-s",
      `-screen 0 1280x720x24 -nolisten tcp -auth ${authority}`, ...command];
    // Keep the write end for the lifetime of this backend. An abrupt exit
    // closes it even if the detached runner has already been reparented.
    if (tools.kind === "mac") env.GAMEHARNESS_DESKTOP_OWNER_PIPE = "1";
    const child = spawn(launch[0]!, launch.slice(1), {
      cwd: this.root, env, detached: true, stdio: [tools.kind === "mac" ? "pipe" : "ignore", "pipe", "pipe"],
    });
    const wrapper = child.pid;
    const basename = new RegExp(`^\\d{4}-\\d{2}-\\d{2}T\\d{2}-\\d{2}-\\d{2}\\.\\d{3}Z-${attempt.goal}-[A-Za-z0-9]{6}$`);
    let exit: { code: number | null } | undefined;
    let startupStatus: string | undefined;
    const consume = (line: string) => {
      if (!attempt.view.run && path.dirname(line) === this.runs && basename.test(path.basename(line)))
        attempt.view.run = path.basename(line);
      startupStatus ??= startupFailure(line);
    };
    for (const stream of [child.stdout!, child.stderr!]) {
      let pending = "";
      stream.setEncoding("utf8");
      stream.on("data", (text: string) => {
        pending += text;
        let newline: number;
        while ((newline = pending.indexOf("\n")) >= 0) {
          consume(pending.slice(0, newline));
          pending = pending.slice(newline + 1);
        }
        if (pending.length > 64 * 1024) pending = "";
      });
    }
    child.on("error", () => { startupStatus ??= "Could not launch the local Minecraft runner."; });
    child.once("close", (code) => { exit = { code }; });
    let stopPublished = false;
    let xvfb: ReturnType<typeof readProcess>;
    while (!exit) {
      if (!attempt.display && wrapper !== undefined && child.exitCode === null && child.signalCode === null) {
        if (tools.kind === "mac") {
          // No X server wrapper on Darwin. Bind the stream and stop channel
          // to the direct child and its independently pinned run record.
          const source = await readOrdinaryLiveRun(path.dirname(this.runs), "primary").catch(() => null);
          if (source?.pid === wrapper && source.run === attempt.view.run && source.display === macDisplay) {
            attempt.display = { display: source.display, authority: source.authority, ffmpeg: tools.ffmpeg,
              live: () => child.exitCode === null && child.signalCode === null };
          }
        } else for (const pid of children(wrapper)) {
          const proc = readProcess(pid);
          if (!proc || proc.parent !== wrapper || proc.group !== wrapper) continue;
          const verified = await this.verifyDisplay(proc, argv(pid), tools, authority);
          if (verified) {
            xvfb = proc;
            attempt.display = verified;
            break;
          }
        }
      }
      if (attempt.stop.signal.aborted && !stopPublished && attempt.display?.live()) {
        // The private display binds the manager to its own run, even if the
        // run directory has not appeared in the wrapper's output.
        const run = await requestOperatorStop(path.dirname(this.runs), attempt.display).catch(() => null);
        if (run) {
          attempt.view.run = run;
          stopPublished = true;
        }
      }
      if (attempt.view.run) {
        await this.pollProgress(attempt);
        if (attempt.view.phase === "stopping") await attempt.video.close();
        await this.recordTimeline(attempt);
        await this.pollThoughts(attempt);
      }
      await delay(200);
    }
    attempt.display = null;
    await attempt.video.close();
    // xvfb-run sends TERM but does not wait for Xvfb. Await this exact display;
    // never signal a PID that no longer has the observed process identity.
    if (xvfb) {
      const isDisplay = () => readProcess(xvfb.pid)?.started === xvfb.started;
      for (let i = 0; i < 30 && isDisplay(); i++) await delay(50);
      if (isDisplay()) {
        cleanSignal(xvfb.pid, "SIGKILL");
        while (isDisplay()) await delay(50);
      }
    }
    if (attempt.view.run) {
      const run = path.join(this.runs, attempt.view.run);
      await this.pollThoughts(attempt);
      await this.pollProgress(attempt);
      await this.recordTimeline(attempt);
      const outcome = await readJson(path.join(run, "outcome.json"), 16 * 1024 * 1024);
      if (outcome?.schemaVersion === 1 && outcome.goal === attempt.goal && typeof outcome.status === "string") {
        if (outcome.finalStage === "playing") attempt.joined = true;
        const stop = await closedModelStop(this.runs, attempt.view.run, outcome.modelStop);
        if (stop) attempt.view.modelStop = stop;
        const strategyOutcome = applyClosedResult(attempt.view, outcome, attempt.strategy, exit.code);
        if (attempt.view.won) attempt.joined = true;
        const duration = outcome.durationMs;
        if (typeof duration === "number" && Number.isFinite(duration) && duration >= 0)
          attempt.view.elapsedMs = duration;
        if (attempt.reconnect && outcome.finalStage === "expedition_startup" && strategyOutcome === "provider_unavailable")
          return "The original model check failed. Check your network connection and account in Settings.";
        if (attempt.reconnect && outcome.finalStage === "world_copy" && outcome.status === "failed")
          return "Could not restore the world. Check the original account and saved files.";
        if ((outcome.finalStage === "expedition_startup" || outcome.finalStage === "macro_startup") &&
            strategyOutcome === "provider_unavailable" && attempt.view.model)
          return reasoningStartupFailure(attempt.view.model, attempt.view.reasoning);
        return outcome.status === "won" && !attempt.view.won ? "The agent’s goal could not be verified." : outcomeStatus(outcome);
      }
    }
    return startupStatus ?? "Minecraft did not report a closed agent outcome. Check the local Minecraft installation.";
  }

  private async pollProgress(attempt: Attempt) {
    if (!attempt.view.run) return;
    const dir = path.join(this.runs, attempt.view.run);
    agentVitals(attempt, await readJson(path.join(dir, "progress.json")));
    if (attempt.view.modelStop) return;
    const marker = await readJson(path.join(dir, MODEL_STOP), 1024, true);
    const stop = marker && savingModelStop(marker);
    if (stop) {
      const notice = modelStopNotice(stop);
      attempt.view.phase = "stopping";
      attempt.view.modelStop = stop;
      attempt.view.status = `${notice.title}. ${notice.detail}`;
    }
  }

  private async recordTimeline(attempt: Attempt) {
    if (!attempt.view.run || attempt.view.health === null || attempt.timelineFailed) return;
    try {
      const run = path.join(this.runs, attempt.view.run);
      if (attempt.timelineStart === null) {
        const declaration = await readJson(path.join(run, "declaration.json"));
        const start = typeof declaration?.startedAt === "string" ? Date.parse(declaration.startedAt) : NaN;
        if (!Number.isFinite(start)) return;
        attempt.timelineStart = start;
        const recording = declaration?.recording as { startUptimeNs?: unknown } | undefined;
        if (macOS && typeof recording?.startUptimeNs === "string" && /^\d{1,20}$/.test(recording.startUptimeNs))
          attempt.startUptimeNs = BigInt(recording.startUptimeNs);
        attempt.timeline = await open(path.join(run, "gui-timeline.jsonl"),
          constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600);
      }
      const point = replayPoint(attempt.view, 0);
      const key = JSON.stringify(point);
      if (key === attempt.timelineLast) return;
      attempt.timelineLast = key;
      point.atMs = Math.max(0, attempt.startUptimeNs === undefined ? Date.now() - attempt.timelineStart :
        Number((osMonotonicNs() - attempt.startUptimeNs) / 1_000_000n));
      await attempt.timeline!.write(`${JSON.stringify(point)}\n`);
    } catch {
      // Disable optional replay telemetry without interrupting gameplay or
      // unwinding supervision of the owned processes.
      attempt.timelineFailed = true;
    }
  }

  private async verifyDisplay(proc: NonNullable<ReturnType<typeof readProcess>>, args: string[],
    tools: { xvfb: string; ffmpeg: string }, authority: string): Promise<AgentDisplay | null> {
    const display = args[1];
    const number = display?.match(/^:([1-9]\d*)$/)?.[1];
    if (!number || !Number.isSafeInteger(Number(number)) || Number(number) < 90 ||
        !args.some((arg, index) => arg === "-auth" && args[index + 1] === authority) ||
        !args.some((arg, index) => arg === "-nolisten" && args[index + 1] === "tcp") ||
        args.some((arg, index) => arg === "-listen" && args[index + 1] === "tcp")) return null;
    try {
      if (readlinkSync(`/proc/${proc.pid}/exe`) !== tools.xvfb ||
          readFileSync(`/tmp/.X${number}-lock`, "utf8").trim() !== String(proc.pid) ||
          await realpath(authority) !== authority) return null;
      const auth = await stat(authority);
      if (!auth.isFile() || auth.uid !== process.getuid?.() || (auth.mode & 0o077) !== 0) return null;
      return { display: display!, authority, ffmpeg: tools.ffmpeg, live: () => readProcess(proc.pid)?.started === proc.started };
    } catch { return null; }
  }
}
