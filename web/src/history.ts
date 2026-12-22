import { SURVIVAL_AGENT_GOALS, type SurvivalAgentGoal } from "../../src/shared/goals.ts";
import type { SurvivalRun } from "../../src/shared/gui.ts";
import { fetchHistory } from "./api.ts";
import { deaths, duration, modelLabel, resultLabel } from "./components.ts";
import { h } from "./dom.ts";
import { GOAL_NAMES } from "./milestones.ts";
import { recoveryNotice, type ReconnectControl } from "./reconnect.ts";

function dayGroup(startedAt: string) {
  const date = new Date(startedAt), today = new Date();
  const day = new Date(date.getFullYear(), date.getMonth(), date.getDate()).getTime();
  const midnight = new Date(today.getFullYear(), today.getMonth(), today.getDate()).getTime();
  const yesterday = new Date(today.getFullYear(), today.getMonth(), today.getDate() - 1).getTime();
  return day >= midnight ? "Today" : day >= yesterday ? "Yesterday" : "Earlier";
}

export class HistoryView {
  private items: SurvivalRun[] = [];
  private next: string | null = null;
  private goal: SurvivalAgentGoal | "" = "";
  private loading = false;
  private error: string | null = null;
  private controller: AbortController | null = null;
  constructor(private readonly changed: () => void) {}

  open() { void this.load(true); }
  close() { this.controller?.abort(); this.controller = null; this.loading = false; }
  async load(reset = false) {
    this.controller?.abort();
    const controller = this.controller = new AbortController();
    if (reset) { this.items = []; this.next = null; }
    this.loading = true; this.error = null; this.changed();
    try {
      const page = await fetchHistory(this.goal, reset ? null : this.next, AbortSignal.any([controller.signal, AbortSignal.timeout(15000)]));
      if (this.controller !== controller) return;
      this.items = reset ? page.items : this.items.concat(page.items);
      this.next = page.next;
    } catch (error) {
      if (!controller.signal.aborted) this.error = error instanceof Error ? error.message : "History could not be loaded.";
    } finally { if (this.controller === controller) { this.loading = false; this.changed(); } }
  }

  view(close: () => void, replay: (id: string) => void, continueRun: (run: SurvivalRun) => void,
      reconnect: ReconnectControl, locked = false) {
    const dialog = h("dialog", { id: "history-dialog", class: "history-dialog raise", "aria-labelledby": "history-title",
      oncancel: (event: Event) => { event.preventDefault(); close(); } },
    h("div", { class: "dialog-heading" }, h("h2", { id: "history-title" }, "History"),
      h("button", { class: "btn", id: "history-close", onclick: close }, "Close")),
    h("div", { class: "history-filter sel-row" }, h("label", { for: "history-goal" }, "Goal"),
      h("div", { class: "select inset" }, h("select", { id: "history-goal", onchange: (event: Event) => {
        this.goal = (event.currentTarget as HTMLSelectElement).value as SurvivalAgentGoal | ""; void this.load(true);
      } }, h("option", { value: "", selected: !this.goal }, "All goals"), ...SURVIVAL_AGENT_GOALS.map(goal => h("option", { value: goal, selected: this.goal === goal }, GOAL_NAMES[goal]))))));
    const content = h("div", { id: "history-list", class: "history-list", "aria-busy": String(this.loading) });
    let previous = "";
    for (const run of this.items) {
      const group = dayGroup(run.startedAt);
      const notice = recoveryNotice(run);
      if (group !== previous) { content.append(h("h3", { class: "history-group", "data-key": `group-${group}` }, group)); previous = group; }
      content.append(h("article", { class: "history-run", "data-key": run.run },
        h("div", { class: "history-facts" },
          h("h3", {}, run.objective ?? GOAL_NAMES[run.goal], run.continuedFrom ? h("span", { class: "continued" }, "Continued") : null),
          h("p", { class: "muted" }, run.strategy === "model" ? `With model · ${modelLabel(run)}` : "Player only"),
          h("p", { class: "history-outcome" }, notice?.title ?? resultLabel(run.result, run.won), h("span", { class: "muted" }, ` · ${duration(run.durationMs)} · ${deaths(run.deaths)}`)),
          h("time", { class: "muted", dateTime: run.startedAt }, new Date(run.startedAt).toLocaleString("en", { month: "short", day: "numeric", hour: "numeric", minute: "2-digit" })),
          notice ? h("p", {}, notice.detail) : null,
          notice?.request ? reconnect(notice.request) : null),
        h("div", { class: "history-actions" }, h("button", { class: "btn", id: `watch-${run.run}`, onclick: () => replay(run.run) }, "Watch replay"),
          run.canContinue ? h("button", { class: "btn", disabled: locked, title: locked ? "A run is already in progress." : "", onclick: () => continueRun(run) },
            notice ? "Continue with new settings" : "Continue this world") : null)));
    }
    if (this.loading) content.append(h("p", { class: "muted history-status", role: "status" }, "Loading history…"));
    else if (!this.items.length && !this.error) content.append(h("p", { class: "muted history-status", role: "status" }, this.goal ? "No runs for this goal." : "No runs yet."));
    if (this.error) content.append(h("div", { class: "history-status" }, h("p", { class: "bad", role: "alert" }, this.error),
      h("button", { class: "btn", onclick: () => void this.load(!this.items.length) }, "Try again")));
    else if (this.next) content.append(h("button", { id: "history-more", class: "btn history-more", disabled: this.loading, onclick: () => void this.load() }, "Show earlier"));
    dialog.append(content);
    return dialog;
  }
}
