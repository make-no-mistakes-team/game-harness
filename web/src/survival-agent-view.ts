import { LAN_EXIT_POLICIES, SURVIVAL_AGENT_GOALS, SURVIVAL_AGENT_STRATEGIES, type SurvivalAgentGoal,
  type SurvivalAgentSnapshot, type SurvivalAgentStart } from "../../src/shared/goals.ts";
import type { AuthState } from "../../src/shared/auth-types.ts";
import { answerLanHost, ApiError, changeSurvivalGoal, closeSharedWorld, fetchSurvivalAgent, startSurvivalAgent, stopSurvivalAgent } from "./api.ts";

const goalNames: Record<SurvivalAgentGoal, string> = {
  wooden_pickaxe: "Wooden pickaxe", stone_pickaxe: "Stone pickaxe", iron_pickaxe: "Iron pickaxe",
  diamond: "Diamond", diamond_pickaxe: "Diamond pickaxe", nether_portal: "Nether portal",
};

const strategyOutcomeLabels: Record<NonNullable<SurvivalAgentSnapshot["strategyOutcome"]>, string> = {
  strategy_applied: "The player used a strategy suggested by the model.",
  no_advice_applied: "No model strategy was applied.",
  provider_unavailable: "The model was unavailable.",
};

type VideoState = "waiting" | "live" | "lost";
type Workspace = {
  el<T extends HTMLElement = HTMLElement>(id: string): T;
  text(id: string, value: string): void;
  errorText(id: string, value: string | null): void;
  openSettings(): void;
  closeSettings(): void;
  updateControls(): void;
};

function phaseLabel(s: SurvivalAgentSnapshot): string {
  switch (s.phase) {
    case "idle": return "No agent running";
    case "starting": return s.lan ? "Joining LAN world" : "Preparing agent world";
    case "playing": return "Agent playing";
    case "stopping": return "Stopping agent";
    case "handoff": return "Transferring world";
    case "awaiting_host_choice": return "Waiting for your choice";
    case "hosting": return "Shared world open";
    case "ended": return s.won === true ? "Goal verified" : s.lan || s.strategy === "model" ? "Run ended" : "Goal not verified";
  }
}

// A native multipart <img> can retain the last JPEG after EOF. Read the
// authenticated parts so EOF, a hung capture, or a run change removes it.
async function readAgentFrames(run: string, signal: AbortSignal, frame: (parts: BlobPart[]) => void) {
  const response = await fetch(`/v1/survival-agent/video?run=${encodeURIComponent(run)}`, {
    credentials: "same-origin", mode: "same-origin", redirect: "error", cache: "no-store", signal,
  });
  const type = response.headers.get("Content-Type") ?? "";
  const boundary = /;\s*boundary=(?:"([^"]+)"|([^\s;]+))/i.exec(type);
  if (!response.ok || !response.body || !/^multipart\/x-mixed-replace\b/i.test(type) || !boundary)
    throw new Error("Agent video is unavailable.");
  const marker = `--${boundary[1] ?? boundary[2]}\r\n`;
  const reader = response.body.getReader();
  const header = new Uint8Array(1024), decoder = new TextDecoder();
  let headerBytes = 0, remaining = 0, parts: BlobPart[] = [];
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) throw new Error("The agent video stream closed.");
      let pos = 0;
      while (pos < value.length) {
        if (!remaining) {
          if (headerBytes === header.length) throw new Error("Unreadable agent video.");
          header[headerBytes++] = value[pos++]!;
          if (headerBytes < 4 || header[headerBytes - 4] !== 13 || header[headerBytes - 3] !== 10 ||
              header[headerBytes - 2] !== 13 || header[headerBytes - 1] !== 10) continue;
          const fields = decoder.decode(header.subarray(0, headerBytes)).replace(/^\r\n/, "");
          remaining = Number(/^Content-Length:[ \t]*(\d+)\r$/im.exec(fields)?.[1]);
          if (!fields.startsWith(marker) || !/^Content-Type:[ \t]*image\/jpeg\r$/im.test(fields) ||
              !(remaining > 0 && remaining <= 2_000_000)) throw new Error("Unreadable agent video.");
          headerBytes = 0;
        } else {
          const n = Math.min(remaining, value.length - pos);
          parts.push(value.subarray(pos, pos + n));
          pos += n;
          remaining -= n;
          if (!remaining) { frame(parts); parts = []; }
        }
      }
    }
  } finally { reader.releaseLock(); }
}

