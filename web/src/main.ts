import "@fontsource/nunito/latin-600.css";
import "@fontsource/nunito/latin-700.css";
import "@fontsource/nunito/latin-800.css";
import "@fontsource/nunito/cyrillic-600.css";
import "@fontsource/nunito/cyrillic-700.css";
import "@fontsource/nunito/cyrillic-800.css";
import "@fontsource/pixelify-sans/latin-500.css";
import "./styles.css";
import { PlanPanel } from "./plan-panel.ts";
import { canSelectGoal, isCustomObjective, isReasoningLevel, SURVIVAL_AGENT_GOALS,
  type ReconnectRequest, type SurvivalAgentGoal, type SurvivalAgentSnapshot, type SurvivalAgentStart, type SurvivalThought } from "../../src/shared/goals.ts";
import type { SurvivalReadiness, SurvivalRun } from "../../src/shared/gui.ts";
import type { AuthState } from "../../src/shared/auth-types.ts";
import { contextLabel } from "../../src/shared/model-context.ts";
import { ApiError, fetchJev, fetchReadiness, fetchState, fetchSurvivalAgent, fetchThoughts, mutate, openSession, removeJev, saveJev,
  reconnectSurvivalAgent, startSurvivalAgent, stopSurvivalAgent, type JevState } from "./api.ts";
import { itemImage, spriteImage } from "./art.ts";
import { clock, deaths, freshFeed, modelLabel, pathList, REASONING_NAMES, resultLabel, thoughtFeed, vitals } from "./components.ts";
import { h, reconcile } from "./dom.ts";
import { HistoryView } from "./history.ts";
import { GOAL_ICONS, GOAL_NAMES, Ladder } from "./milestones.ts";
import { ReplayView } from "./replay.ts";
import { recoveryNotice } from "./reconnect.ts";
import { AgentVideo } from "./video.ts";

type Launcher = Awaited<ReturnType<typeof fetchState>>;
type Modal = "settings" | "inventory" | "history" | "replay" | "plan" | null;
type Continuation = Pick<SurvivalRun, "run" | "goal" | "won" | "canContinue">;
const store = {
  get<T>(key: string, fallback: T): T { try { return JSON.parse(localStorage.getItem(`gh.${key}`) ?? "null") ?? fallback; } catch { return fallback; } },
  set(key: string, value: unknown) { try { localStorage.setItem(`gh.${key}`, JSON.stringify(value)); } catch { /* storage may be unavailable */ } },
};
const root = document.querySelector<HTMLDivElement>("#app");
if (!root) throw new Error("Application mount is missing.");
let launcher: Launcher | null = null, jev: JevState | null = null, readiness: SurvivalReadiness | null = null;
let agent: SurvivalAgentSnapshot | null = null;
let online = false, known = false, snapshotFresh = false, readinessFresh = false, busy = false;
let startError: string | null = null, requestError: string | null = null, setupError: string | null = null, connectionError: string | null = null;
let reconnectPending: string | null = null, reconnectError: { run: string; message: string } | null = null;
let presentation = false, modal: Modal = null, dismissedEnd: string | null = null, continued: Continuation | null = null;
let returnFocus: HTMLElement | null = null;
let stopArmed = 0, mutationEpoch = 0;
let thoughts: SurvivalThought[] = [], thoughtsRun: string | null = null, liveThought: string | null = null, thoughtsUnavailable = false;
const storedGoal = store.get<SurvivalAgentGoal>("goal", "diamond_pickaxe");
const prefs = { goal: SURVIVAL_AGENT_GOALS.includes(storedGoal) ? storedGoal : "diamond_pickaxe" as SurvivalAgentGoal,
  model: "" };
let objective = "", rememberWorld = false, wiki = false, advancedOpen = false;
const wikiNotice = "Minecraft Wiki receives only predefined public topics. No game state is sent to the wiki.";
function resetSharing() { rememberWorld = false; wiki = false; }
const plan = new PlanPanel(render, false);
let levelsByModel: Launcher["modelPreferences"]["reasoning"] = {};
let preferenceError: string | null = null;
let savingPreferences = Promise.resolve();
const ladder = new Ladder(), feedState = freshFeed();
const frame = h("img", { class: "v", alt: "Minecraft gameplay", draggable: false, hidden: true });
const video = new AgentVideo(frame, render);
const history = new HistoryView(render), replay = new ReplayView(render);
const active = () => agent?.phase === "starting" || agent?.phase === "playing" || agent?.phase === "stopping";
const endId = () => agent?.run ?? agent?.retryReconnect?.run ?? null;
const changesLocked = () => !snapshotFresh || busy || active();
const setupLocked = () => changesLocked() || !!readiness?.laneBusy;
const stopLocked = () => !snapshotFresh || busy || !active() || agent?.phase === "stopping";
function goalAllowed(run: Continuation | null, goal: SurvivalAgentGoal) {
  return !run || canSelectGoal(run.goal, run.won === true, goal);
}
const models = () => launcher?.auth.authenticated && launcher.auth.status === "ready"
  ? launcher.auth.models.filter(model => model.provider === launcher!.auth.provider) : [];
const selectedModel = () => models().find(model => `${model.provider}/${model.id}` === prefs.model);
const selectedReasoning = () => levelsByModel[prefs.model];

function saveModelPreferences() {
  const model = prefs.model;
  const reasoning = levelsByModel;
  savingPreferences = savingPreferences.then(async () => {
    try {
      await mutate("/v1/model-preferences", { model, reasoning, selectedForPlay: true });
      preferenceError = null;
    } catch {
      preferenceError = "Could not save your model preferences. They still apply in this window.";
    }
    render();
  });
}
const errorText = (error: unknown, fallback: string) => error instanceof Error ? error.message : fallback;

