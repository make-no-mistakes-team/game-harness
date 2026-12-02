import "@fontsource/jura/latin-500.css";
import "@fontsource/jura/latin-700.css";
import "@fontsource/jura/cyrillic-500.css";
import "@fontsource/jura/cyrillic-700.css";
import "@fontsource/ibm-plex-mono/latin-400.css";
import "@fontsource/ibm-plex-mono/latin-500.css";
import "@fontsource/ibm-plex-mono/cyrillic-400.css";
import "@fontsource/ibm-plex-mono/cyrillic-500.css";
import "./styles.css";
import { fetchState, mutate, openSession } from "./api.ts";
import { SurvivalAgentView } from "./survival-agent-view.ts";
import type { AuthState } from "../../src/shared/auth-types.ts";

const root = document.querySelector<HTMLDivElement>("#app");
if (!root) throw new Error("Application mount is missing.");
root.innerHTML = `
<a class="skip-link" href="#run-controls">Skip to run controls</a>
<main class="workspace">
  <header class="workspace-header">
    <h1>GameHarness</h1>
    <span id="connection" role="status">Connecting to local service…</span>
    <nav aria-label="Workspace">
      <button id="reconnect" class="quiet" type="button">Reconnect</button>
      <button id="settings-open" type="button">Settings</button>
      <button id="sidebar-toggle" class="quiet" type="button" aria-expanded="true" aria-controls="context-panel">Hide panel</button>
    </nav>
  </header>
  <div id="connection-error" class="notice error" role="alert" hidden></div>
  <div id="request-error" class="notice error" role="alert" hidden></div>
  <div class="work-area" id="work-area">
    <div class="player-pane">
      <section class="game-console" aria-labelledby="player-view-title">
        <div class="console-topline">
          <h2 id="player-view-title">Minecraft <span class="muted">· Player view</span></h2>
          <span class="console-mode">Read-only</span>
          <span id="survival-agent-video-status" role="status" hidden></span>
        </div>
        <div class="viewer" id="viewer">
          <img id="survival-agent-video" width="960" height="540" alt="Read-only gameplay from GameHarness" draggable="false" hidden>
          <p class="viewer-empty" id="survival-agent-video-message">Waiting for agent status</p>
        </div>
        <div class="viewer-foot" id="survival-agent-video-controls" hidden>
          <p id="survival-agent-video-detail"></p>
          <button id="survival-agent-video-retry" type="button" hidden>Reconnect video</button>
        </div>
      </section>
      <section class="run-toolbar" id="run-controls" aria-label="Run controls" tabindex="-1">
        <div class="run-control-state">
          <strong id="survival-agent-phase" role="status">Checking agent status…</strong>
          <p id="survival-agent-hint"></p>
          <p id="survival-agent-control-error" class="error" role="alert" hidden></p>
        </div>
        <div class="button-row">
          <button id="survival-agent-check" type="button" hidden>Check status</button>
          <button id="survival-agent-choose" class="primary" type="button">Choose goal</button>
          <button id="survival-agent-stop" class="danger" type="button" hidden disabled>Stop agent</button>
        </div>
      </section>
      <section class="lan-controls" id="survival-agent-lan-controls" aria-label="Shared Minecraft world" hidden>
        <p id="survival-agent-lan-notice" class="field-help" hidden></p>
        <div id="survival-agent-host-choice" class="host-choice" hidden>
          <h2>The host left the world</h2>
          <p>Continue playing in the saved world?</p>
          <label class="check-row"><input id="survival-agent-remember-choice" type="checkbox"><span>Remember for this world</span></label>
          <div class="button-row">
            <button id="survival-agent-continue" class="primary" type="button">Continue</button>
            <button id="survival-agent-end" type="button">End run</button>
          </div>
        </div>
        <div id="survival-agent-world-join" class="world-join" hidden>
          <div>
            <h2>Rejoin the shared world</h2>
            <p id="shared-address-help">Paste the address into Minecraft under Multiplayer → Direct Connection.</p>
          </div>
          <div class="world-address">
            <label for="survival-agent-shared-address">Server address</label>
            <input id="survival-agent-shared-address" class="shared-address" type="text" aria-describedby="shared-address-help" readonly spellcheck="false">
          </div>
          <button id="survival-agent-world-close" class="quiet" type="button">Save and close world</button>
        </div>
      </section>
    </div>
    <aside class="context-panel" id="context-panel" aria-label="Current goal and player">
      <section class="run-goal">
        <h2 id="survival-agent-goal-heading">Current goal</h2>
        <p id="survival-agent-task" aria-live="polite">Waiting for agent status</p>
        <details id="live-goal-editor" hidden>
          <summary>Change goal</summary>
          <form id="live-goal-form">
            <label for="live-goal">New goal</label>
            <div class="live-goal-fields">
              <select id="live-goal" required></select>
              <button id="live-goal-apply" type="submit">Set goal</button>
            </div>
          </form>
        </details>
        <p id="live-goal-status" class="field-help" role="status"></p>
      </section>
      <section id="survival-agent-activity" hidden>
        <h2 id="survival-agent-action-heading">Agent activity</h2>
        <p id="survival-agent-action"></p>
      </section>
      <section id="model-decision" hidden>
        <h2>Model decision</h2>
        <p id="model-decision-summary"></p>
        <p id="model-decision-status" class="field-help"></p>
      </section>
      <section id="survival-agent-vitals" hidden>
        <h2 id="survival-agent-vitals-heading">Player</h2>
        <dl class="player-vitals">
          <div><dt>Health</dt><dd id="survival-agent-health"></dd></div>
          <div><dt>Food</dt><dd id="survival-agent-food"></dd></div>
          <div id="survival-agent-deaths-row"><dt>Deaths</dt><dd id="survival-agent-deaths"></dd></div>
        </dl>
      </section>
      <section id="survival-agent-strategy-summary" hidden>
        <h2>Strategy</h2>
        <p id="survival-agent-model"></p>
        <p id="survival-agent-strategy-outcome" class="muted" hidden></p>
      </section>
    </aside>
  </div>
</main>
<dialog id="settings-dialog" aria-labelledby="settings-title">
  <div class="dialog-header">
    <h2 id="settings-title">Settings</h2>
    <button id="settings-close" class="quiet" type="button">Close</button>
  </div>
  <div class="dialog-body settings-grid">
    <section aria-labelledby="survival-agent-heading">
      <h3 id="survival-agent-heading" tabindex="-1">Minecraft Survival Agent</h3>
      <form id="survival-agent-form" class="agent-form">
        <div class="field">
          <label for="survival-agent-strategy">Agent strategy</label>
          <select id="survival-agent-strategy" required>
            <option value="deterministic" selected>Deterministic (no model)</option><option value="model">Model</option>
          </select>
        </div>
        <div id="survival-agent-model-field" class="field" hidden>
          <label for="survival-agent-model-input">Strategy model</label>
          <select id="survival-agent-model-input" disabled><option value="">Connect OpenAI first</option></select>
        </div>
        <p id="survival-agent-strategy-disclosure" class="field-help" hidden>Model strategy sends your goal, inventory, player status, visible environment and task queue to the selected provider through your connected account. Requests count toward your account usage. The player continues without a reply.</p>
        <div class="field">
          <label for="survival-agent-world-source">World</label>
          <select id="survival-agent-world-source">
            <option value="new">New world</option><option value="saved">Existing save</option><option value="lan">Join a LAN world</option>
          </select>
        </div>
        <div id="survival-agent-world-field" class="world-fields" hidden>
          <div class="field">
            <label for="survival-agent-world">Existing world folder</label>
            <input id="survival-agent-world" class="path-input" placeholder="~/.minecraft/saves/My World" maxlength="4096" autocomplete="off" spellcheck="false" aria-describedby="survival-agent-world-help" disabled>
            <p id="survival-agent-world-help" class="field-help">Close the world in Minecraft first. After a clean stop, changes are saved here and the previous save is backed up.</p>
          </div>
        </div>
        <div id="survival-agent-lan-field" class="world-fields" hidden>
          <div class="field">
            <label for="survival-agent-lan-profile">Agent profile</label>
            <select id="survival-agent-lan-profile">
              <option value="guest">Local LAN guest</option>
              <option value="launcher">Official Launcher profile</option>
            </select>
          </div>
          <div class="lan-fields">
            <div class="field">
              <label for="survival-agent-lan-port">LAN port</label>
              <input id="survival-agent-lan-port" class="path-input" type="number" min="1" max="65535" step="1" aria-describedby="survival-agent-lan-help" disabled>
            </div>
            <div class="field" id="survival-agent-lan-save-field">
              <label for="survival-agent-lan-folder">Save folder <span class="muted">(optional)</span></label>
              <input id="survival-agent-lan-folder" class="path-input" placeholder="~/.minecraft/saves/My World" maxlength="4096" autocomplete="off" spellcheck="false" aria-describedby="survival-agent-lan-folder-help" disabled>
            </div>
          </div>
          <p id="survival-agent-lan-help" class="field-help">Open the world to LAN on this computer and enter the port shown in chat.</p>
          <p id="survival-agent-guest-help" class="field-help">HarnessAgent can rejoin under the same local name while the host keeps this world open.</p>
          <div class="agent-form" id="survival-agent-lan-handoff">
          <p id="survival-agent-lan-folder-help" class="field-help">Select a different Launcher profile for the agent. To continue after the host leaves, enter this world's save folder and use <strong>Prepare server</strong> under Isolated Minecraft world.</p>
          <div class="field">
            <label for="survival-agent-lan-policy">When the host leaves</label>
            <select id="survival-agent-lan-policy" disabled>
              <option value="">Saved preference (ask by default)</option>
              <option value="ask">Ask whether to continue</option>
              <option value="continue">Continue automatically</option>
              <option value="end">End the run</option>
            </select>
          </div>
          <label class="check-row"><input id="survival-agent-lan-remember" type="checkbox" disabled><span>Save preference for this world</span></label>
          </div>
        </div>
        <div class="field">
          <label for="survival-agent-goal">Agent goal</label>
          <div class="input-row">
            <select id="survival-agent-goal" required></select>
            <button id="survival-agent-start" type="submit" class="primary" disabled>Start in new world</button>
          </div>
        </div>
        <p id="survival-agent-start-status" class="field-help" role="status" hidden></p>
        <p id="survival-agent-start-error" class="error" role="alert" hidden></p>
        <button id="survival-agent-start-check" type="button" hidden>Check status</button>
      </form>
    </section>
    <div class="settings-services">
      <section>
        <h3>OpenAI connection</h3>
        <p id="account-description">Connect your own account to discover models.</p>
        <div class="button-row">
          <button id="login-browser" type="button">Connect in browser</button>
          <button id="login-device" type="button">Use device code</button>
          <button id="refresh-models" type="button" hidden>Refresh models</button>
          <button id="logout" type="button" hidden>Disconnect account</button>
        </div>
        <div id="login-flow" hidden>
          <p id="login-instructions"></p>
          <a id="authorize-link" class="button primary" target="_blank" rel="noopener noreferrer" hidden>Continue in browser</a>
          <form id="auth-form" class="field" hidden>
            <label id="auth-input-label" for="auth-input">Authorization response</label>
            <div class="input-row">
              <input id="auth-input" autocomplete="off" spellcheck="false" maxlength="16000">
              <button id="auth-submit" type="submit">Submit response</button>
            </div>
          </form>
          <button id="cancel-login" type="button">Cancel authorization</button>
        </div>
        <p id="auth-error" class="error" role="alert" hidden></p>
      </section>
      <section>
        <h3>Isolated Minecraft world</h3>
        <p>Minecraft uses your official Launcher profile.</p>
        <p id="world-description" role="status">Checking EULA consent.</p>
        <label id="eula-row" class="check-row">
          <input id="eula" type="checkbox">
          <span>I accept the <a href="https://www.minecraft.net/en-us/eula" target="_blank" rel="noopener noreferrer">Minecraft EULA</a> for this local server.</span>
        </label>
        <button id="prepare-game" type="button" disabled>Prepare server</button>
        <p id="game-error" class="error" role="alert" hidden></p>
      </section>
      <section class="license-links" aria-label="Font licenses">
        <a href="/licenses/Jura-LICENSE.txt" target="_blank" rel="noopener noreferrer">Jura license</a>
        <a href="/licenses/IBM-Plex-Mono-LICENSE.txt" target="_blank" rel="noopener noreferrer">IBM Plex Mono license</a>
      </section>
    </div>
  </div>
</dialog>`;