class AgentVideo {
  run: string | null = null;
  state: VideoState = "waiting";
  reason = "";
  private controller: AbortController | null = null;
  private watchdog = 0;

  constructor(private readonly image: HTMLImageElement, private readonly changed: () => void) {}

  setRun(run: string | null, retry = false) {
    if (run === this.run && !retry) return;
    this.clear();
    this.run = run;
    this.state = "waiting";
    this.reason = "";
    if (!run) return;
    const controller = this.controller = new AbortController();
    let lastFrame = performance.now(), decoding = false;
    const fail = (why: string) => {
      if (this.controller !== controller) return;
      this.clear();
      this.state = "lost";
      this.reason = why;
      this.changed();
    };
    this.watchdog = window.setInterval(() => {
      if (performance.now() - lastFrame > 8000) fail("No fresh video frames received.");
    }, 1000);
    void readAgentFrames(run, controller.signal, parts => {
      // Drop frames instead of queueing old gameplay behind a slow decoder.
      if (this.controller !== controller || decoding) return;
      decoding = true;
      const url = URL.createObjectURL(new Blob(parts, { type: "image/jpeg" }));
      this.image.src = url;
      void this.image.decode().then(() => {
        if (this.controller !== controller) return;
        lastFrame = performance.now();
        if (this.state !== "live") {
          this.state = "live";
          this.image.hidden = false;
          this.changed();
        }
      }, () => fail("The video frame could not be displayed.")).finally(() => {
        decoding = false;
        URL.revokeObjectURL(url);
      });
    }).catch(error => fail(error instanceof TypeError ? "Lost connection to agent video." : error.message));
  }

  private clear() {
    this.controller?.abort();
    this.controller = null;
    window.clearInterval(this.watchdog);
    this.image.hidden = true;
    this.image.removeAttribute("src");
  }
}

export class SurvivalAgentView {
  visible = true;
  private readonly video: AgentVideo;
  private state: SurvivalAgentSnapshot | null = null;
  private online = false;
  private known = false;
  private timer = 0;
  private read: AbortController | null = null;
  private session = 0;
  private command: "start" | "stop" | "host_choice" | "close_world" | "change_goal" | null = null;
  private unresolvedStart = false;
  private dialogStart: SurvivalAgentStart | null = null;
  private readError: string | null = null;
  private startError: string | null = null;
  private stopError: string | null = null;
  private conflict: string | null = null;
  private modelLocked = false;
  private auth: AuthState | null = null;
  private modelSignature = "";