// Each poll owns one timer and one in-flight request. Commands never create another loop.
let agentTimer = 0, setupTimer = 0, agentPolling = false, pollAgain = false;
let setupRequest: Promise<void> | null = null, thoughtAbort: AbortController | null = null;
function acceptSnapshot(next: SurvivalAgentSnapshot) {
  const transition = !agent || agent.run !== next.run || agent.phase !== next.phase || next.elapsedMs < agent.elapsedMs;
  if (transition) stopArmed = 0;
  if (transition && next.phase === "ended" && !next.run && !next.retryReconnect && next.result !== "interrupted") startError = next.status;
  if (next.run && agent?.run !== next.run) { continued = null; resetSharing(); }
  agent = next; known = true; snapshotFresh = true; online = true; connectionError = null;
  if (next.run !== thoughtsRun) {
    thoughtAbort?.abort(); thoughtAbort = null;
    plan.clear();
    thoughtsRun = next.run; thoughts = []; liveThought = null; thoughtsUnavailable = false;
    Object.assign(feedState, freshFeed());
  }
  if (!active()) liveThought = null;
  ladder.update(next);
  if (next.phase === "playing" && next.run) {
    if (video.run !== next.run || video.state !== "lost") video.setRun(next.run);
  } else if (next.run && (next.phase === "stopping" || next.phase === "ended")) video.finish(next.run);
  else if (next.phase === "starting" && video.run !== next.run) video.setRun(null);
}
async function pollAgent() {
  window.clearTimeout(agentTimer);
  if (agentPolling) { pollAgain = true; return; }
  agentPolling = true;
  const epoch = mutationEpoch;
  try {
    const next = await fetchSurvivalAgent(AbortSignal.timeout(6000));
    if (epoch === mutationEpoch) {
      acceptSnapshot(next);
      if (next.run && next.run !== dismissedEnd) {
        void pollThoughts(next.run);
        void plan.update(next.run, next.phase === "ended");
      }
    }
  } catch (error) {
    if (epoch === mutationEpoch) { stopArmed = 0; snapshotFresh = false; online = false; connectionError = errorText(error, "The local service is unavailable."); }
    if (error instanceof ApiError && (error.status === 401 || error.status === 403)) {
      try { await openSession(); } catch { /* the next poll keeps the disconnected state truthful */ }
    }
  } finally {
    agentPolling = false; render();
    const delay = pollAgain ? 0 : active() ? 800 : 3000;
    pollAgain = false; agentTimer = window.setTimeout(() => void pollAgent(), delay);
  }
}
async function pollThoughts(run: string) {
  if (thoughtAbort) return;
  const controller = thoughtAbort = new AbortController();
  let changed = false;
  try {
    const next = await fetchThoughts(run, thoughts.length, AbortSignal.any([controller.signal, AbortSignal.timeout(5000)]));
    if (controller.signal.aborted || thoughtsRun !== run) return;
    const nextLive = active() ? next.live : null;
    changed = next.items.length > 0 || liveThought !== nextLive || thoughtsUnavailable;
    for (const thought of next.items) thoughts.push(thought);
    liveThought = nextLive; thoughtsUnavailable = false;
  } catch {
    if (!controller.signal.aborted && thoughtsRun === run) { changed = !thoughtsUnavailable || liveThought !== null; thoughtsUnavailable = true; liveThought = null; }
  } finally { if (thoughtAbort === controller) thoughtAbort = null; if (changed) render(); }
}
function refreshSetup(): Promise<void> {
  if (setupRequest) return setupRequest;
  setupRequest = (async () => {
    const [state, key, ready] = await Promise.allSettled([fetchState(), fetchJev(), fetchReadiness()]);
    if (state.status === "fulfilled") {
      if (!launcher) {
        prefs.model = state.value.modelPreferences.model;
        levelsByModel = state.value.modelPreferences.reasoning;
      }
      if (launcher?.auth.account_label !== state.value.auth.account_label) resetSharing();
      launcher = state.value;
      if (!selectedModel()) resetSharing();
    }
    jev = key.status === "fulfilled" ? key.value : null;
    if (ready.status === "fulfilled") { readiness = ready.value; readinessFresh = true; setupError = null; }
    else { readinessFresh = false; setupError = "Minecraft readiness unavailable. Try again in Settings."; }
    if (state.status === "rejected") { readinessFresh = false; setupError = errorText(state.reason, "Setup unavailable."); }
  })().finally(() => { setupRequest = null; render(); });
  return setupRequest;
}
async function pollSetup() {
  window.clearTimeout(setupTimer);
  await refreshSetup();
  setupTimer = window.setTimeout(() => void pollSetup(), active() ? 5000 : 2500);
}
async function connect() {
  try { await openSession(); online = true; requestError = null; }
  catch (error) { online = false; connectionError = errorText(error, "Cannot reach the local service."); render(); window.setTimeout(() => void connect(), 2000); return; }
  void pollSetup(); void pollAgent();
}
async function command(path: string, body: unknown = {}) {
  if (setupLocked()) return;
  busy = true; requestError = null; render();
  try { await mutate(path, body); }
  catch (error) { requestError = errorText(error, "The request failed."); }
  finally { busy = false; await refreshSetup(); }
}

