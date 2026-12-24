import type { SurvivalReplay, SurvivalRun } from "../../src/shared/gui.ts";
import { fetchReplay } from "./api.ts";
import { clock, deaths, duration, firstGameplayTime, freshFeed, modelLabel, pathList, resultLabel, thoughtFeed, vitals } from "./components.ts";
import { h } from "./dom.ts";
import { GOAL_NAMES, Ladder } from "./milestones.ts";
import { PlanPanel } from "./plan-panel.ts";

export class ReplayView {
  data: SurvivalReplay | null = null;
  loading = false;
  error: string | null = null;
  mediaError = false;
  readonly feed = freshFeed();
  readonly media = h("video", { class: "replay-video", preload: "metadata", playsInline: true, "aria-label": "Recorded Minecraft gameplay" });
  private controller: AbortController | null = null;
  private selected: string | null = null;
  private atMs = 0;
  private point = -1;
  private activeThought = -1;
  private markerExtent = 0;
  private rowsKey = "";
  private readonly ladder = new Ladder();
  private changed: () => void;
  private readonly plan: PlanPanel;

  constructor(changed: () => void) {
    this.changed = changed;
    this.plan = new PlanPanel(changed, true);
    this.media.addEventListener("timeupdate", () => this.updateTime());
    this.media.addEventListener("loadedmetadata", () => {
      if (!this.data || !this.selected) return;
      // Fractional timestamps at the start of a fragmented MP4 need
      // not equal zero. The first timeline sample may be the result.
      const start = firstGameplayTime(this.data.readyAtMs, this.data.videoOffsetMs, this.lengthMs);
      if (start > 0) this.media.currentTime = start;
      this.updateTime();
    });
    this.media.addEventListener("durationchange", () => this.changed());
    this.media.addEventListener("play", () => this.changed());
    this.media.addEventListener("pause", () => this.changed());
    this.media.addEventListener("error", () => { if (this.selected) { this.mediaError = true; this.changed(); } });
    this.media.addEventListener("ended", () => this.changed());
  }

  async open(id: string) {
    this.close(); this.selected = id; this.loading = true; this.error = null; this.data = null;
    this.atMs = 0; this.point = -1; this.activeThought = -1; this.ladder.reset();
    Object.assign(this.feed, freshFeed());
    this.markerExtent = 0; this.rowsKey = "";
    const controller = this.controller = new AbortController();
    this.changed();
    try {
      const data = await fetchReplay(id, AbortSignal.any([controller.signal, AbortSignal.timeout(15000)]));
      if (this.controller !== controller) return;
      this.data = data;
      if (data.run.strategy === "model" && (!data.run.hasVideo || data.videoOffsetMs !== null)) void this.plan.update(id, true);
      if (data.run.hasVideo) {
        this.media.controls = data.videoOffsetMs === null;
        this.media.src = `/v1/history/${encodeURIComponent(id)}/video`;
        this.media.load();
      }
      this.atMs = data.run.hasVideo ? data.videoOffsetMs ?? 0 : 0;
      this.project();
    } catch (error) {
      if (!controller.signal.aborted) this.error = error instanceof Error ? error.message : "Replay could not be loaded.";
    } finally { if (this.controller === controller) { this.loading = false; this.changed(); } }
  }

  close() {
    this.plan.clear();
    this.controller?.abort(); this.controller = null; this.selected = null;
    this.media.pause(); this.media.removeAttribute("src"); this.media.load();
    this.mediaError = false;
  }

  mount() {
    const target = document.getElementById("replay-media");
    if (target && this.data?.run.hasVideo && !target.contains(this.media)) target.append(this.media);
    if (this.feed.stick) {
      const scroller = document.getElementById("replay-feed");
      if (scroller) {
        const row = scroller.querySelector<HTMLElement>(".current");
        scroller.scrollTop = row ? Math.max(0, row.offsetTop + Math.min(row.offsetHeight, scroller.clientHeight) - scroller.clientHeight) : 0;
        this.feed.followTop = scroller.scrollTop;
      }
    }
  }