  constructor(private readonly ui: Workspace) {
    const { el } = ui;
    this.video = new AgentVideo(el<HTMLImageElement>("survival-agent-video"), () => this.renderVideo());
    const select = el<HTMLSelectElement>("survival-agent-goal");
    const strategySelect = el<HTMLSelectElement>("survival-agent-strategy");
    const modelSelect = el<HTMLSelectElement>("survival-agent-model-input");
    const worldSource = el<HTMLSelectElement>("survival-agent-world-source");
    const worldInput = el<HTMLInputElement>("survival-agent-world");
    const lanPort = el<HTMLInputElement>("survival-agent-lan-port");
    const lanProfile = el<HTMLSelectElement>("survival-agent-lan-profile");
    const lanFolder = el<HTMLInputElement>("survival-agent-lan-folder");
    const lanPolicy = el<HTMLSelectElement>("survival-agent-lan-policy");
    const liveGoal = el<HTMLSelectElement>("live-goal");
    for (const goal of SURVIVAL_AGENT_GOALS) {
      select.add(new Option(goalNames[goal], goal));
      liveGoal.add(new Option(goalNames[goal], goal));
    }
    liveGoal.addEventListener("change", () => this.render());
    el("live-goal-form").addEventListener("submit", event => {
      event.preventDefault();
      const state = this.state;
      const goal = SURVIVAL_AGENT_GOALS.find(value => value === liveGoal.value);
      if (!state?.run || state.goalRevision === undefined || !goal || el<HTMLButtonElement>("live-goal-apply").disabled) return;
      const command = { run: state.run, revision: state.goalRevision, goal };
      el("live-goal-editor").querySelector("summary")?.focus({ preventScroll: true });
      void this.liveAction("change_goal", () => changeSurvivalGoal(command));
    });
    el("settings-dialog").addEventListener("close", () => { this.dialogStart = null; });
    strategySelect.addEventListener("change", () => this.renderSettings());
    modelSelect.addEventListener("change", () => this.renderSettings());
    worldSource.addEventListener("change", () => this.renderSettings());
    worldInput.addEventListener("input", () => this.renderSettings());
    lanPort.addEventListener("input", () => this.renderSettings());
    lanProfile.addEventListener("change", () => this.renderSettings());
    lanFolder.addEventListener("input", () => this.renderSettings());
    lanPolicy.addEventListener("change", () => this.renderSettings());
    el("survival-agent-form").addEventListener("submit", e => {
      e.preventDefault();
      const goal = SURVIVAL_AGENT_GOALS.find(g => g === select.value);
      const strategy = SURVIVAL_AGENT_STRATEGIES.find(value => value === strategySelect.value);
      if (!goal || !strategy || el<HTMLButtonElement>("survival-agent-start").disabled) return;
      const guest = worldSource.value === "lan" && lanProfile.value === "guest";
      const folder = guest ? "" : lanFolder.value.trim();
      const policy = LAN_EXIT_POLICIES.find(value => value === lanPolicy.value);
      const input = { goal, strategy,
        ...(worldSource.value === "saved" ? { worldPath: worldInput.value.trim() } : {}),
        ...(worldSource.value === "lan" ? { lanPort: lanPort.valueAsNumber, ...(guest ? { lanGuest: true } : {}) } : {}),
        ...(worldSource.value === "lan" && folder ? { lanHandoff: { folder, policy,
          remember: el<HTMLInputElement>("survival-agent-lan-remember").checked } } : {}),
      };
      if (strategy === "deterministic") void this.submit(input);
      else {
        const model = this.modelChoices.find(item => `${item.provider}/${item.id}` === modelSelect.value);
        if (model) void this.submit({ ...input, model: { provider: model.provider, modelId: model.id } });
      }
    });
    el("survival-agent-stop").addEventListener("click", () => {
      if (!el<HTMLButtonElement>("survival-agent-stop").disabled) void this.submit(null);
    });
    for (const choice of ["continue", "end"] as const) {
      el(`survival-agent-${choice}`).addEventListener("click", () => {
        const id = this.state?.hostChoice;
        if (!id) return;
        const remember = el<HTMLInputElement>("survival-agent-remember-choice").checked;
        void this.liveAction("host_choice", () => answerLanHost({ id, choice, remember }));
      });
    }
    el("survival-agent-world-close").addEventListener("click", () => {
      const port = this.state?.worldPort;
      if (port) void this.liveAction("close_world", () => closeSharedWorld(port));
    });
    const address = el<HTMLInputElement>("survival-agent-shared-address");
    address.addEventListener("focus", () => address.select());
    address.addEventListener("click", () => address.select());
    for (const id of ["survival-agent-check", "survival-agent-start-check"])
      el(id).addEventListener("click", () => this.check());
    el("survival-agent-video-retry").addEventListener("click", () => {
      if (!this.known || this.state?.phase !== "playing" || !this.state.run) return;
      this.video.setRun(this.state.run, true);
      this.renderVideo();
      el("run-controls").focus({ preventScroll: true });
    });
    el("survival-agent-choose").addEventListener("click", () => {
      ui.openSettings();
      select.focus();
    });

  }

  private get active() {
    const phase = this.state?.phase;
    return !!phase && phase !== "idle" && phase !== "ended";
  }
  get locksModel() { return this.active || this.command !== null || this.unresolvedStart; }

  setAuth(auth: AuthState) {
    this.auth = auth;
    this.renderSettings();
  }

  private get modelChoices() {
    const auth = this.auth;
    return auth?.authenticated && auth.status === "ready"
      ? auth.models.filter(item => item.provider === auth.provider) : [];
  }

  setServerConflict(conflict: string | null) {
    if (this.conflict === conflict) return;
    this.conflict = conflict;
    this.renderSettings();
  }