function startBlocker(): string | null {
  if (!online) return "Reconnecting to the local service…";
  if (!known || !snapshotFresh) return "Checking the player…";
  if (active()) return "A run is already in progress.";
  if (!goalAllowed(continued, prefs.goal)) return "Choose an available goal for this world.";
  if (prefs.goal === "custom" && !isCustomObjective(objective)) return "Enter a goal in one line, up to 500 characters.";
  if (!launcher || !readiness || !readinessFresh) return setupError ?? "Checking setup…";
  if (readiness.laneBusy) return "A terminal run is in progress.";
  if (launcher.preparing) return "Preparing the Minecraft server…";
  if (!launcher.eulaAccepted) return "Accept the Minecraft EULA in Settings to continue.";
  const missing = readiness.checks.find(check => !check.ready);
  if (missing) return `${missing.label} — not ready.`;
  if (!launcher.auth.authenticated) return "Connect OpenAI in Settings to use a model.";
  if (launcher.auth.status === "discovering") return "Discovering models…";
  if (!models().length) return "No models are available. Refresh models in Settings.";
  const model = selectedModel();
  if (!model) return "Choose a model.";
  if (model.context_limits?.inputCeiling === 0) return "This model has no usable context window. Choose another model.";
  const level = selectedReasoning();
  if (level && !model.reasoning_levels.includes(level))
    return "Your saved reasoning level is unavailable. Choose another level or Auto.";
  return null;
}
async function start() {
  if (busy || startBlocker()) return;
  const selected = selectedModel();
  if (!selected) return;
  const reasoning = selectedReasoning();
  const input: SurvivalAgentStart = { goal: prefs.goal, strategy: "model",
    ...(prefs.goal === "custom" ? { objective } : {}),
    model: { provider: selected.provider, modelId: selected.id, ...(reasoning ? { reasoning } : {}) },
    ...(rememberWorld ? { rememberWorld } : {}),
    ...(wiki ? { wiki } : {}),
    ...(continued ? { continueFrom: continued.run } : {}) };
  busy = true; stopArmed = 0; startError = null; requestError = null; mutationEpoch++; render();
  try {
    const next = await startSurvivalAgent(input);
    dismissedEnd = null; resetSharing(); acceptSnapshot(next);
  } catch (error) { snapshotFresh = false; startError = errorText(error, "The run could not start."); }
  finally { mutationEpoch++; busy = false; render(); void pollAgent(); }
}
async function reconnect(request: ReconnectRequest) {
  if (changesLocked()) return;
  busy = true; reconnectPending = request.run; reconnectError = null;
  requestError = null; stopArmed = 0; mutationEpoch++; render();
  try {
    const next = await reconnectSurvivalAgent(request);
    continued = null; resetSharing(); dismissedEnd = null; startError = null;
    acceptSnapshot(next); closeModal();
  } catch (error) {
    snapshotFresh = false;
    reconnectError = { run: request.run, message: errorText(error, "Could not reconnect. Check your connection and retry.") };
  } finally { mutationEpoch++; busy = false; reconnectPending = null; render(); void pollAgent(); }
}
async function stop() {
  if (stopLocked()) return;
  if (performance.now() >= stopArmed) {
    stopArmed = performance.now() + 3000; render(); window.setTimeout(render, 3100); return;
  }
  stopArmed = 0; busy = true; requestError = null; mutationEpoch++; render();
  try { acceptSnapshot(await stopSurvivalAgent()); }
  catch (error) { snapshotFresh = false; requestError = errorText(error, "Stop failed. Check player status before trying again."); }
  finally { mutationEpoch++; busy = false; render(); void pollAgent(); }
}
function newRun() {
  dismissedEnd = endId(); continued = null; resetSharing(); startError = null; reconnectError = null;
  if (presentation) leavePresentation();
  closeModal(); render();
}
function continueRun(run: Continuation) {
  if (!run.canContinue || changesLocked()) return;
  const next = run.goal === "nether_portal" && run.won ? "beat_game"
    : run.goal === "custom" ? "custom" : SURVIVAL_AGENT_GOALS.find(goal => goalAllowed(run, goal));
  if (!next) return;
  continued = run;
  prefs.goal = next;
  resetSharing();
  store.set("goal", prefs.goal);
  dismissedEnd = endId(); startError = null; reconnectError = null;
  if (presentation) leavePresentation();
  closeModal(); render();
}
function currentRun(): Continuation | null {
  if (!agent?.run || !agent.goal || !agent.strategy) return null;
  return { run: agent.run, goal: agent.goal, won: agent.won, canContinue: agent.canContinue === true };
}

