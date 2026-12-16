import { reclaimDesktopReservations } from "../agent/reservation-writers.ts";
import { execFile, spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { constants, readFileSync, readlinkSync } from "node:fs";
import { access, mkdtemp, open, realpath, rm, stat, type FileHandle } from "node:fs/promises";
import { homedir } from "node:os";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { promisify } from "node:util";
import { requestOperatorStop } from "../agent/operator-stop.ts";
import { LAN_EXIT_POLICIES, survivalModelIdentity, SURVIVAL_AGENT_GOALS, SURVIVAL_AGENT_STRATEGY_OUTCOMES,
  type LanExitDecision, type LanExitPolicy, type SurvivalThoughts, type SurvivalGoalChange, type SurvivalAgentGoal, type SurvivalAgentSnapshot, type SurvivalAgentStart } from "../shared/goals.ts";
import { privateJson } from "../minecraft/client.ts";
import { prepareAgentServerArtifact } from "../minecraft/server-artifact.ts";
import { MODEL_ACTOR_REBUILD } from "../minecraft/mod-artifact.ts";
import { bindLanHost } from "../minecraft/lan-host.ts";
import { LAN_GUEST_NAME, offlineUuid } from "../minecraft/local-profile.ts";
import { canonicalPlayerId, ExistingWorldFault, type ExistingWorld } from "../minecraft/existing-world.ts";
import { AgentVideo, type AgentDisplay } from "./video.ts";
import { ThoughtLog } from "./thoughts.ts";
import { inventory, machineResult, replayPoint, RunHistory, slots } from "./history.ts";
import { laneBusy } from "./readiness.ts";
import { startManagedLan, type ManagedLan } from "./managed-lan.ts";

const SYSTEM_PATH = "/usr/bin:/bin";
const IDLE: SurvivalAgentSnapshot = {
  phase: "idle", goal: null, strategy: null, model: null, strategyOutcome: null,
  status: "Ready to start Survival.",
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

type Attempt = SurvivalAgentStart & {
  began: number;
  stop: AbortController;
  worldStop: AbortController;
  goalCommand?: string;
  answer?: (decision: LanExitDecision) => void;
  done: Promise<void>;
  view: SurvivalAgentSnapshot;
  display: AgentDisplay | null;
  video: AgentVideo;
  thoughts: ThoughtLog | null;
  timeline: FileHandle | null;
  timelineStart: number | null;
  timelineLast: string | null;
  timelineFailed: boolean;
};

type LaunchTools = { wrapper: string; xvfb: string; ffmpeg: string; java: string };
type Segment = {
  port?: number; profile?: string;
  shutdown?: AbortSignal;
  hostDeparture?: AbortSignal;
  watch?: () => Promise<boolean>;
  binding?: { folder: string; identity: string };
};
type SegmentResult = { status: string; outcome?: Record<string, unknown>; played: boolean; hostLeft: boolean };

async function readJson(file: string, maxBytes = 64 * 1024): Promise<Record<string, unknown> | null> {
  try {
    const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    try {
      const info = await handle.stat();
      if (!info.isFile() || info.size > maxBytes || info.uid !== process.getuid?.()) return null;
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

function agentVitals(view: SurvivalAgentSnapshot, progress: Record<string, unknown> | null) {
  if (progress?.goal !== view.goal || typeof progress.tick !== "number" || !Number.isSafeInteger(progress.tick) ||
      progress.tick < 1) return;
  if (progress.goalRevision === 0 && view.goalRevision === undefined) view.goalRevision = 0;
  const { health, food, deaths, status } = progress;
  if (typeof deaths === "number" && Number.isSafeInteger(deaths) && deaths >= 0)
    view.deaths = deaths;
  view.health = typeof health === "number" && Number.isFinite(health) && health >= 0 && health <= 20 ? health : null;
  view.slots = slots(progress.slots);
  view.craftingSlots = slots(progress.craftingSlots, 5);
  view.inventory = inventory(progress.inventory);
  view.food = typeof food === "number" && Number.isInteger(food) && food >= 0 && food <= 20 ? food : null;
  if (view.phase === "stopping" || view.phase === "handoff") return;
  if (progress.won === true) {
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
export function projectSurvivalResult(outcome: Record<string, unknown>, requested: SurvivalAgentStart["strategy"],
    exitCode: number | null, selectedModel: string | null) {
  const recorded = outcome.strategy as { model?: unknown } | null;
  if (requested === "model" && (!selectedModel || recorded?.model !== selectedModel))
    return { strategyOutcome: null, won: false, local: false };
  const strategyOutcome = requested === "model" ? modelOutcome(outcome) : null;
  const strategy = outcome.strategy as { strategy?: unknown; control?: unknown; model?: unknown } | null;
  const local = strategy?.control === "local" && strategy.strategy === "model" && typeof strategy.model === "string" && strategy.model.includes("/");
  const won = exitCode === 0 && outcome.status === "won" && (outcome.verification as { verified?: unknown } | null)?.verified === true &&
    (requested === "deterministic" || local);
  return { strategyOutcome, won, local };
}

export function recordedLanRequests(model: string | null, outcome: Record<string, unknown> | undefined) {
  const strategy = outcome?.strategy as Record<string, unknown> | undefined;
  const used = strategy?.requests;
  if (!model || strategy?.model !== model || strategy?.drain !== "closed" || typeof used !== "number" ||
      !Number.isSafeInteger(used) || used < 0) return null;
  return used;
}

export async function decideLanExit(policy: LanExitPolicy, signal: AbortSignal, ask: () => Promise<LanExitDecision | null>,
    remember: (choice: LanExitDecision["choice"]) => Promise<void>) {
  if (signal.aborted || policy === "end") return { proceed: false, policy };
  if (policy === "continue") return { proceed: true, policy };
  const decision = await ask();
  if (!decision || signal.aborted) return { proceed: false, policy };
  if (decision.remember) await remember(decision.choice);
  return { proceed: decision.choice === "continue" && !signal.aborted, policy: decision.remember ? decision.choice : policy };
}

function outcomeStatus(outcome: Record<string, unknown>, guest = false) {
  if ((outcome.progress as { goalAlreadyCarried?: boolean } | null)?.goalAlreadyCarried === true)
    return "The agent already had this item at the start. Choose another goal.";
  switch (outcome.status) {
    case "won": return "Goal reached and verified.";
    case "player_task_completed": return "Completed the player’s chat request and stopped.";
    case "goal_reported": return "The agent reported reaching its goal in the LAN world.";
    case "died": return "The agent died before reaching the goal.";
    case "interrupted": return outcome.claimScope === "local-lan" ? "Agent disconnected from the LAN world." : "Agent stopped.";
    case "wall_limit": return "The run reached its time limit.";
    case "startup_limit": return guest ?
      "The guest could not join. Check the LAN port and that the open Survival world accepts local guests." : outcome.claimScope === "local-lan" ?
      "The agent could not join the LAN world. Check the port, Survival mode and that you are using different Minecraft profiles." :
      "Minecraft did not start in time. Check the installation and try again.";
    case "heartbeat_lost": return "Minecraft stopped reporting progress.";
    case "stalled": return "The agent could not continue.";
    case "goal_stalled": return "The agent reached no new goal milestone for five minutes.";
    case "storage_limit":
    case "recording_limit": return "The run reached its recording or storage limit.";
    case "server_exit": return "The local Minecraft server exited unexpectedly. Check Java 21 and try again.";
    case "client_exit": return "The Minecraft client exited unexpectedly. Check Minecraft 1.21.4 and try again.";
    case "recorder_exit": return "The screen recorder exited unexpectedly. Check FFmpeg with x11grab and libx264.";
    case "unverified": return "The agent’s goal could not be verified.";
    default:
      if (outcome.finalStage === "lan_connect") return "Open the Minecraft world to LAN and check its port.";
      if (outcome.reason === MODEL_ACTOR_REBUILD) return MODEL_ACTOR_REBUILD;
      if (outcome.reason === "The official Launcher Minecraft session is unavailable. Sign in and launch Minecraft 1.21.4 with the official Launcher.")
        return LAUNCHER_REQUIRED;
      if (outcome.finalStage === "client_session_check")
        return "Minecraft could not verify the official Launcher session. Check the connection to Minecraft services.";
      if (outcome.finalStage === "client_dependencies")
        return "Minecraft client dependencies could not be prepared. Check the installation and Fabric download access.";
      if (guest && outcome.finalStage === "client_startup") return "Could not launch the guest. Check the Minecraft 1.21.4 installation.";
      return outcome.finalStage === "client_startup" ?
        "Minecraft could not launch. Check the official Launcher installation and Fabric download access." :
        "Minecraft Survival Agent could not finish the run.";
  }
}

export function startupFailure(line: string) {
  if (/^The survival lane (?:already has an active run|is locked without a shared reservation)\b/.test(line)) return LANE_BUSY;
  if (/^The previous (?:survival|diagnostic) run left an unreleased reservation\b/.test(line))
    return "A previous agent run did not confirm cleanup. Resolve that local run before starting another.";
  if (line.startsWith("Insufficient storage:"))
    return "There is not enough disk space for a new agent run. Free space and try again.";
  if (line === MODEL_ACTOR_REBUILD) return MODEL_ACTOR_REBUILD;
  if (line === "Existing explicit Minecraft 1.21.4 EULA consent is required.") return EULA_REQUIRED;
  if (line === "Close the selected Minecraft world before running the agent." ||
      line === "The selected world must be a Minecraft Java 1.21.4 save." ||
      line === "The selected world must use Survival mode without hardcore." ||
      line === "Select the world with a path that has no parent (..) components." ||
      line === "Could not access the selected Minecraft world." ||
      line === "Could not find the selected Minecraft world.") return line;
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
    if (!run || attempt.strategy !== "model") return;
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

  async start({ goal, strategy, model, continueFrom, worldPath, lanPort, lanGuest, lanHandoff }: SurvivalAgentStart): Promise<SurvivalAgentSnapshot> {
    await reclaimDesktopReservations(this.root).catch(() => {});
    if (this.closed) throw new AgentRequestFault(503, "unavailable", "Minecraft Survival Agent is shutting down.");
    if (this.active) throw new AgentRequestFault(409, "busy", this.active.view.phase === "hosting" ?
      "Save and close the shared world before starting another run." : "Stop the current agent run first.");
    if (continueFrom && (worldPath || lanPort))
      throw new AgentRequestFault(400, "invalid_source", "Choose one world source.");
    let identity: string | null = null;
    if (strategy === "model") {
      try { identity = survivalModelIdentity(model!); }
      catch { throw new AgentRequestFault(400, "model_required", "Select a configured model before starting model strategy."); }
    } else if (model !== undefined) {
      throw new AgentRequestFault(400, "unexpected_model", "Model-free play does not accept a model selection.");
    }
    if (lanGuest && !lanPort) throw new AgentRequestFault(400, "invalid_guest", "A local guest needs a LAN port.");
    this.assertOrdinaryLaneAvailable();
    const attempt: Attempt = {
      goal, strategy, continueFrom, worldPath, lanPort, lanGuest, lanHandoff, ...(model ? { model: { ...model } } : {}),
      began: performance.now(), stop: new AbortController(), worldStop: new AbortController(), done: Promise.resolve(),
      view: { ...IDLE, goal, strategy, model: identity,
        ...(lanPort ? { lan: true } : {}), continuedFrom: continueFrom ?? null, phase: "starting", status: "Checking Minecraft prerequisites." },
      display: null, video: new AgentVideo(), thoughts: null, timeline: null, timelineStart: null, timelineLast: null, timelineFailed: false,
    };
    this.active = attempt;
    attempt.done = this.execute(attempt);
    return this.snapshot();
  }

  async changeGoal({ run, goal, revision }: SurvivalGoalChange): Promise<SurvivalAgentSnapshot> {
    const attempt = this.active;
    if (!attempt || attempt.view.phase !== "playing" || attempt.view.run !== run || !attempt.display?.live() ||
        attempt.stop.signal.aborted || attempt.view.goalRevision !== revision)
      throw new AgentRequestFault(409, "stale_goal", "Check the current run and goal before changing it.");
    if (attempt.view.pendingGoal !== undefined) {
      if (attempt.view.pendingGoal === goal) return this.snapshot();
      throw new AgentRequestFault(409, "goal_pending", "The agent is applying a goal change.");
    }
    if (attempt.goal === goal) return this.snapshot();
    delete attempt.view.goalNotice;
    attempt.view.pendingGoal = goal;
    const commandId = randomUUID();
    attempt.goalCommand = commandId;
    try {
      await privateJson(path.join(this.runs, run, "goal-request.json"), { run, goal, revision: revision + 1, commandId });
    } catch {
      delete attempt.goalCommand;
      delete attempt.view.pendingGoal;
      throw new AgentRequestFault(500, "goal_unavailable", "Could not send the new goal to the agent.");
    }
    return this.snapshot();
  }

  stop(): SurvivalAgentSnapshot {
    if (this.active && this.active.view.phase !== "hosting" && !this.active.stop.signal.aborted) {
      this.active.view.phase = "stopping";
      this.active.view.status = this.active.lanPort ? "Disconnecting the agent from the LAN world." :
        "Stopping the agent and saving the world.";
      this.active.stop.abort();
    }
    return this.snapshot();
  }

  answerHostChoice(decision: LanExitDecision): SurvivalAgentSnapshot {
    const attempt = this.active;
    if (!attempt?.answer || attempt.view.hostChoice !== decision.id)
      throw new AgentRequestFault(409, "stale_choice", "This LAN host choice is no longer active.");
    const settle = attempt.answer;
    attempt.answer = undefined;
    delete attempt.view.hostChoice;
    settle(decision);
    return this.snapshot();
  }

  finishWorld(port: number): SurvivalAgentSnapshot {
    const attempt = this.active;
    if (!attempt || attempt.view.worldPort !== port)
      throw new AgentRequestFault(409, "no_world", "This shared world is no longer running.");
    attempt.worldStop.abort();
    attempt.stop.abort();
    attempt.view.phase = "stopping";
    attempt.view.status = "Saving and closing the shared world.";
    return this.snapshot();
  }

  async close(): Promise<void> {
    this.closed = true;
    this.active?.worldStop.abort();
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

  private async prerequisites(attempt: Attempt) {
    if (attempt.continueFrom && !await new RunHistory(this.root).canContinue(attempt.continueFrom, attempt.goal))
      throw new AgentLaunchFault("This world is not eligible for clean continuation with the selected goal.");
    const tools = Object.fromEntries(["xvfb-run", "Xvfb", "xauth", "ffmpeg"].map((name) =>
      [name, Bun.which(name, { PATH: SYSTEM_PATH })]));
    if (!tools["xvfb-run"] || !tools.Xvfb || !tools.xauth || !tools.ffmpeg)
      throw new AgentLaunchFault("Install Xvfb, xauth and FFmpeg with x11grab and libx264, then try again.");
    if (!attempt.lanPort) await this.requireServerConsent();
    if (!await isReadable(path.join(this.root, "mod/build/libs/survival-agent-1.0.jar")))
      throw new AgentLaunchFault(attempt.strategy === "model" ? MODEL_ACTOR_REBUILD :
        "Build GameHarness with bun run build to install the Minecraft Survival Agent mod, then try again.");
    const version = path.join(homedir(), ".minecraft/versions/1.21.4/1.21.4");
    if (!await isReadable(`${version}.jar`) || !await isReadable(`${version}.json`))
      throw new AgentLaunchFault(attempt.lanGuest
        ? "Install Minecraft Java 1.21.4 on the computer running the agent and launch it once."
        : LAUNCHER_REQUIRED);
    const java21 = "/usr/lib/jvm/java-21-openjdk-amd64/bin/java";
    const java = process.env.JAVA_HOME ? path.resolve(process.env.JAVA_HOME, "bin/java") :
      (await isReadable(java21) ? java21 : Bun.which("java", { PATH: SYSTEM_PATH }) ?? "java");
    const installed = await inspect(java, ["-version"], { timeout: 5000, signal: attempt.stop.signal, maxBuffer: 8192 })
      .then(({ stdout, stderr }) => /\bversion "21(?:[."])/.test(`${stdout}\n${stderr}`), () => false);
    if (!installed) throw new AgentLaunchFault("Install Java 21 or set JAVA_HOME to its installation, then restart GameHarness.");
    attempt.stop.signal.throwIfAborted();
    if (!attempt.lanPort) {
      attempt.view.status = "Preparing the vanilla Minecraft server.";
      await prepareAgentServerArtifact(this.root, attempt.stop.signal).catch(() => {
        throw new AgentLaunchFault("Could not prepare the verified Minecraft server file. Check download access and disk space.");
      });
    }
    return { wrapper: tools["xvfb-run"], xvfb: await realpath(tools.Xvfb), ffmpeg: tools.ffmpeg, java };
  }

  private async requireServerConsent() {
    const directories = new Set([this.dataDir, path.join(this.root, "local/runtime")]);
    const consents = await Promise.all([...directories].map(directory => readJson(path.join(directory, "provisioning-consent.json"))));
    if (!consents.some(consent => consent?.eulaAccepted === true && consent.minecraftVersion === "1.21.4" &&
        consent.eulaUrl === "https://www.minecraft.net/en-us/eula")) throw new AgentLaunchFault(EULA_REQUIRED);
  }

  private async execute(attempt: Attempt) {
    let temporary: string | undefined;
    let status: string;
    try {
      const tools = await this.prerequisites(attempt);
      attempt.stop.signal.throwIfAborted();
      temporary = await mkdtemp("/tmp/gameharness-survival-agent-");
      const authority = path.join(temporary, "Xauthority");
      await (await open(authority, "wx", 0o600)).close();
      attempt.stop.signal.throwIfAborted();
      attempt.view.status = attempt.lanPort ? "Connecting to the local LAN world." :
        attempt.worldPath ? "Starting Minecraft in a copy of the selected world." :
        attempt.continueFrom ? "Loading the saved Survival world." : "Starting Minecraft in a fresh Normal Survival world.";
      status = attempt.lanPort && attempt.lanHandoff ? await this.playSharedWorld(attempt, tools, authority) :
        (await this.run(attempt, tools, authority)).status;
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
    delete attempt.view.pendingGoal;
    const canContinue = attempt.view.run ? await new RunHistory(this.root).canContinue(attempt.view.run) : false;
    this.last = { ...this.snapshot(), ...(attempt.view.elapsedMs > 0 ? { elapsedMs: attempt.view.elapsedMs } : {}),
      phase: "ended", status, canContinue, result: attempt.view.result ?? "unknown" };
    this.lastThoughts = attempt.thoughts;
    this.active = null;
  }

  private async hostChoice(attempt: Attempt, policy: LanExitPolicy, settings: string, signal: AbortSignal) {
    return decideLanExit(policy, signal, () => this.promptHostChoice(attempt, signal), choice => privateJson(settings, { policy: choice }));
  }

  private async promptHostChoice(attempt: Attempt, signal: AbortSignal) {
    const choice = Promise.withResolvers<LanExitDecision | null>();
    const cancel = () => choice.resolve(null);
    attempt.view.phase = "awaiting_host_choice";
    attempt.view.status = "The host left. Continue playing without them?";
    attempt.view.hostChoice = randomUUID();
    attempt.answer = choice.resolve;
    signal.addEventListener("abort", cancel, { once: true });
    try {
      if (signal.aborted) cancel();
      return await choice.promise;
    } finally {
      signal.removeEventListener("abort", cancel);
      attempt.answer = undefined;
      delete attempt.view.hostChoice;
    }
  }

  private async playSharedWorld(attempt: Attempt, tools: LaunchTools, authority: string) {
    const config = attempt.lanHandoff!;
    let host: Awaited<ReturnType<typeof bindLanHost>>;
    try { host = await bindLanHost(config.folder, attempt.lanPort!, attempt.stop.signal); }
    catch {
      attempt.stop.signal.throwIfAborted();
      return "The selected save could not be linked to this LAN session. Check its folder and port.";
    }
    // A prior choice for an online server does not authorize name-based guest hosting.
    const scope = attempt.lanGuest ? "guest\0" + host.folder : host.folder;
    const settings = path.join(this.dataDir, "lan-world-prefs", `${createHash("sha256").update(scope).digest("hex")}.json`);
    let selected: ExistingWorld | undefined;
    let managed: ManagedLan | undefined;
    let status = "The agent stopped.";
    const signal = AbortSignal.any([attempt.stop.signal, attempt.worldStop.signal]);
    const usageConfirmed = (outcome: Record<string, unknown> | undefined) =>
      attempt.strategy !== "model" || recordedLanRequests(attempt.view.model, outcome) !== null;
    const canResume = (result: SegmentResult) => {
      const terminal = result.outcome?.status;
      return result.outcome?.drained === true &&
        (result.hostLeft && terminal === "interrupted" &&
          (result.outcome.operatorStop as { source?: string } | undefined)?.source === "handoff" ||
          (terminal === "client_exit" || terminal === "heartbeat_lost") && !result.outcome.operatorStop) &&
        (result.outcome.progress as { won?: boolean } | undefined)?.won !== true &&
        (result.outcome.progress as { playerTaskStop?: boolean } | undefined)?.playerTaskStop !== true;
    };
    try {
      const localHost = attempt.lanGuest ? await host.hostName() : undefined;
      if (attempt.lanGuest && (!localHost || localHost.toLowerCase() === LAN_GUEST_NAME.toLowerCase()))
        return "Could not identify a distinct singleplayer host. Check the LAN port and reopen the world under your own name.";
      const remembered = (await readJson(settings))?.policy;
      let policy = config.policy ?? LAN_EXIT_POLICIES.find(value => value === remembered) ?? "ask";
      if (policy !== "end") await this.requireServerConsent();
      if (config.remember && config.policy) await privateJson(settings, { policy });
      if (signal.aborted) return "The shared run ended before the agent could start.";
      attempt.view.lanNotice = policy === "end" ? "The agent will stop when you leave." :
        policy === "ask" ? "GameHarness will ask before continuing when you leave." :
        "The agent will continue after Minecraft saves your world.";
      let nextCheck = 0;
      let observedHost: Awaited<ReturnType<typeof host.observe>> = "open";
      const first = await this.run(attempt, tools, authority, { binding: { folder: host.folder, identity: host.identity }, watch: async () => {
        if (performance.now() < nextCheck) return false;
        nextCheck = performance.now() + 500;
        observedHost = await host.observe();
        return observedHost !== "open";
      } });
      status = first.status;
      if (signal.aborted || !first.played || !canResume(first)) return status;
      observedHost = await host.observe();
      if (observedHost === "open") return `${status} The LAN host is still running.`;
      if (!usageConfirmed(first.outcome)) return "The prior run's model usage could not be confirmed. The shared run ended.";

      attempt.view.phase = "handoff";
      attempt.view.status = "Waiting for Minecraft to finish saving the original world.";
      const saveWait = AbortSignal.any([signal, AbortSignal.timeout(60_000)]);
      while (!saveWait.aborted && !selected) {
        if (await host.observe() === "saved") selected = await host.acquire(saveWait).catch(() => undefined);
        if (!selected) await delay(250, undefined, { signal: saveWait }).catch(() => {});
      }
      if (!selected) return signal.aborted ? "The shared run ended while waiting for the host save." :
        "The host's final save or exclusive world access could not be confirmed.";
      const decision = await this.hostChoice(attempt, policy, settings, signal);
      policy = decision.policy;
      if (!decision.proceed) return "The agent stopped after the host saved the world.";

      const profile = attempt.view.run && await readJson(path.join(this.runs, attempt.view.run, "lan-profile.json"));
      const joined = attempt.view.run && await readJson(path.join(this.runs, attempt.view.run, "joined-player.json"), 1024);
      if (!profile || !joined || joined.run !== attempt.view.run || joined.id !== profile.id ||
          typeof profile.id !== "string" || canonicalPlayerId(profile.id) !== profile.id ||
          typeof profile.name !== "string" || !/^[A-Za-z0-9_]{1,16}$/.test(profile.name) ||
          (attempt.lanGuest ? profile.authentication !== "local-lan-guest" || profile.name !== LAN_GUEST_NAME ||
              profile.id !== offlineUuid(LAN_GUEST_NAME) : profile.authentication !== undefined))
        return "The agent's identity did not match the connected LAN player. Continuation is unavailable.";
      if (attempt.lanGuest && (selected.settings.gameType !== 0 || selected.settings.hardcore))
        return "The selected world must use Survival mode without hardcore.";
      attempt.view.phase = "handoff";
      attempt.view.status = "Starting a shared server from the host's final save.";
      await this.requireServerConsent();
      await prepareAgentServerArtifact(this.root, signal);
      managed = await startManagedLan(this.root, selected, { id: profile.id, name: profile.name }, tools.java, signal, localHost);
      const shared = managed;
      const managedSignal = AbortSignal.any([signal, shared.shutdown]);
      let hostDeparture = shared.hostDeparture;
      attempt.view.worldPort = shared.port;
      delete attempt.view.lanNotice;

      while (!managedSignal.aborted) {
        if (hostDeparture.aborted) {
          const next = await this.hostChoice(attempt, policy, settings, managedSignal);
          policy = next.policy;
          if (!next.proceed) { status = "The agent stopped after the host left."; break; }
          hostDeparture = shared.hostDeparture;
        }
        if (managedSignal.aborted) { status = "The shared run ended before reconnecting."; break; }
        if (!shared.saveHealthy()) { status = "The shared server could not save the world. Reconnection stopped."; break; }
        await attempt.timeline?.close().catch(() => { /* A replay failure cannot stop a reconnect. */ });
        if (managedSignal.aborted || !shared.saveHealthy()) break;
        attempt.timeline = null;
        attempt.timelineStart = null;
        attempt.timelineLast = null;
        attempt.timelineFailed = false;
        attempt.thoughts = null;
        attempt.began = performance.now();
        attempt.view = { ...IDLE, phase: "starting", goal: attempt.goal, strategy: attempt.strategy,
          model: attempt.view.model, lan: true, worldPort: shared.port };
        attempt.view.status = "Reconnecting the agent to the shared world.";
        const segment = await this.run(attempt, tools, authority, {
          port: shared.port, profile: attempt.lanGuest ? undefined : profile.id,
          shutdown: shared.shutdown, hostDeparture,
        });
        status = segment.status;
        if (managedSignal.aborted || !hostDeparture.aborted || !canResume(segment) || !shared.saveHealthy()) break;
        if (!usageConfirmed(segment.outcome)) { status = "The prior run's model usage could not be confirmed."; break; }

      }

      const hosting = AbortSignal.any([attempt.worldStop.signal, shared.shutdown]);
      while (!hosting.aborted && shared.saveHealthy()) {
        const present = await shared.hostPresent();
        if (present === false || hosting.aborted) break;
        attempt.view.phase = "hosting";
        attempt.view.status = "The agent stopped. The shared world remains open.";
        await delay(500, undefined, { signal: hosting }).catch(() => {});
      }
    } catch (error) {
      status = error instanceof AgentLaunchFault || error instanceof ExistingWorldFault ? error.message :
        signal.aborted ? "The shared run stopped." :
        "Could not continue in the host's saved world. The original save and any working copy are retained.";
    } finally {
      try {
        if (managed) {
          if (managed.shutdown.aborted && managed.shutdown.reason instanceof Error) status = managed.shutdown.reason.message;
          attempt.view.phase = "stopping";
          attempt.view.status = "Saving and closing the shared world.";
          const saved = await managed.close().catch(() => false);
          status += saved ? " Changes saved to the original world." : " Could not confirm the shared save. The working copy is retained.";
          delete attempt.view.worldPort;
        }
      } finally {
        try { await selected?.close(); }
        finally { await host.close(); }
      }
    }
    return status;
  }

  private async updateProgress(attempt: Attempt, run: string) {
    const view = attempt.view;
    const dir = path.join(this.runs, run);
    const progress = await readJson(path.join(dir, "progress.json"));
    if (view.pendingGoal && view.goalRevision !== undefined && attempt.goalCommand) {
      const rejected = await readJson(path.join(dir, "goal-rejected.json"), 1024);
      if (rejected?.run === run && rejected.commandId === attempt.goalCommand && rejected.goal === view.pendingGoal &&
          rejected.revision === view.goalRevision + 1 && rejected.reason === "already_carried") {
        delete view.pendingGoal;
        delete attempt.goalCommand;
        view.goalNotice = "The agent already had that item at the start. Choose a different goal.";
      }
    }
    if (view.goalRevision !== undefined && progress?.goalRevision === view.goalRevision + 1) {
      const ack = await readJson(path.join(dir, "active-goal.json"));
      const next = SURVIVAL_AGENT_GOALS.find(goal => goal === progress.goal);
      if (next && ack?.run === run && ack.goal === next && ack.revision === progress.goalRevision) {
        attempt.goal = view.goal = next;
        view.goalRevision++;
        delete attempt.goalCommand;
        delete view.goalNotice;
        delete view.pendingGoal;
      }
    }
    agentVitals(view, progress);
  }

  private async run(attempt: Attempt, tools: LaunchTools, authority: string, segment: Segment = {}): Promise<SegmentResult> {
    delete attempt.view.goalRevision;
    delete attempt.view.goalNotice;
    delete attempt.goalCommand;
    delete attempt.view.pendingGoal;
    if (segment.watch && await segment.watch())
      return { status: "The selected LAN session ended before connection.", played: false, hostLeft: true };
    const command = [process.execPath, path.join(this.root, "src/agent/run.ts")];
    if (attempt.strategy === "model") command.push("--strategy", "model", "--model", survivalModelIdentity(attempt.model!));
    command.push(attempt.goal);
    if (attempt.worldPath) command.push("--world", attempt.worldPath);
    const port = segment.port ?? attempt.lanPort;
    if (port) command.push("--lan-port", String(port));
    if (attempt.lanGuest) command.push("--lan-guest");
    if (attempt.continueFrom) command.push("--continue-from", attempt.continueFrom);
    const env: NodeJS.ProcessEnv = { PATH: SYSTEM_PATH, GAMEHARNESS_DATA_DIR: this.dataDir, GAMEHARNESS_GUI_TELEMETRY: "1" };
    if (segment.profile) env.GAMEHARNESS_LAN_PROFILE_ID = segment.profile;
    if (segment.binding) env.GAMEHARNESS_LAN_BINDING = JSON.stringify(segment.binding);
    for (const key of ["HOME", "LANG", "JAVA_HOME", "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY",
      "http_proxy", "https_proxy", "no_proxy", "ALL_PROXY", "all_proxy", "SURVIVAL_AGENT_ARTIFACT_CAMPAIGN"])
      if (process.env[key] !== undefined) env[key] = process.env[key];
    if (attempt.strategy === "model") {
      for (const key of ["NODE_EXTRA_CA_CERTS", "SSL_CERT_FILE", "SSL_CERT_DIR",
        "TYPESAFE_API_KEY", "TYPESAFE_API_URL", "TYPESAFE_JEV_MODEL"])
        if (process.env[key] !== undefined) env[key] = process.env[key];
    }
    // Fedora's xvfb-run exports XAUTHORITY to clients but does not pass -auth
    // to the server. Supply the same private file explicitly on both sides.
    const child = spawn(tools.wrapper, ["-a", "-f", authority, "-s", `-screen 0 1280x720x24 -nolisten tcp -auth ${authority}`, ...command], {
      cwd: this.root, env, detached: true, stdio: ["ignore", "pipe", "pipe"],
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
    for (const stream of [child.stdout, child.stderr]) {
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
    child.on("error", () => { startupStatus ??= "Could not launch the local Xvfb display."; });
    child.once("close", (code) => { exit = { code }; });
    let stopPublished = false;
    let played = false;
    let hostLeft = false;
    let bindingFailed = false;
    let xvfb: ReturnType<typeof readProcess>;
    const wake = AbortSignal.any([attempt.stop.signal, segment.shutdown, segment.hostDeparture]
      .filter((signal): signal is AbortSignal => signal !== undefined));
    while (!exit) {
      if (!attempt.display && wrapper !== undefined && child.exitCode === null && child.signalCode === null) {
        for (const pid of children(wrapper)) {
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
      if (attempt.view.run) {
        await this.updateProgress(attempt, attempt.view.run);
        played ||= attempt.view.phase === "playing";
        if (attempt.view.phase === "stopping") await attempt.video.close();
        await this.recordTimeline(attempt);
        await this.pollThoughts(attempt);
      }
      if (!hostLeft && !attempt.stop.signal.aborted && !segment.shutdown?.aborted &&
          (segment.hostDeparture?.aborted || segment.watch && await segment.watch().catch(() => {
            bindingFailed = true;
            return true;
          }))) {
        hostLeft = true;
        attempt.view.phase = "handoff";
        attempt.view.status = "Disconnecting the agent while checking the shared world.";
      }
      if ((wake.aborted || hostLeft) && !stopPublished && attempt.display?.live()) {
        // The private display binds the manager to its own run, even if the
        // run directory has not appeared in the wrapper's output.
        const run = await requestOperatorStop(path.dirname(this.runs), attempt.display, hostLeft && !bindingFailed && !attempt.stop.signal.aborted ? "handoff" : "operator").catch(() => null);
        if (run) {
          attempt.view.run = run;
          stopPublished = true;
        }
      }
      await delay(200, undefined, { signal: wake.aborted ? undefined : wake }).catch(() => {});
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
    if (bindingFailed) return { status: "The LAN world changed or its ownership could not be confirmed. The agent disconnected.", played, hostLeft: false };
    if (attempt.view.run) {
      const run = path.join(this.runs, attempt.view.run);
      await this.pollThoughts(attempt);
      await this.updateProgress(attempt, attempt.view.run);
      await this.recordTimeline(attempt);
      const outcome = await readJson(path.join(run, "outcome.json"), 16 * 1024 * 1024);
      if (outcome?.schemaVersion === 1 && outcome.goal === attempt.goal && typeof outcome.status === "string") {
        const { strategyOutcome, won } = projectSurvivalResult(outcome, attempt.strategy, exit.code, attempt.view.model);
        attempt.view.strategyOutcome = strategyOutcome;
        attempt.view.result = machineResult(outcome);
        attempt.view.won = attempt.view.result === "unknown" ? null : won;
        if (attempt.view.result === "won" && !won) attempt.view.result = "unverified";
        const duration = outcome.durationMs;
        if (typeof duration === "number" && Number.isFinite(duration) && duration >= 0)
          attempt.view.elapsedMs = duration;
        if (outcome.finalStage === "macro_startup" && strategyOutcome === "provider_unavailable")
          return { status: `Could not start model strategy. Check the connected account and selected model ${attempt.view.model}.`, outcome, played, hostLeft };
        const saved = outcome.existingWorld as { published?: unknown; error?: unknown } | undefined;
        if (saved?.error) return { status: "Could not confirm saving changes to the selected world. The run copy is retained.", outcome, played, hostLeft };
        const status = outcome.status === "won" && !won ? "The agent’s goal could not be verified." : outcomeStatus(outcome, attempt.lanGuest);
        return { status: saved?.published ? `${status} Changes saved to the selected world.` : status, outcome, played, hostLeft };
      }
    }
    return { status: startupStatus ?? "Minecraft did not report a closed agent outcome. Check Xvfb and the local Minecraft installation.", played, hostLeft };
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
        attempt.timeline = await open(path.join(run, "gui-timeline.jsonl"),
          constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600);
      }
      const point = replayPoint(attempt.view, 0);
      const key = JSON.stringify(point);
      if (key === attempt.timelineLast) return;
      attempt.timelineLast = key;
      point.atMs = Math.max(0, Date.now() - attempt.timelineStart);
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