  private get synced() { return this.data?.videoOffsetMs !== null && this.data?.videoOffsetMs !== undefined; }
  private get lengthMs() {
    return Number.isFinite(this.media.duration) ? this.media.duration * 1000 : 0;
  }
  private updateTime() {
    if (!this.data?.run.hasVideo || !this.synced) return;
    this.atMs = this.media.currentTime * 1000 + this.data.videoOffsetMs!;
    this.project(); this.changed();
  }
  private project() {
    const data = this.data;
    if (!data) return;
    if (data.run.hasVideo && !this.synced) {
      this.ladder.reset();
      this.ladder.update({ run: data.run.run, goal: data.run.goal, slots: null, inventory: null, won: null });
      this.point = -1; this.activeThought = -1;
      return;
    }
    let next = this.point;
    if (next >= 0 && data.timeline[next]!.atMs > this.atMs) { next = -1; this.ladder.reset(); }
    while (next + 1 < data.timeline.length && data.timeline[next + 1]!.atMs <= this.atMs) {
      const point = data.timeline[++next]!;
      this.ladder.update({ ...point, run: data.run.run, goal: data.run.goal });
    }
    this.point = next;
    if (next < 0) this.ladder.update({ run: data.run.run, goal: data.run.goal, slots: null, inventory: null, won: null });
    let low = 0, high = data.thoughts.length;
    while (low < high) { const mid = (low + high) >>> 1; if (data.thoughts[mid]!.atMs <= this.atMs) low = mid + 1; else high = mid; }
    this.activeThought = low - 1;
  }
  private seek(atMs: number) {
    if (!this.data) return;
    if (this.data.run.hasVideo && this.synced && !this.mediaError && this.lengthMs) {
      const seconds = (atMs - this.data.videoOffsetMs!) / 1000;
      if (seconds < 0 || seconds > this.media.duration) return;
      this.media.currentTime = seconds;
    } else if (this.data.run.hasVideo) return;
    this.feed.stick = true; this.atMs = atMs; this.project(); this.changed();
  }
  private canSeek(atMs: number) {
    if (!this.data) return false;
    if (!this.data.run.hasVideo) return true;
    const offset = this.data.videoOffsetMs;
    return offset !== null && !this.mediaError && this.lengthMs > 0 && atMs >= offset && atMs <= offset + this.lengthMs;
  }