function openModal(next: Exclude<Modal, null>) {
  if (!modal) returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  if (modal === "replay" && next !== "replay") replay.close();
  modal = next; render();
  if (next === "history") history.open();
  if (next === "settings") void refreshSetup();
}
function closeModal() {
  if (!modal) return;
  if (modal === "replay") replay.close();
  if (modal === "history") history.close();
  modal = null; render();
  const target = returnFocus?.isConnected ? returnFocus : document.getElementById("history-open") ?? document.getElementById("start-run");
  target?.focus({ preventScroll: true }); returnFocus = null;
}
function openReplay(id: string) {
  if (!modal) returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  history.close(); modal = "replay"; void replay.open(id);
}
function liveLabel() {
  if (!snapshotFresh) return "Stale";
  if (agent?.phase === "ended") return resultLabel(agent.result, agent.won);
  if (agent?.phase === "starting") return agent.reconnectFrom ? "Reconnecting" : "Starting";
  if (agent?.phase === "stopping") return agent.modelStop ? "Saving" : "Stopping";
  return video.state === "live" ? "Live" : video.state === "lost" ? "Stale" : "Unknown";
}
function liveStatus() { const label = liveLabel(); return h("span", { class: `live${label === "Live" ? " is-live" : ""}`, role: "status" }, label === "Live" ? h("i", { "aria-hidden": "true" }) : null, label); }
function wordmark() { return h("b", { class: "wm" }, "Game", h("span", {}, "Harness")); }
function header() {
  return h("header", {}, wordmark(), agent && active() ? liveStatus() : null,
    agent && active() ? h("time", { class: "clock" }, clock(agent.elapsedMs)) : null,
    agent?.continuedFrom && active() ? h("span", { class: "continued" }, "Continued") : null,
    h("nav", { "aria-label": "GameHarness" },
      h("button", { id: "history-open", class: "btn", onclick: () => openModal("history") }, "History"),
      h("button", { id: "settings-open", class: "btn", onclick: () => openModal("settings") }, "Settings"),
      active() ? h("button", { id: "present-open", class: "btn", onclick: () => void enterPresentation() }, "Present") : null));
}
async function enterPresentation() {
  closeModal(); presentation = true; render();
  try { await document.documentElement.requestFullscreen(); } catch { /* in-window presentation remains available */ }
}
function leavePresentation() {
  presentation = false;
  if (document.fullscreenElement) void document.exitFullscreen();
  render(); document.getElementById("present-open")?.focus({ preventScroll: true });
}
document.addEventListener("keydown", event => {
  if (event.key === "Escape" && modal) { event.preventDefault(); closeModal(); }
  else if (event.key === "Escape" && presentation) { event.preventDefault(); leavePresentation(); }
  else if (event.key === "Escape" && stopArmed) { stopArmed = 0; render(); }
  else if ((event.key === "e" || event.key === "E") && !event.repeat && modal === "inventory") { event.preventDefault(); closeModal(); }
  else if ((event.key === "e" || event.key === "E") && !event.repeat && !presentation && !modal && document.querySelector("#inventory-open:enabled") &&
    !(event.target instanceof HTMLInputElement || event.target instanceof HTMLSelectElement || event.target instanceof HTMLTextAreaElement || event.target instanceof HTMLElement && event.target.isContentEditable)) {
    event.preventDefault(); openModal("inventory");
  }
});
document.addEventListener("fullscreenchange", () => { if (!document.fullscreenElement && presentation) { presentation = false; render(); } });

function stopButton() {
  const armed = performance.now() < stopArmed;
  return h("button", { id: "stop-run", class: `btn stop${armed ? " armed" : ""}`, disabled: stopLocked(), onclick: () => void stop() },
    agent?.phase === "stopping" ? "Stopping…" : armed ? "Stop? Confirm" : "Stop run");
}
function reconnectControl(request: ReconnectRequest, primary = false) {
  const pending = reconnectPending === request.run;
  return h("div", { class: "reconnect" },
    h("p", { class: "muted" }, "Reconnect checks the original model and resumes play. ",
      jev?.connected ? "OpenAI and Jev receive gameplay data." : jev ? "OpenAI receives gameplay data."
        : "OpenAI and any connected Jev service receive gameplay data.", " Charges may apply.",
      request.wikiEnabled ? ` ${wikiNotice}` : null),
    h("button", { id: primary ? "reconnect-model" : undefined, class: "btn reconnect-button",
      disabled: changesLocked(), onclick: () => void reconnect(request) },
      pending ? "Checking saved world…" : request.hasContext ? "Reconnect" : "Reconnect world only"),
    reconnectError?.run === request.run ? h("p", { class: "bad", role: "alert" }, reconnectError.message) : null);
}
function endCard() {
  const snapshot = agent!;
  const notice = recoveryNotice(snapshot);
  return h("div", { class: `endcard${notice ? " recovery" : ""}`, role: "region", "aria-label": "Run result" },
    h("h2", { class: notice ? "bad" : snapshot.won === true ? "ok" : "" }, notice?.title ??
      (snapshot.goal === "custom" && snapshot.result === "unverified" ? "Custom goal · Unverified" : resultLabel(snapshot.result, snapshot.won))),
    notice ? h("p", { role: "status" }, notice.detail) :
    snapshot.won !== true && snapshot.result !== "interrupted" && snapshot.result !== "died" && snapshot.result !== "wall_limit"
      ? h("p", { class: snapshot.goal === "custom" && snapshot.result === "unverified" ? "" : "bad", role: "status" }, snapshot.status) : null,
    snapshot.retryReconnect ? null : h("p", { class: "end-stats" }, [clock(snapshot.elapsedMs), deaths(snapshot.deaths),
      ...(ladder.steps.length > 1 ? [`${ladder.count}/${ladder.steps.length} milestones`] : [])].join(" · ")),
    notice?.request ? h("p", { class: "model" }, modelLabel(snapshot)) : null,
    notice?.request ? reconnectControl(notice.request, true) : null,
    h("div", { class: "row" }, h("button", { id: "new-run", class: "btn primary", disabled: busy, onclick: newRun }, notice ? "Back to launcher" : "New run"),
      snapshot.canContinue === true ? h("button", { id: "continue-run", class: "btn", disabled: changesLocked(), onclick: () => { const run = currentRun(); if (run) continueRun(run); } },
        notice ? "Continue with new settings" : "Continue this world") : null,
      snapshot.run && !snapshot.retryReconnect ? h("button", { id: "watch-replay", class: "btn", onclick: () => openReplay(snapshot.run!) }, "Watch replay") : null));
}
function videoSurface() {
  const snapshot = agent!;
  const picture = h("div", { class: "vid" }, h("div", { id: "live-picture", "data-preserve": "true" }));
  const notice = recoveryNotice(snapshot);
  if (snapshot.phase === "stopping" && notice) picture.append(h("div", { class: "endcard recovery", role: "alert" },
    h("h2", { class: "bad" }, notice.title), h("p", {}, notice.detail)));
  else if (snapshot.phase === "starting" && snapshot.reconnectFrom) picture.append(h("div", { class: "endcard recovery", role: "status" },
    h("h2", {}, "Reconnecting"), h("p", {}, snapshot.status), h("p", {}, modelLabel(snapshot))));
  else if (!video.hasFrame && snapshot.phase !== "ended") picture.append(h("div", { class: "vid-empty" },
    snapshot.phase === "starting" ? snapshot.status : snapshot.phase === "stopping" ? "Saving the world…" :
    video.state === "lost" ? "Video interrupted" : "Waiting for video…"));
  if (snapshot.phase === "playing" && (video.state === "lost" || !snapshotFresh)) picture.append(h("div", { class: "frame-status" },
    h("span", {}, "Stale"), video.state === "lost" ? h("button", { class: "btn", id: "retry-video", onclick: () => { if (agent?.run) { video.setRun(agent.run, true); render(); } } }, "Reconnect video") : null));
  if (snapshot.phase === "ended" && dismissedEnd !== endId()) picture.append(endCard());
  return picture;
}
function runScreen() {
  const snapshot = agent!;
  const left = h("div", { class: "left" }, h("section", { class: "frame", "aria-label": "Minecraft gameplay" }, videoSurface()));
  left.append(thoughtFeed({ id: "live-feed", thoughts, live: liveThought, waiting: active(), loading: snapshot.thoughtCount > thoughts.length, state: feedState,
    changed: render, unavailable: thoughtsUnavailable }));
  const advice = snapshot.strategyOutcome === "provider_unavailable" ? "Advice unavailable"
    : snapshot.strategyOutcome === "no_advice_applied" ? "No advice applied" : null;
  const aside = h("aside", {}, h("div", { class: "goal" }, spriteImage(GOAL_ICONS[snapshot.goal ?? "diamond_pickaxe"], 34), h("h2", {}, GOAL_NAMES[snapshot.goal ?? "diamond_pickaxe"])),
    snapshot.objective ? h("p", { class: "objective-text" }, snapshot.objective) : null,
    snapshot.reconnectFrom && snapshot.phase === "playing" ? h("span", { class: "continued", role: "status" },
      snapshot.reconnectContext ? "Reconnected with context" : "Reconnected · World only")
      : snapshot.continuedFrom && !snapshot.retryReconnect ? h("span", { class: "continued" }, "Continued") : null,
    plan.view(ladder, Infinity, () => openModal("plan")),
    h("div", { class: "vit raise" }, ...vitals(snapshot.health, snapshot.food),
      snapshot.deaths === null || snapshot.deaths > 0 ? h("div", { class: "meta" }, h("span", {}, "Deaths ", h("b", {}, snapshot.deaths === null ? "Unknown" : String(snapshot.deaths)))) : null),
    h("button", { id: "inventory-open", class: "btn invb", disabled: !snapshot.slots, onclick: () => openModal("inventory") }, h("span", {}, "Inventory"), h("kbd", {}, "E")),
    h("div", { class: "foot" }, h("span", { class: "model" }, advice ? `${modelLabel(snapshot)} · ${advice}` : modelLabel(snapshot)), active() ? stopButton() : null));
  return h("main", { id: "run-screen" }, left, aside);
}

