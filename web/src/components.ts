import type { ReasoningLevel, SurvivalAgentSnapshot, SurvivalThought } from "../../src/shared/goals.ts";
import { spriteImage } from "./art.ts";
import { h } from "./dom.ts";
import type { Ladder } from "./milestones.ts";

export const REASONING_NAMES: Record<ReasoningLevel, string> = {
  minimal: "Minimal", low: "Low", medium: "Medium", high: "High", xhigh: "Extra high", max: "Max",
};

export function modelLabel(run: { model: string | null; reasoning?: ReasoningLevel },
    catalog: readonly { provider: string; id: string; name: string }[] = []) {
  const entry = catalog.find(model => `${model.provider}/${model.id}` === run.model);
  const name = entry?.name ?? run.model ?? "Unknown";
  return run.reasoning ? `${name} · ${REASONING_NAMES[run.reasoning]} reasoning` : name;
}

export const clock = (ms: number) => {
  const total = Math.max(0, Math.floor(ms / 1000));
  return `${Math.floor(total / 3600)}:${String(Math.floor(total % 3600 / 60)).padStart(2, "0")}:${String(total % 60).padStart(2, "0")}`;
};
export const duration = (ms: number | null) => {
  if (ms === null) return "Unknown";
  const seconds = Math.floor(ms / 1000), minutes = Math.floor(seconds / 60), hours = Math.floor(minutes / 60);
  return hours ? `${hours}h ${minutes % 60}m` : minutes ? `${minutes}m ${seconds % 60}s` : `${seconds}s`;
};
export const deaths = (value: number | null) => value === null ? "Deaths Unknown" : `${value} ${value === 1 ? "death" : "deaths"}`;

export function savingLabel(snapshot: Pick<SurvivalAgentSnapshot, "status" | "phase">) {
  if (snapshot.phase !== "stopping") return null;
  return snapshot.status === "Saving the world and verifying the goal." ? "Verifying" : "Saving";
}

export function activityLabel(status: string) {
  const wait = /^waiting for furnace \((\d+)s\)$/.exec(status);
  if (wait) return +wait[1]! > 0 ? `Furnace · ${wait[1]}s remaining` : "Checking the furnace";
  if (status.startsWith("awaiting route")) return "Waiting for a route";
  if (status === "using inventory/workstation") return "Using the inventory";
  if (/^walking overland to -?\d+, -?\d+, -?\d+$/i.test(status)) return "Walking overland";
  if (/^navigating to -?\d+, -?\d+, -?\d+$/i.test(status)) return "Navigating";
  if (/^crossing to observed land at -?\d+, -?\d+, -?\d+$/i.test(status)) return "Crossing to land";
  const firm = /^returning to firm ground for (.+)$/i.exec(status);
  if (firm) return "Finding firm ground";
  const dig = /^descending to y=(-?\d+) for (.+)$/i.exec(status);
  if (dig) return `Digging down for ${dig[2]}`;
  if (!status || status === "Playing Survival.") return "";
  return status[0]!.toUpperCase() + status.slice(1);
}

/** Presentation is transient. The full thought feed stays available to the operator. */
export function presentationCaption(live: string | null, latest: Pick<SurvivalThought, "atMs" | "text"> | undefined,
    elapsedMs: number, planAtMs: number) {
  if (live) return live;
  // Publication precedes the matching actor acknowledgment by a poll or two.
  if (!latest || latest.atMs + 1500 < planAtMs) return null;
  const readingMs = Math.max(6400, Math.min(20_000, latest.text.length * 75));
  return elapsedMs - latest.atMs < readingMs ? latest.text : null;
}

export function firstGameplayTime(start: number | undefined, videoOffsetMs: number | null, lengthMs: number) {
  if (start === undefined || videoOffsetMs === null || !Number.isFinite(lengthMs) || !Number.isFinite(start)
      || start <= videoOffsetMs || start >= videoOffsetMs + lengthMs) return 0;
  return (start - videoOffsetMs) / 1000;
}

export function resultLabel(result: string | null | undefined, verified: boolean | null = null) {
  if (verified === true) return "Goal verified";
  switch (result) {
    case "won":
    case "unverified": return "Not verified";
    case "interrupted": return "Stopped";
    case "wall_limit": return "Time limit";
    case "died": return "Died";
    case "client_exit": return "Game crashed";
    case "failed":
    case "server_exit":
    case "recorder_exit":
    case "heartbeat_lost":
    case "startup_limit":
    case "respawn_timeout":
    case "stalled":
    case "goal_stalled":
    case "storage_limit":
    case "recording_limit": return "Failed";
    default: return "Unknown";
  }
}

export function pathList(ladder: Ladder, compact = false) {
  const list = h("ol", { class: compact ? "path-compact" : "adv", "aria-label": "Milestones" });
  ladder.steps.forEach((step, index) => {
    const state = ladder.done(index) ? "done" : index === ladder.current ? "now" : "todo";
    list.append(h("li", { class: `${state}${index === ladder.steps.length - 1 ? " last" : ""}`, "data-key": step.label, ...(compact ? { title: step.label } : {}),
      "aria-label": `${step.label}: ${state === "done" ? "reached" : state === "now" ? "current" : "not observed"}`,
      ...(state === "now" ? { "aria-current": "step" } : {}) },
    h("span", { class: "fr" }, spriteImage(step.icon, compact ? 24 : 26)), compact ? null : h("span", {}, step.label)));
  });
  return list;
}