  view(close: () => void, back: () => void, continueRun: (run: SurvivalRun) => void, locked = false,
      catalog: readonly { provider: string; id: string; name: string }[] = []) {
    const title = this.data ? GOAL_NAMES[this.data.run.goal] : "Watch replay";
    const heading = h("div", { class: "dialog-heading" }, h("h2", { id: "replay-title" }, title),
      h("div", { class: "row" }, h("button", { class: "btn", id: "replay-back", onclick: back }, "History"),
        h("button", { class: "btn", id: "replay-close", onclick: close }, "Close")));
    const dialog = h("dialog", { id: "replay-dialog", class: "replay-dialog raise", "aria-labelledby": "replay-title", oncancel: (event: Event) => { event.preventDefault(); close(); } }, heading);
    if (this.loading) { dialog.append(h("p", { role: "status", class: "muted" }, "Loading replay…")); return dialog; }
    if (this.error || !this.data) {
      dialog.append(h("p", { class: "bad", role: "alert" }, this.error ?? "Replay unavailable"),
        h("button", { class: "btn", onclick: () => { if (this.selected) void this.open(this.selected); } }, "Try again"));
      return dialog;
    }
    const data = this.data;
    const point = this.point >= 0 ? data.timeline[this.point]! : null;
    const left = h("div", { class: "replay-left" });
    const picture = h("div", { class: "replay-picture" }, h("div", { id: "replay-media", "data-preserve": "true" }));
    if (!data.run.hasVideo || this.mediaError) picture.append(h("div", { class: "vid-empty" }, "Video unavailable"));
    left.append(picture);
    if (data.run.hasVideo && !this.synced) left.append(h("p", { class: "muted", role: "status" }, "Replay timing unknown"));
    const offset = data.run.hasVideo ? data.videoOffsetMs ?? 0 : 0;
    const extent = data.run.hasVideo ? this.lengthMs : Math.max(data.run.durationMs ?? 0, data.timeline.at(-1)?.atMs ?? 0, data.thoughts.at(-1)?.atMs ?? 0);
    const seekable = (!data.run.hasVideo || this.synced) && !this.mediaError && extent > 0;
    const markerStrip = h("div", { class: "replay-markers", "aria-label": "Thought markers" });
    // Recording and thoughts are immutable for this replay. Reuse mounted nodes between ticks.
    const markerExtent = seekable ? extent : 0;
    if (this.markerExtent === markerExtent) markerStrip.dataset.preserve = "true";
    else if (seekable) for (const thought of data.thoughts) {
      if (!this.canSeek(thought.atMs)) continue;
      const marker = h("button", { class: "replay-marker", "data-key": String(thought.n), title: clock(thought.atMs),
        "aria-label": `Thought at ${clock(thought.atMs)}`, onclick: () => this.seek(thought.atMs) });
      marker.style.left = `${Math.max(0, Math.min(100, (thought.atMs - offset) / extent * 100))}%`;
      markerStrip.append(marker);
    }
    this.markerExtent = markerExtent;
    left.append(h("div", { class: "replay-controls" },
      data.run.hasVideo && this.synced ? h("button", { class: "btn", id: "replay-play", disabled: this.mediaError || !extent,
        onclick: () => { if (this.media.paused) void this.media.play().catch(() => { this.mediaError = true; this.changed(); }); else this.media.pause(); } }, this.media.paused ? "Play" : "Pause") : null,
      h("div", { class: "replay-track" }, h("input", { id: "replay-time", type: "range", min: offset, max: offset + Math.max(1, extent), step: 100,
        value: Math.max(offset, Math.min(offset + extent, this.atMs)), disabled: !seekable, "aria-label": "Replay time", "aria-valuetext": clock(this.atMs),
        oninput: (event: Event) => this.seek(Number((event.currentTarget as HTMLInputElement).value)) }), markerStrip),
      h("time", {}, clock(this.atMs))));
    if (data.run.strategy === "model") {
      if (this.feed.stick) {
        this.feed.first = Math.max(0, this.activeThought - 20);
        this.feed.visible = 80;
      }
      const key = `${this.feed.first}:${this.feed.visible}:${this.activeThought}:${markerExtent}`;
      left.append(thoughtFeed({ id: "replay-feed", thoughts: data.thoughts, state: this.feed, changed: this.changed, followCurrent: true,
        activeIndex: this.activeThought, preserveRows: key === this.rowsKey,
        seek: this.synced || !data.run.hasVideo ? atMs => this.seek(atMs) : undefined,
        canSeek: atMs => this.canSeek(atMs) }));
      this.rowsKey = key;
    }
    const aside = h("aside", { class: "replay-rail" },
      h("p", { class: "replay-result" }, data.run.completionReport && data.run.result === "unverified"
        ? "Model reported completion · Unverified" : resultLabel(data.run.result, data.run.won)),
      data.run.objective ? h("p", { class: "objective-text" }, data.run.objective) : null,
      data.run.completionReport ? h("p", { class: "objective-text" }, data.run.completionReport) : null,
      h("p", { class: "muted" }, `${duration(data.run.durationMs)} · ${deaths(data.run.deaths)}`),
      data.run.continuedFrom ? h("span", { class: "continued" }, "Continued") : null,
      data.run.strategy === "model" && (!data.run.hasVideo || this.synced) ? this.plan.view(this.ladder, this.atMs)
        : this.ladder.steps.length ? h("div", { class: "raise" }, pathList(this.ladder)) : null,
      h("div", { class: "vit" }, ...vitals(this.synced || !data.run.hasVideo ? point?.health ?? null : null, this.synced || !data.run.hasVideo ? point?.food ?? null : null)),
      h("span", { class: "model" }, data.run.strategy === "model" ? modelLabel(data.run, catalog) : "Player only"),
      data.run.canContinue ? h("button", { class: "btn", disabled: locked, title: locked ? "A run is already in progress." : "", onclick: () => continueRun(data.run) }, "Continue this world") : null);
    dialog.append(h("div", { class: "replay-layout" }, left, aside));
    return dialog;
  }
}