function inventoryDialog() {
  const slots = agent?.slots;
  const texture = spriteImage("gui/container/inventory", 768, "inventory-texture px");
  const crafting = agent?.craftingSlots;
  const box = h("div", { class: "invwrap" }, texture, h("span", { class: "ttl" }, crafting ? "Crafting" : "Crafting unavailable"));
  if (slots) {
    const place = (slot: (typeof slots)[number], x: number, y: number, label: string) => {
      const cell = h("div", { class: `it${slot ? " occupied" : ""}`, role: "img", "aria-label": `${label}: ${slot ? `${slot.id.replace(/^minecraft:/, "").replace(/_/g, " ")}, ${slot.count}` : "empty"}` });
      cell.style.left = `${x * 3}px`; cell.style.top = `${y * 3}px`;
      if (slot) { cell.append(itemImage(slot.id, 48)); if (slot.count > 1) cell.append(h("b", {}, String(slot.count))); }
      box.append(cell);
    };
    for (let index = 0; index < 9; index++) place(slots[index] ?? null, 8 + 18 * index, 142, `Hotbar ${index + 1}`);
    for (let index = 9; index < 36; index++) place(slots[index] ?? null, 8 + 18 * ((index - 9) % 9), 84 + 18 * Math.floor((index - 9) / 9), `Inventory ${index - 8}`);
    place(slots[39] ?? null, 8, 8, "Head"); place(slots[38] ?? null, 8, 26, "Chest");
    place(slots[37] ?? null, 8, 44, "Legs"); place(slots[36] ?? null, 8, 62, "Feet"); place(slots[40] ?? null, 77, 62, "Offhand");
    if (crafting) {
      place(crafting[0] ?? null, 154, 28, "Crafting result");
      for (let index = 1; index < 5; index++) place(crafting[index] ?? null, 98 + 18 * ((index - 1) % 2), 18 + 18 * Math.floor((index - 1) / 2), `Crafting ${index}`);
    }
  }
  return h("dialog", { id: "inventory-dialog", class: "inventory-dialog raise", "aria-labelledby": "inventory-title", oncancel: (event: Event) => { event.preventDefault(); closeModal(); } },
    h("div", { class: "dialog-heading" }, h("h2", { id: "inventory-title" }, "Inventory"), h("button", { class: "btn", id: "inventory-close", onclick: closeModal }, "Close")),
    slots ? box : h("p", { class: "muted" }, "Inventory unavailable"));
}