function el<T extends HTMLElement = HTMLElement>(id: string): T {
  const node = document.getElementById(id);
  if (!node) throw new Error(`Missing interface element: ${id}`);
  return node as T;
}
function text(id: string, value: string) {
  const node = el(id);
  if (node.textContent !== value) node.textContent = value;
}
function errorText(id: string, value: string | null) { text(id, value ?? ""); el(id).hidden = !value; }
const dialog = el<HTMLDialogElement>("settings-dialog");
let dialogOrigin: HTMLElement | null = null;
function openSettings() { if (!dialog.open) { dialogOrigin = document.activeElement as HTMLElement; dialog.showModal(); } }
function closeSettings() { dialog.close(); }
dialog.addEventListener("close", () => {
  const origin = dialogOrigin;
  dialogOrigin = null;
  (origin && !origin.closest("[hidden]") && !origin.matches(":disabled") ? origin : el("run-controls"))
    .focus({ preventScroll: true });
});
el("settings-open").addEventListener("click", openSettings);
el("settings-close").addEventListener("click", closeSettings);
el("sidebar-toggle").addEventListener("click", () => {
  const panel = el("context-panel"); panel.hidden = !panel.hidden;
  el("work-area").classList.toggle("panel-hidden", panel.hidden);
  el("sidebar-toggle").setAttribute("aria-expanded", String(!panel.hidden));
  text("sidebar-toggle", panel.hidden ? "Show panel" : "Hide panel");
});
let state: Awaited<ReturnType<typeof fetchState>> | null = null;
let online = false, pending = false, generation = 0, timer = 0;
const agent = new SurvivalAgentView({ el, text, errorText, openSettings, closeSettings, updateControls });
function updateControls() {
  const busy = pending || !online || agent.locksModel;
  for (const id of ["login-browser", "login-device", "logout", "refresh-models"]) el<HTMLButtonElement>(id).disabled = busy;
  el<HTMLButtonElement>("prepare-game").disabled = busy || !!state?.preparing ||
    !(state?.eulaAccepted || el<HTMLInputElement>("eula").checked);
  el<HTMLButtonElement>("cancel-login").disabled = pending || !online;
  el<HTMLButtonElement>("auth-submit").disabled = pending || !online || !state?.auth.login?.prompt;
}
function renderAuth(auth: AuthState) {
  agent.setAuth(auth);
  text("account-description", auth.account_label ? `Connected to ${auth.account_label}` :
    auth.status === "discovering" ? "Discovering models…" : "Connect your own account to discover models.");
  const login = auth.login;
  el("login-flow").hidden = !login;
  el("logout").hidden = el("refresh-models").hidden = !auth.authenticated;
  text("login-instructions", login?.instructions ?? "");
  const link = el<HTMLAnchorElement>("authorize-link"); link.hidden = !login?.url;
  if (login?.url) link.href = login.url; else link.removeAttribute("href");
  el("auth-form").hidden = !login?.prompt;
  const input = el<HTMLInputElement>("auth-input");
  input.type = login?.prompt?.secret ? "password" : "text";
  input.required = !login?.prompt?.allow_empty;
  text("auth-input-label", login?.prompt?.label ?? "Authorization response");
  errorText("auth-error", auth.error);
}
async function refresh(epoch: number) {
  try {
    const next = await fetchState();
    if (epoch !== generation) return;
    state = next; online = true;
    text("connection", "Local service connected");
    errorText("connection-error", null);
    renderAuth(next.auth);
    el("eula-row").hidden = next.eulaAccepted;
    text("world-description", next.preparing ? "Preparing the Minecraft server…" : next.eulaAccepted ? "Minecraft EULA consent saved." : "Accept the EULA before preparing the server.");
    errorText("game-error", next.preparationError);
    agent.setServerConflict(next.preparing ? "Wait for server preparation to finish." : !next.eulaAccepted ? "Accept the Minecraft EULA and prepare the server first." : null);
    agent.connect();
  } catch (error) {
    if (epoch !== generation) return;
    online = false; text("connection", "Local service unavailable");
    errorText("connection-error", error instanceof Error ? error.message : "Reconnect to inspect local state.");
    agent.disconnect();
  } finally {
    if (epoch === generation) { updateControls(); timer = window.setTimeout(() => void refresh(epoch), 1500); }
  }
}
async function connect() {
  const epoch = ++generation; window.clearTimeout(timer); online = false; updateControls();
  text("connection", "Connecting to local service…");
  errorText("connection-error", null);
  try { await openSession(); if (epoch !== generation) return; errorText("request-error", null); await refresh(epoch); }
  catch (error) {
    if (epoch !== generation) return;
    errorText("connection-error", error instanceof Error ? error.message : "Reconnect to the local service.");
    text("connection", "Local service unavailable");
    agent.disconnect();
  }
}
async function command(path: string, body: unknown = {}) {
  if (pending || !online) return;
  pending = true; updateControls(); errorText("request-error", null);
  try { await mutate(path, body); }
  catch (error) { errorText("request-error", error instanceof Error ? error.message : "Check local state before retrying."); }
  finally { pending = false; window.clearTimeout(timer); await refresh(generation); }
}
el("reconnect").addEventListener("click", () => void connect());
for (const [id, mode] of [["login-browser", "browser"], ["login-device", "device"]])
  el(id!).addEventListener("click", () => void command("/v1/auth/login", { mode }));
el("logout").addEventListener("click", () => void command("/v1/auth/logout"));
el("refresh-models").addEventListener("click", () => void command("/v1/auth/refresh"));
el("cancel-login").addEventListener("click", () => { if (state?.auth.login) void command("/v1/auth/cancel", { login_id: state.auth.login.id }); });
el("auth-form").addEventListener("submit", event => {
  event.preventDefault(); if (!state?.auth.login) return;
  const input = el<HTMLInputElement>("auth-input"), value = input.value; input.value = "";
  void command("/v1/auth/input", { login_id: state.auth.login.id, value });
});
el("eula").addEventListener("change", updateControls);
el("prepare-game").addEventListener("click", () => void command("/v1/server/prepare", { accept_eula: !!state?.eulaAccepted || el<HTMLInputElement>("eula").checked }));
void connect();