  connect() { this.online = true; this.check(); }
  disconnect() {
    ++this.session;
    this.online = false;
    this.known = false;
    if (this.command === "start") this.unresolvedStart = true;
    this.cancelRead();
    this.render();
  }
  private cancelRead() {
    window.clearTimeout(this.timer);
    this.read?.abort();
    this.read = null;
  }
  check() {
    if (this.online && !this.command && !this.read) void this.poll();
  }
  private async poll() {
    window.clearTimeout(this.timer);
    const controller = this.read = new AbortController();
    try {
      const next = await fetchSurvivalAgent(AbortSignal.any([controller.signal, AbortSignal.timeout(6000)]));
      if (this.read !== controller) return;
      this.accept(next);
    } catch (error) {
      if (this.read !== controller) return;
      this.known = false;
      this.readError = error instanceof Error ? error.message : "Agent status unavailable.";
    } finally {
      if (this.read === controller) {
        this.read = null;
        this.render();
        this.timer = window.setTimeout(() => this.check(), this.active || !this.known ? 1200 : 5000);
      }
    }
  }
  private async submit(input: SurvivalAgentStart | null) {
    if (!this.online || !this.known || this.command) return;
    const session = this.session;
    this.cancelRead();
    this.command = input ? "start" : "stop";
    this.dialogStart = input;
    this.startError = this.stopError = null;
    this.ui.el(input ? "survival-agent-heading" : "run-controls").focus({ preventScroll: true });
    this.render();
    try {
      const next = input ? await startSurvivalAgent(input) : await stopSurvivalAgent();
      if (session !== this.session) return;
      this.accept(next);
    } catch (error) {
      if (session !== this.session) return;
      const detail = error instanceof Error ? error.message : "Agent request failed.";
      if (input) {
        this.startError = detail;
        this.unresolvedStart = !(error instanceof ApiError && error.status >= 400 && error.status < 500 && error.code !== "invalid_response");
        if (!this.unresolvedStart) this.dialogStart = null;
      }
      else this.stopError = detail;
      this.known = false; // Reconcile before another mutation, including after an unknown HTTP outcome.
    } finally {
      this.command = null;
      this.render();
      this.check();
    }
  }
  private async liveAction(command: "host_choice" | "close_world" | "change_goal", send: () => Promise<SurvivalAgentSnapshot>) {
    if (!this.online || !this.known || this.command) return;
    const session = this.session;
    this.cancelRead();
    this.command = command;
    this.stopError = null;
    this.render();
    try {
      const next = await send();
      if (this.session === session) this.accept(next);
    } catch (error) {
      if (this.session === session) {
        this.stopError = error instanceof Error ? error.message : "Agent request failed.";
        this.known = false;
      }
    } finally {
      this.command = null;
      this.render();
      this.check();
    }
  }
  private accept(next: SurvivalAgentSnapshot) {
    const wasActive = this.active;
    if (next.hostChoice && next.hostChoice !== this.state?.hostChoice)
      this.ui.el<HTMLInputElement>("survival-agent-remember-choice").checked = false;
    const matchesSubmittedStart = this.dialogStart !== null &&
      next.goal === this.dialogStart.goal && next.strategy === this.dialogStart.strategy &&
      next.model === (this.dialogStart.model
        ? `${this.dialogStart.model.provider}/${this.dialogStart.model.modelId}` : null);
    if (next.run !== this.state?.run || next.goal !== this.state?.goal) {
      const editor = this.ui.el<HTMLDetailsElement>("live-goal-editor");
      if (editor.open && editor.contains(document.activeElement)) editor.querySelector("summary")?.focus();
      editor.open = false;
      if (next.goal) this.ui.el<HTMLSelectElement>("live-goal").value = next.goal;
    }
    this.state = next;
    this.known = true;
    this.readError = null;
    this.unresolvedStart = false;
    if (this.active) {
      this.startError = null;
      if (matchesSubmittedStart) this.ui.closeSettings();
    }
    else {
      this.stopError = null;
      if (next.phase === "ended" && (wasActive || matchesSubmittedStart)) {
        // Require a fresh opt-in for the next world.
        this.ui.el<HTMLSelectElement>("survival-agent-strategy").value = "deterministic";
      }
    }
    this.dialogStart = null;
  }
  private renderSettings() {
    const { el, text, errorText } = this.ui, s = this.state;
    const strategy = el<HTMLSelectElement>("survival-agent-strategy");
    strategy.disabled = this.locksModel;
    if (this.active && s?.strategy) strategy.value = s.strategy;
    const usesModel = strategy.value === "model";
    const model = el<HTMLSelectElement>("survival-agent-model-input");
    const choices = this.modelChoices;
    const runningModel = this.active && s?.strategy === "model" ? s.model : null;
    const placeholder = !this.auth?.authenticated ? "Connect OpenAI first"
      : this.auth.status === "discovering" ? "Discovering models…"
      : this.auth.status !== "ready" ? "Models unavailable"
      : !choices.length ? "No models available" : "Choose a model";
    const signature = JSON.stringify([choices, placeholder, runningModel]);
    if (signature !== this.modelSignature) {
      this.modelSignature = signature;
      const previous = runningModel ?? model.value;
      model.replaceChildren(new Option(placeholder, ""),
        ...choices.map(item => new Option(`${item.name} · ${item.provider}/${item.id}`, `${item.provider}/${item.id}`)));
      if (runningModel && !choices.some(item => `${item.provider}/${item.id}` === runningModel)) {
        const retained = new Option(runningModel, runningModel);
        retained.disabled = true;
        model.add(retained);
      }
      if (previous && Array.from(model.options).some(option => option.value === previous)) model.value = previous;
    }
    el("survival-agent-model-field").hidden = !usesModel;
    model.required = usesModel;
    model.disabled = !usesModel || this.locksModel || !choices.length;
    const modelRequirement = !usesModel ? null
      : !this.auth?.authenticated ? "Connect your OpenAI account, or choose Deterministic (no model)."
      : this.auth.status === "discovering" ? "Waiting for model discovery."
      : this.auth.status !== "ready" || !choices.length
        ? "No models are available. Refresh models or choose Deterministic (no model)."
      : !choices.some(item => `${item.provider}/${item.id}` === model.value) ? "Choose a strategy model."
      : null;
    const source = el<HTMLSelectElement>("survival-agent-world-source");
    const world = el<HTMLInputElement>("survival-agent-world");
    const port = el<HTMLInputElement>("survival-agent-lan-port");
    const saved = source.value === "saved", lan = source.value === "lan";
    el("survival-agent-world-field").hidden = !saved;
    el("survival-agent-lan-field").hidden = !lan;
    source.disabled = this.locksModel;
    world.required = saved;
    world.disabled = !saved || this.locksModel;
    port.required = lan;
    port.disabled = !lan || this.locksModel;
    const lanProfile = el<HTMLSelectElement>("survival-agent-lan-profile");
    const lanFolder = el<HTMLInputElement>("survival-agent-lan-folder");
    const lanPolicy = el<HTMLSelectElement>("survival-agent-lan-policy");
    lanProfile.disabled = !lan || this.locksModel;
    const guest = lanProfile.value === "guest";
    el("survival-agent-lan-save-field").hidden = guest;
    el("survival-agent-lan-handoff").hidden = guest;
    el("survival-agent-guest-help").hidden = !guest;
    lanFolder.disabled = !lan || guest || this.locksModel;
    lanPolicy.disabled = lanFolder.disabled || !lanFolder.value.trim();
    el<HTMLInputElement>("survival-agent-lan-remember").disabled = lanPolicy.disabled || !lanPolicy.value;
    const worldRequirement = saved && !world.value.trim() ? "Enter the existing world folder."
      : lan && (!port.value || !port.validity.valid) ? "Enter the port shown by Minecraft."
      : null;
    const blocked = this.command === "start" ? "Requesting agent start…"
      : !this.online ? "Reconnect to the local service to start the agent."
      : !this.known ? this.readError ? "Agent status unavailable." : "Checking agent status…"
      : s?.phase === "stopping" ? "Waiting for the agent to stop."
      : this.active ? "Stop the current agent run before starting another."
      : (lan ? null : this.conflict) ?? worldRequirement ?? modelRequirement;
    const start = el<HTMLButtonElement>("survival-agent-start");
    start.textContent = lan ? "Join LAN world" : saved ? "Start in existing world" : "Start in new world";
    start.disabled = !!blocked || this.locksModel;
    start.setAttribute("aria-busy", String(this.command === "start"));
    const select = el<HTMLSelectElement>("survival-agent-goal");
    select.disabled = this.locksModel;
    if (this.active && s?.goal && select.value !== s.goal) select.value = s.goal;
    const disclosure = el("survival-agent-strategy-disclosure");
    disclosure.hidden = !usesModel;
    for (const control of [strategy, model, start]) {
      if (disclosure.hidden) control.removeAttribute("aria-describedby");
      else control.setAttribute("aria-describedby", disclosure.id);
    }
    const last = s?.phase === "ended" && s.goal ? `Last run: ${goalNames[s.goal]} · ${s.status || phaseLabel(s)}` : null;
    const detail = blocked ?? last;
    text("survival-agent-start-status", detail ?? "");
    el("survival-agent-start-status").hidden = !detail;
    errorText("survival-agent-start-error", this.startError ?? this.readError);
    el("survival-agent-start-check").hidden = !this.online || !this.readError;
    if (document.activeElement === model && model.disabled)
      el(strategy.disabled ? "survival-agent-heading" : "survival-agent-strategy").focus({ preventScroll: true });
  }
  private render() {
    const { el, text, errorText } = this.ui, s = this.state;
    const focus = document.activeElement;
    this.renderSettings();
    // A failed status read is not a video interruption. Keep only the already
    // admitted stream; never open a new one against unconfirmed state.
    this.video.setRun(!this.online || !this.visible || this.command === "stop" ? null
      : !this.known ? this.video.run : s?.phase === "playing" ? s.run : null);
    this.renderVideo();
    if (!s) text("survival-agent-phase", this.online && !this.readError ? "Checking agent status…" : "Agent status unavailable");
    if (this.visible && s) {
      const ended = s.phase === "ended" && this.known;
      const runControls = el("run-controls");
      runControls.dataset.phase = this.known ? s.phase : "unavailable";
      const seconds = Math.floor(s.elapsedMs / 1000);
      const elapsed = `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`;
      text("survival-agent-phase", this.command === "stop" ? "Requesting agent stop" : this.known ? phaseLabel(s) : "Agent status unavailable");
      text("survival-agent-hint", !this.known ? "Run state is unconfirmed."
        : s.phase === "idle" ? ""
        : s.phase !== "playing" ? s.status || `${elapsed} elapsed`
        : s.lan ? `${elapsed} elapsed · Stop agent disconnects the agent.`
        : `${elapsed} elapsed · Stop agent closes this world.`);
      text("survival-agent-goal-heading", s.phase === "ended" ? "Session goal" : "Current goal");
      text("survival-agent-task", !s.goal ? (this.known ? "No goal selected" : "Goal unavailable") : s.goal === "nether_portal"
        ? "Build a portal and enter the Nether." : s.goal === "diamond"
          ? "Mine and collect a diamond." : `Craft ${s.goal === "iron_pickaxe" ? "an" : "a"} ${goalNames[s.goal].toLowerCase()}.`);
      const editor = el<HTMLDetailsElement>("live-goal-editor");
      editor.hidden = s.phase !== "playing" || s.goalRevision === undefined;
      const liveGoal = el<HTMLSelectElement>("live-goal");
      liveGoal.disabled = editor.hidden || !this.known || !this.online || !!s.pendingGoal || this.command !== null;
      el<HTMLButtonElement>("live-goal-apply").disabled = liveGoal.disabled || liveGoal.value === s.goal;
      text("live-goal-status", !editor.hidden && s.pendingGoal ? `Switching to ${goalNames[s.pendingGoal]}…` : "");
      const decision = s.phase === "playing" && s.strategy === "model" ? s.modelDecision : undefined;
      el("model-decision").hidden = !decision;
      text("model-decision-summary", decision?.summary ?? "");
      text("model-decision-status", !decision ? "" : decision.applied ? "Applied by agent" : "Sent to agent");
      el("survival-agent-activity").hidden = s.phase !== "playing";
      text("survival-agent-action-heading", this.known ? "Agent activity" : "Last reported activity");
      text("survival-agent-action", s.status.trim() || "No activity reported.");
      el("survival-agent-vitals").hidden = s.health === null && s.food === null && s.deaths === null;
      text("survival-agent-vitals-heading", ended || !this.known ? "Last reported player status" : "Player");
      text("survival-agent-health", s.health === null ? "—" : String(s.health));
      text("survival-agent-food", s.food === null ? "—" : String(s.food));
      el("survival-agent-deaths-row").hidden = s.deaths === null;
      text("survival-agent-deaths", s.deaths === null ? "" : String(s.deaths));
      el("survival-agent-strategy-summary").hidden = s.strategy === null;
      text("survival-agent-model", s.strategy === "model" && s.model ? `Model · ${s.model}`
        : s.strategy === "deterministic" ? "Deterministic · no model" : "Strategy unavailable");
      const strategyOutcome = ended && s.strategy === "model" ? s.strategyOutcome : null;
      el("survival-agent-strategy-outcome").hidden = strategyOutcome === null;
      text("survival-agent-strategy-outcome", strategyOutcome === null ? "" : strategyOutcomeLabels[strategyOutcome]);
      errorText("survival-agent-control-error", this.stopError ?? this.readError);
      el("survival-agent-check").hidden = !this.readError || !this.online;
      el("survival-agent-choose").hidden = this.active;
      const choice = this.known && s.phase === "awaiting_host_choice" && !!s.hostChoice;
      const joined = this.known && !!s.worldPort;
      const notice = s.lanNotice ?? "";
      const lanControls = el("survival-agent-lan-controls");
      lanControls.hidden = !choice && !joined && !notice;
      el("survival-agent-lan-notice").hidden = !notice || choice || joined;
      text("survival-agent-lan-notice", notice);
      el("survival-agent-host-choice").hidden = !choice;
      el("survival-agent-world-join").hidden = !joined;
      const address = el<HTMLInputElement>("survival-agent-shared-address");
      const currentAddress = joined ? `127.0.0.1:${s.worldPort}` : "";
      if (address.value !== currentAddress) address.value = currentAddress;
      for (const id of ["survival-agent-continue", "survival-agent-end"])
        el<HTMLButtonElement>(id).disabled = !choice || this.command !== null;
      el<HTMLButtonElement>("survival-agent-world-close").disabled = !joined || s.phase === "stopping" || this.command !== null;
      const stop = el<HTMLButtonElement>("survival-agent-stop");
      stop.hidden = !this.active || s.phase === "hosting";
      stop.disabled = !this.online || !this.known || !this.active || s.phase === "stopping" || this.command !== null;
      stop.setAttribute("aria-busy", String(this.command === "stop"));
      text("survival-agent-stop", s.phase === "stopping" ? "Stopping agent" : "Stop agent");
      if (focus instanceof HTMLElement &&
          (focus === stop || focus.id === "survival-agent-check" || editor.contains(focus) || lanControls.contains(focus)) &&
          (focus.closest("[hidden]") || focus.matches(":disabled")))
        runControls.focus({ preventScroll: true });
    }
    if (focus?.id === "survival-agent-start-check" && el("survival-agent-start-check").hidden)
      el(el<HTMLButtonElement>("survival-agent-start").disabled ? "survival-agent-heading" : "survival-agent-start").focus();
    if (this.locksModel !== this.modelLocked) {
      this.modelLocked = this.locksModel;
      this.ui.updateControls();
    }
  }
  private renderVideo() {
    if (!this.visible) return;
    const { el, text } = this.ui, s = this.state;
    const live = this.video.run !== null && this.video.state === "live";
    const lost = this.video.run !== null && this.video.state === "lost";
    el("survival-agent-video-message").hidden = live;
    el("survival-agent-video-retry").hidden = !lost || !this.known;
    el("survival-agent-video-controls").hidden = !lost;
    const status = el("survival-agent-video-status");
    status.hidden = !live && !lost;
    status.dataset.live = String(live);
    const image = el<HTMLImageElement>("survival-agent-video");
    text("survival-agent-video-status", live ? `Live · ${image.naturalWidth} × ${image.naturalHeight}` : lost ? "Video unavailable" : "");
    text("survival-agent-video-message", lost ? "Player view interrupted"
      : !this.online ? "Waiting for the local service"
      : !this.known || !s ? "Waiting for agent status"
      : this.command === "stop" ? "Stopping agent"
      : s.phase === "idle" ? "Choose a goal to start"
      : s.phase === "playing" ? "Waiting for player video"
      : s.phase === "starting" && !s.lan ? "Starting Minecraft"
      : phaseLabel(s));
    text("survival-agent-video-detail", lost ? this.video.reason : "");
  }
}