let eventBanner: string | null = null, bannerTimer = 0;
let observedRun: string | null = null, observedDeaths: number | null = null, observedMilestones = new Set<number>();
function observeEvents() {
  if (!agent) return;
  if (agent.run !== observedRun) {
    observedRun = agent.run; observedDeaths = agent.deaths; observedMilestones = new Set(ladder.steps.map((_, index) => index).filter(index => ladder.done(index))); return;
  }
  let banner: string | null = null;
  if (observedDeaths !== null && agent.deaths !== null && agent.deaths > observedDeaths) banner = "Died";
  for (let index = 0; index < ladder.steps.length; index++) if (ladder.done(index) && !observedMilestones.has(index)) { observedMilestones.add(index); banner = ladder.steps[index]!.label; }
  observedDeaths = agent.deaths;
  if (banner && active()) {
    eventBanner = banner; window.clearTimeout(bannerTimer);
    bannerTimer = window.setTimeout(() => { eventBanner = null; render(); }, 3500);
  }
}
function presentationScreen() {
  const snapshot = agent!;
  const caption = liveThought ?? thoughts.at(-1)?.text;
  const action = plan.current();
  return h("div", { class: "pv", id: "presentation-screen" }, videoSurface(),
    h("div", { class: "ptop" },
      h("div", { class: "pchain" }, ladder.steps.length ? pathList(ladder, true) : null,
        h("p", {}, snapshot.won === true ? "Goal verified" : action?.label ?? "Awaiting plan")),
      h("div", { class: "pr" }, liveStatus(), h("div", { class: "presentation-vitals" }, ...vitals(snapshot.health, snapshot.food, true)), h("time", { class: "clock" }, clock(snapshot.elapsedMs)))),
    caption ? h("div", { class: "cap3" }, h("p", {}, caption, liveThought ? h("b", { class: "caret", "aria-hidden": "true" }) : null)) : null,
    eventBanner ? h("div", { class: "event-banner", role: "status" }, eventBanner) : null,
    h("button", { id: "present-exit", class: "pexit btn", onclick: leavePresentation }, "Exit (Esc)"));
}

function modelControls() {
  const options = models();
  const selected = selectedModel();
  const levels = selected?.reasoning_levels ?? [];
  const level = selected && selectedReasoning();
  const stale = level && !levels.includes(level);
  const modelSelect = h("select", { id: "model-select", disabled: busy || !options.length, onchange: (event: Event) => {
    prefs.model = (event.currentTarget as HTMLSelectElement).value;
    resetSharing();
    saveModelPreferences();
    startError = null;
    render();
  } }, h("option", { value: "", selected: !selected }, options.length ? "Choose a model" : "No models yet"),
    ...options.map(model => h("option", { value: `${model.provider}/${model.id}`, selected: model === selected }, model.name)));
  const effortSelect = h("select", { id: "reasoning-select", disabled: busy || (!levels.length && !stale),
    title: "Auto uses the provider’s default reasoning level.", "aria-invalid": String(!!stale),
    onchange: (event: Event) => {
      const value = (event.currentTarget as HTMLSelectElement).value;
      if (value !== "" && (!isReasoningLevel(value) || !levels.includes(value))) return;
      levelsByModel = { ...levelsByModel };
      if (value === "") delete levelsByModel[prefs.model];
      else levelsByModel[prefs.model] = value;
      saveModelPreferences();
      startError = null;
      render();
    },
  }, stale ? h("option", { value: "unavailable", disabled: true, selected: true }, "Unavailable") : null,
    h("option", { value: "", selected: !level }, "Auto"),
    ...levels.map(value => h("option", { value, selected: value === level }, REASONING_NAMES[value])));
  const field = (label: string, select: HTMLSelectElement) => h("div", { class: "sel-row" },
    h("label", { for: select.id }, label), h("div", { class: "select inset" }, select));
  return h("div", { class: "model-controls" }, field("Model", modelSelect), field("Reasoning", effortSelect));
}

function launcherScreen() {
  // Art routes require the local session established before setup is loaded.
  if (!launcher) return h("div", { class: "launch", id: "launcher-screen", role: "status" }, "Connecting to the local service…");
  const blocker = startBlocker();
  const selected = selectedModel();
  const goals = h("div", { class: "goals", role: "group", "aria-label": "Goal" });
  for (const goal of SURVIVAL_AGENT_GOALS) goals.append(h("button", { id: `goal-${goal}`, class: `g${prefs.goal === goal ? " sel" : ""}`, "aria-pressed": String(prefs.goal === goal), disabled: busy || !goalAllowed(continued, goal),
    onclick: () => {
      prefs.goal = goal;
      store.set("goal", goal); startError = null; render();
    } }, spriteImage(GOAL_ICONS[goal], 36), h("span", {}, GOAL_NAMES[goal])));
  return h("div", { class: "launch", id: "launcher-screen" }, h("div", { class: "lp raise" },
    h("h2", { class: continued ? "" : "sr-only" }, continued ? "Continue this world" : "New run"),
    continued ? h("div", { class: "continue-source" }, h("span", { class: "continued" }, "Continued"), h("span", {}, GOAL_NAMES[continued.goal]),
      h("button", { class: "btn", id: "detach-world", disabled: busy, onclick: newRun }, "New run")) : null,
    goals,
    prefs.goal === "custom" ? h("label", { class: "objective-field" }, "What should the player do?",
      h("input", { id: "objective", type: "text", class: "inset", maxLength: 500, autocomplete: "off", value: objective, disabled: busy,
        placeholder: "Build a shelter beside a river and sleep there",
        oninput: (e: Event) => { objective = (e.currentTarget as HTMLInputElement).value; startError = null; render(); } }),
      h("span", { class: "muted" }, "The model judges completion. The goal stays in local history.")) : null,
    prefs.goal === "beat_game" ? h("p", { class: "note" }, continued
      ? "Practice only. A verified victory requires a fresh world."
      : "Defeat the Ender Dragon and enter the exit portal in one run.") : null,
    modelControls(),
    preferenceError ? h("p", { class: "note bad", role: "alert" }, preferenceError) : null,
    h("details", { class: "opts", open: advancedOpen, ontoggle: (e: Event) => { advancedOpen = (e.currentTarget as HTMLDetailsElement).open; } },
      h("summary", {}, "Options", rememberWorld || wiki ? h("span", { class: "opt-count" }, String(Number(rememberWorld) + Number(wiki))) : null),
    selected ? h("p", { class: "muted", id: "context-limit", role: "status" }, contextLabel(selected.context_limits)) : null,
    h("label", { class: "check world-memory" },
      h("input", { id: "remember-world", type: "checkbox", checked: rememberWorld, disabled: busy || !selected,
        onchange: (event: Event) => { rememberWorld = (event.currentTarget as HTMLInputElement).checked; } }),
      continued ? "Share saved coordinates, if available, with this model and account. Save new locations too."
        : "Save observed locations for later runs in this world."),
    h("label", { class: "check wiki-choice" },
      h("input", { id: "use-wiki", type: "checkbox", checked: wiki, disabled: busy || !selected,
        onchange: (event: Event) => { wiki = (event.currentTarget as HTMLInputElement).checked; } }),
      h("span", {}, h("b", {}, "Allow Wiki lookups"), h("small", {}, "Only predefined public topics are requested; no game state is sent."))),
    ),
    h("p", { class: "note", id: "sharing-notice" },
      jev?.connected ? "Goal, position, inventory and observations go to OpenAI and Jev."
        : !jev ? "Goal, position, inventory and observations go to OpenAI, and possibly Jev."
        : "Goal, position, inventory and observations go to OpenAI.",
      " Charges may apply."),
    h("button", { id: "start-run", class: "go", disabled: !!blocker || busy, onclick: () => void start() }, busy ? "Starting…" : "Start run"),
    startError ? h("div", { class: "blocker bad", role: "alert" }, startError) : null,
    blocker ? h("div", { class: "blocker", role: "status" }, h("span", {}, blocker),
      !readinessFresh || !launcher.eulaAccepted || readiness?.checks.some(check => !check.ready) || !models().length
        ? h("button", { class: "text-button", id: "blocker-settings", onclick: () => openModal("settings") }, "Settings") : null) : null));
}

