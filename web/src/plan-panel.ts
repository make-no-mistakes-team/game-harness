import type { PlanRevision } from "../../src/shared/plan.ts";
import { fetchPlan } from "./api.ts";
import { clock, milestoneStrip } from "./components.ts";
import { h } from "./dom.ts";
import type { Ladder } from "./milestones.ts";
import { planView } from "./plan-view.ts";

export function revisionIndex(items: PlanRevision[], atMs: number) {
  let low = 0, high = items.length;
  while (low < high) {
    const mid = (low + high) >>> 1;
    if (items[mid]!.atMs <= atMs) low = mid + 1;
    else high = mid;
  }
  return low - 1;
}

export class PlanPanel {
  private items: PlanRevision[] = [];
  private request?: AbortController;
  private run?: string;
  private error = false;
  private ready = false;
  private final = false;

  constructor(private readonly changed: () => void, private readonly replay: boolean) {}

  clear() {
    this.request?.abort();
    this.run = this.request = undefined;
    this.items = [];
    this.ready = this.error = this.final = false;
  }

  async update(id: string, ended: boolean) {
    if (this.run !== id) { this.clear(); this.run = id; }
    if (this.request || this.final) return;
    const controller = this.request = new AbortController();
    let updated = !this.ready || this.error;
    try {
      const page = await fetchPlan(id, this.items.at(-1)?.seq ?? 0, AbortSignal.any([controller.signal, AbortSignal.timeout(10000)]));
      if (controller.signal.aborted) return;
      for (const item of page.items) if (item.seq > (this.items.at(-1)?.seq ?? 0)) this.items.push(item);
      if (!this.replay && this.items.length > 2) this.items.splice(0, this.items.length - 2);
      updated ||= ended && !this.final;
      this.final = ended;
      this.error = false;
      updated ||= page.items.length > 0;
    } catch { if (!controller.signal.aborted) this.error = true; }
    finally {
      if (this.request === controller) {
        this.request = undefined;
        this.ready = true;
        if (updated || this.error) this.changed();
      }
    }
  }

  current() { return this.items.at(-1)?.nodes.find(n => n.kind === "step" && n.status === "active"); }
  get revisedAt() { return this.items.at(-1)?.atMs ?? 0; }

  view(ladder: Ladder, atMs: number, expand?: () => void) {
    return h("section", { class: "plan-panel", "aria-label": "Run progress" },
      ladder.steps.length ? milestoneStrip(ladder) : null,
      h("div", { class: "plan-head" }, h("h3", {}, this.final && !this.replay ? "Final plan" : "Plan"),
        expand ? h("button", { class: "text-button", id: "expand-plan", onclick: expand }, "Expand") : null),
      this.diagram(atMs));
  }

  diagram(atMs: number) {
    const index = revisionIndex(this.items, atMs);
    const item = this.items[index];
    return h("div", { class: "plan-diagram" },
      item && item.life > 1 ? h("div", { class: "plan-meta" }, h("span", {}, `Life ${item.life}`), h("time", {}, clock(item.atMs))) : null,
      planView(item, this.items[index - 1], { loading: !this.ready, error: this.error, replay: this.replay,
        archived: this.final && !this.replay }),
      this.error && this.run ? h("button", { class: "btn", onclick: () => void this.update(this.run!, this.replay) }, "Reload plan") : null);
  }
}