export function milestoneStrip(ladder: Ladder) {
  const step = ladder.steps[Math.min(ladder.current, ladder.steps.length - 1)];
  return h("div", { class: "ms-strip" }, pathList(ladder, true),
    h("p", { class: "ms-caption" }, step ? h("b", {}, step.label) : null, `${ladder.count}/${ladder.steps.length}`));
}

export function vitals(health: number | null, food: number | null, big = false) {
  return (["heart", "food"] as const).map(kind => {
    const value = kind === "heart" ? health : food;
    const label = kind === "heart" ? "Health" : "Food";
    if (value === null) return h("div", { class: "vital-unknown" }, `${label} Unknown`);
    const wrap = h("div", { class: `hud ${kind}${big ? " big" : ""}`, role: "img", "aria-label": `${label} ${value} of 20` });
    const size = big ? 26 : 20;
    for (let i = 0; i < 10; i++) {
      const fill = Math.max(0, Math.min(2, value - i * 2));
      // Icons sit directly on the panel. An empty slot is a dim silhouette of the full icon, not a boxed container.
      const cell = h("span", { class: fill === 2 ? "full" : fill > 0 ? "half" : "empty" },
        spriteImage(kind === "heart" ? "gui/sprites/hud/heart/full" : "gui/sprites/hud/food_full", size, "px ghost"));
      if (fill > 0) cell.append(spriteImage(kind === "heart" ? `gui/sprites/hud/heart/${fill === 2 ? "full" : "half"}` : `gui/sprites/hud/food_${fill === 2 ? "full" : "half"}`, size));
      wrap.append(cell);
    }
    return wrap;
  });
}

export interface FeedState { stick: boolean; first: number; visible: number; prepending: boolean; followTop: number | null }
export const freshFeed = (): FeedState => ({ stick: true, first: 0, visible: 80, prepending: false, followTop: null });

export function thoughtFeed(options: {
  id: string; thoughts: SurvivalThought[]; live?: string | null; waiting?: boolean; loading?: boolean; state: FeedState;
  changed: () => void; activeIndex?: number; seek?: (atMs: number) => void; canSeek?: (atMs: number) => boolean; unavailable?: boolean; followCurrent?: boolean;
  preserveRows?: boolean;
}) {
  const { id, thoughts, state, activeIndex, seek } = options;
  const start = options.followCurrent ? state.first : Math.max(0, thoughts.length - state.visible);
  const end = Math.min(thoughts.length, start + state.visible);
  const scroller = h("div", { id, class: "fw", tabIndex: 0, "aria-label": "Model thoughts",
    onscroll: (event: Event) => {
      const target = event.currentTarget as HTMLElement;
      state.stick = options.followCurrent
        ? state.followTop !== null && Math.abs(target.scrollTop - state.followTop) < 2
        : target.scrollHeight - target.scrollTop - target.clientHeight < 40;
      const jump = target.parentElement?.querySelector<HTMLButtonElement>(".jump");
      if (jump) jump.hidden = state.stick;
      if (!state.stick && end < thoughts.length && target.scrollHeight - target.scrollTop - target.clientHeight < 120) {
        state.visible += 100; options.changed();
      }
    } });
  if (start > 0) scroller.append(h("button", { class: "earlier", id: `${id}-earlier`, onclick: () => {
    const count = Math.min(start, 100);
    if (options.followCurrent) state.first -= count;
    state.visible += count; state.prepending = true; state.stick = false; state.followTop = null; options.changed();
    if (start === count) document.getElementById(id)?.focus({ preventScroll: true });
  } }, "Show earlier"));
  const list = h("ul", { class: "feed" });
  if (options.preserveRows) list.dataset.preserve = "true";
  else for (let index = start; index < end; index++) {
    const thought = thoughts[index]!;
    const content = h("p", {}, thought.text);
    list.append(h("li", { "data-key": String(thought.n), class: `${index === activeIndex ? "current" : ""}${activeIndex !== undefined && index > activeIndex ? " future" : ""}` },
      seek ? h("button", { class: "thought-seek", disabled: options.canSeek ? !options.canSeek(thought.atMs) : false, "aria-label": `${clock(thought.atMs)}: ${thought.text}`,
        ...(index === activeIndex ? { "aria-current": "true" } : {}), onclick: () => seek(thought.atMs) }, h("time", {}, clock(thought.atMs)), content)
        : h("time", {}, clock(thought.atMs)), seek ? null : content));
  }
  if (options.live) list.append(h("li", { class: "new", "data-key": "live" }, h("time", {}, "now"), h("p", {}, options.live, h("b", { class: "caret", "aria-hidden": "true" }))));
  else if (!thoughts.length && !options.preserveRows) list.append(h("li", { class: "empty" }, h("p", {}, options.unavailable ? "Thoughts unavailable" : options.loading ? "Loading thoughts…" : options.waiting ? "Waiting for the model's first thought…" : "No thoughts recorded.")));
  scroller.append(list);
  const latest =
    h("button", { id: `${id}-latest`, class: "jump", hidden: state.stick, onclick: () => {
      state.stick = true;
      const target = document.getElementById(id);
      if (target && !options.followCurrent) target.scrollTop = target.scrollHeight;
      options.changed();
    } }, "Latest");
  return h("section", { class: "book", "aria-label": "Model thoughts" },
    h("div", { class: "book-heading" }, h("h3", {}, "Model thoughts"), latest), scroller,
    options.unavailable && thoughts.length > 0 ? h("p", { class: "muted feed-error", role: "status" }, "Thoughts unavailable") : null);
}