function settingsDialog() {
  const auth: AuthState | undefined = launcher?.auth;
  const lock = setupLocked(), jevLocked = lock || jev?.source === "environment";
  const section = (title: string, ...children: (Node | null)[]) => h("section", {}, h("h3", {}, title), ...children);
  const login = auth?.login;
  const dialog = h("dialog", { id: "settings-dialog", class: "settings raise", "aria-labelledby": "settings-title", oncancel: (event: Event) => { event.preventDefault(); closeModal(); } },
    h("div", { class: "dialog-heading" }, h("h2", { id: "settings-title" }, "Settings"), h("button", { class: "btn", id: "settings-close", onclick: closeModal }, "Close")),
    section("OpenAI",
      h("p", { class: "muted" }, auth?.account_label ? `Connected: ${auth.account_label}` : auth?.authenticated ? "Connected" : auth?.status === "discovering" ? "Discovering models…" : "Not connected"),
      h("div", { class: "row" },
        !auth?.authenticated ? h("button", { class: "btn", id: "connect-openai", disabled: lock, onclick: () => void command("/v1/auth/login", { mode: "browser" }) }, "Connect in browser") : null,
        !auth?.authenticated ? h("button", { class: "btn", id: "device-openai", disabled: lock, onclick: () => void command("/v1/auth/login", { mode: "device" }) }, "Use device code") : null,
        auth?.authenticated ? h("button", { class: "btn", id: "refresh-models", disabled: lock, onclick: () => void command("/v1/auth/refresh") }, "Refresh models") : null,
        auth?.authenticated ? h("button", { class: "btn", id: "disconnect-openai", disabled: lock, onclick: () => void command("/v1/auth/logout") }, "Disconnect") : null),
      login ? h("div", { class: "flow", id: `login-${login.id}` }, h("p", {}, login.instructions ?? ""),
        login.url ? h("a", { class: "btn", href: login.url, target: "_blank", rel: "noopener noreferrer" }, "Continue in browser") : null,
        login.prompt ? h("form", { class: "auth-input", onsubmit: (event: Event) => {
          event.preventDefault(); const input = document.getElementById("auth-input") as HTMLInputElement | null;
          if (input) { const value = input.value; input.value = ""; void command("/v1/auth/input", { login_id: login.id, value }); }
        } }, h("label", { for: "auth-input" }, login.prompt.label), h("div", { class: "row" },
          h("input", { type: login.prompt.secret ? "password" : "text", id: "auth-input", autocomplete: "off", required: !login.prompt.allow_empty, disabled: lock }),
          h("button", { class: "btn", type: "submit", disabled: lock }, "Submit"))) : null,
        h("button", { class: "btn", id: "cancel-auth", disabled: lock, onclick: () => void command("/v1/auth/cancel", { login_id: login.id }) }, "Cancel")) : null,
      auth?.error ? h("p", { class: "bad", role: "alert" }, auth.error) : null),
    section("Jev", h("p", { class: "muted" }, jev ? jev.connected ? jev.source === "environment" ? "Connected (environment)" : "Connected" : "Not connected" : "Unknown"),
      h("form", { class: "jev-form", onsubmit: (event: Event) => {
        event.preventDefault(); const input = document.getElementById("jev-key") as HTMLInputElement | null;
        if (input?.value.trim()) { const key = input.value.trim(); input.value = ""; void saveJevKey(key); }
      } }, h("label", { for: "jev-key" }, "Jev key"), h("div", { class: "row" },
        h("input", { type: "password", autocomplete: "off", spellcheck: false, id: "jev-key", maxLength: 512, required: true, disabled: jevLocked }),
        h("button", { class: "btn", type: "submit", id: "save-jev", disabled: jevLocked }, "Save"),
        h("button", { class: "btn", type: "button", id: "remove-jev", disabled: jevLocked || !jev?.connected, onclick: () => void removeJevKey() }, "Remove")))),
    section("Minecraft", readiness && readinessFresh ? h("ul", { class: "checks" }, ...readiness.checks.map(check => h("li", { class: check.ready ? "ok" : "missing", "data-key": check.id },
      h("span", { class: "check-symbol", "aria-hidden": "true" }, check.ready ? "✓" : "✗"), h("span", { class: "sr-only" }, check.ready ? "Ready: " : "Not ready: "), check.label)))
      : h("p", { class: "muted", role: "status" }, setupError ?? "Checking readiness…"),
      launcher && !launcher.eulaAccepted ? h("label", { class: "check" }, h("input", { type: "checkbox", id: "eula", disabled: lock }), "I accept the ",
        h("a", { href: "https://www.minecraft.net/en-us/eula", target: "_blank", rel: "noopener noreferrer" }, "Minecraft EULA")) : null,
      h("div", { class: "row" }, h("button", { class: "btn", id: "prepare-server", disabled: lock || !!launcher?.preparing, onclick: () => {
        const checkbox = document.getElementById("eula") as HTMLInputElement | null;
        if (launcher?.eulaAccepted || checkbox?.checked) void command("/v1/server/prepare", { accept_eula: true });
        else { checkbox?.focus(); requestError = "Accept the Minecraft EULA to prepare the server."; render(); }
      } }, launcher?.preparing ? "Preparing…" : launcher?.eulaAccepted ? "Prepare server again" : "Accept and prepare"),
      h("button", { class: "btn", id: "refresh-readiness", disabled: busy, onclick: () => void refreshSetup() }, "Check again")),
      launcher?.preparationError ? h("p", { class: "bad", role: "alert" }, launcher.preparationError) : null),
    section("About", h("p", { class: "muted" }, "Fonts: ", h("a", { href: "/licenses/Nunito-LICENSE.txt", target: "_blank", rel: "noopener" }, "Nunito"), " · ",
        h("a", { href: "/licenses/Pixelify-Sans-LICENSE.txt", target: "_blank", rel: "noopener" }, "Pixelify Sans"), ". Minecraft artwork is read from your own installation.")),
    requestError || connectionError ? h("p", { class: "bad", role: "alert" }, requestError ?? connectionError) : null);
  return dialog;
}
async function saveJevKey(key: string) {
  if (setupLocked() || jev?.source === "environment") return;
  busy = true; requestError = null; render();
  try { jev = await saveJev(key); } catch (error) { requestError = errorText(error, "Could not save the key."); }
  finally { busy = false; render(); }
}
async function removeJevKey() {
  if (setupLocked() || jev?.source === "environment") return;
  busy = true; requestError = null; render();
  try { jev = await removeJev(); } catch (error) { requestError = errorText(error, "Could not remove the key."); }
  finally { busy = false; render(); }
}

let rendering = false;
function render() {
  if (rendering) return;
  rendering = true;
  try {
    observeEvents();
    const feedPositions = ["live-feed", "replay-feed"].map(id => {
      const node = document.getElementById(id);
      return { id, node, top: node?.scrollTop ?? 0, height: node?.scrollHeight ?? 0 };
    });
    const running = !!agent && (active() || agent.phase === "ended" && dismissedEnd !== endId() && endId() !== null);
    const screen = h("div", { class: `H${presentation ? " presenting" : ""}`, id: "hearth" });
    if (presentation && running) screen.append(presentationScreen());
    else { if (presentation) presentation = false; screen.append(header(), running ? runScreen() : launcherScreen()); }
    const dialog = modal === "settings" ? settingsDialog() : modal === "inventory" ? inventoryDialog()
      : modal === "history" ? history.view(closeModal, openReplay, continueRun, reconnectControl, changesLocked())
      : modal === "plan" ? h("dialog", { class: "raise plan-dialog", "aria-labelledby": "plan-title",
        oncancel: (e: Event) => { e.preventDefault(); closeModal(); } },
        h("div", { class: "dialog-heading" }, h("h2", { id: "plan-title" }, "Player plan"),
          h("button", { class: "btn", onclick: closeModal }, "Close")), plan.diagram(Infinity))
      : modal === "replay" ? replay.view(closeModal, () => openModal("history"), continueRun, reconnectControl, changesLocked()) : null;
    if (dialog) screen.append(dialog);
    if ((requestError || connectionError) && modal !== "settings" && !presentation) screen.append(h("div", { class: "toast", role: "alert" },
      h("span", {}, requestError ?? connectionError), h("button", { class: "text-button", onclick: () => { requestError = null; connectionError = null; render(); } }, "Dismiss")));
    reconcile(root!, [screen]);
    const picture = document.getElementById("live-picture");
    if (picture && !picture.contains(frame)) picture.append(frame);
    if (!running && video.run !== null) video.setRun(null);
    for (const prior of feedPositions) {
      const node = document.getElementById(prior.id);
      if (!node) continue;
      const state = prior.id === "live-feed" ? feedState : replay.feed;
      if (state.prepending) { node.scrollTop = prior.top + node.scrollHeight - prior.height; state.prepending = false; }
      else if (state.stick && prior.id === "live-feed") node.scrollTop = node.scrollHeight;
      else if (node === prior.node) node.scrollTop = prior.top;
    }
    if (modal === "replay") replay.mount();
    const mountedDialog = root!.querySelector<HTMLDialogElement>("dialog");
    if (mountedDialog && !mountedDialog.open) mountedDialog.showModal();
  } finally { rendering = false; }
}
render();
void connect();
