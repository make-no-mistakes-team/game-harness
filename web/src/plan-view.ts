import type { PlanNode, PlanRevision } from "../../src/shared/plan.ts";
import { h, reconcile } from "./dom.ts";
import "./plan-view.css";

type Options = { loading: boolean; error: boolean; replay: boolean; archived?: boolean };
type Snapshot = Options & { revision?: PlanRevision; previous?: PlanRevision };
type Guide = "space" | "through" | "fork" | "end";
interface Row {
  node: PlanNode;
  parent?: PlanNode;
  guides: Guide[];
  expanded?: boolean;
  span: number;
  change?: string;
}

// Keep every node a keyed sibling, even if a revision moves it to another branch.
// A snapshot is parent-first, but the actor's queue can interleave several branches.
export function planRows(revision: PlanRevision, previous: PlanRevision | undefined, folded: ReadonlySet<string>) {
  const children = new Map<string | null, PlanNode[]>();
  for (const node of revision.nodes) {
    const group = children.get(node.parentId);
    if (group) group.push(node);
    else children.set(node.parentId, [node]);
  }
  const before = previous?.life === revision.life ? new Map(previous.nodes.map(node => [node.id, node])) : undefined;
  const rows: Row[] = [];
  function visit(parent: PlanNode | undefined, stems: Guide[]) {
    const group = children.get(parent?.id ?? null)!;
    group.forEach((node, i) => {
      const last = i === group.length - 1;
      const old = before?.get(node.id);
      const row: Row = {
        node, parent, span: 1,
        guides: parent ? [...stems, last ? "end" : "fork"] : [],
        expanded: children.has(node.id) ? !folded.has(node.id) : undefined,
        change: !before ? undefined : !old ? "Added" : old.parentId !== node.parentId ? "Moved"
          : old.label !== node.label ? "Renamed" : old.status !== node.status ? `Was ${old.status}` : undefined,
      };
      const start = rows.push(row);
      if (row.expanded) {
        visit(node, parent ? [...stems, last ? "space" : "through"] : []);
        row.span = rows.length - start;
      }
    });
  }
  if (revision.nodes.length) visit(undefined, []);
  return rows;
}

const statusNames: Record<PlanNode["status"], string> = {
  planned: "Planned", active: "Active", completed: "Completed", blocked: "Blocked", cancelled: "Dropped",
};

function renderRow(row: Row, life: number, toggle: (id: string) => void, archived = false) {
  const { node, parent, guides, expanded, change } = row;
  const stage = node.kind === "stage";
  const state = archived && node.status === "active" ? "Last active" : statusNames[node.status];
  const description = `${stage ? "Stage" : "Step"}${parent ? ` in ${parent.label}` : ""}: ${node.label}. ${state}${change ? `. ${change}` : ""}`;
  const face = h(expanded === undefined ? "div" : "button", {
    class: "plan-view__face", title: description,
    ...(expanded === undefined ? {} : { type: "button", "aria-expanded": String(expanded), onclick: () => toggle(node.id) }),
  },
  h("span", { class: "plan-view__mark", "aria-hidden": "true" }),
  h("span", { class: "plan-view__copy" },
    h("span", { class: "sr-only" }, `${stage ? "Stage" : "Step"}${parent ? ` in ${parent.label}` : ""}: `),
    h("bdi", { class: "plan-view__label" }, node.label),
    h("span", { class: "plan-view__detail" },
      h("span", { class: "plan-view__state" }, state),
      !archived && change && !change.startsWith("Was ") ? h("span", { class: "plan-view__change" }, change) : null)),
  expanded === undefined ? null : h("span", { class: "plan-view__chevron", "aria-hidden": "true" }));
  return h("li", {
    class: "plan-view__node", "data-key": `${life}/${node.id}`, "data-depth": guides.length,
    "data-kind": node.kind, "data-status": node.status, "data-change": change,
    "aria-current": !archived && !stage && node.status === "active" ? "step" : undefined,
  }, ...guides.map(guide => h("span", { class: `plan-view__guide ${guide}`, "aria-hidden": "true" })), face);
}

declare global {
  interface HTMLElementTagNameMap { "gh-plan": HTMLElement }
}

// Only the connected element owns state. The desktop reconciler passes it the
// snapshot from each detached render, without rebuilding the graph on every tick.
if (typeof customElements !== "undefined" && !customElements.get("gh-plan")) {
  customElements.define("gh-plan", class extends HTMLElement {
    private data!: Snapshot;
    private folded = new Set<string>();
    private following = true;
    private followTop = 0;
    private frame = 0;
    private resize?: ResizeObserver;

    set snapshot(next: Snapshot) {
      const old = this.data;
      if (old && old.revision === next.revision && old.previous === next.previous && old.loading === next.loading
          && old.error === next.error && old.archived === next.archived) return;
      if (old?.revision?.life !== next.revision?.life) {
        this.folded.clear();
        this.following = true;
      } else if (this.folded.size && next.revision) {
        const ids = new Set(next.revision.nodes.map(node => node.id));
        for (const id of this.folded) if (!ids.has(id)) this.folded.delete(id);
      }
      this.data = next;
      if (this.isConnected) this.paint();
    }

    connectedCallback() {
      this.onscroll = () => {
        if (this.scrollHeight <= this.clientHeight + 1) {
          this.syncJump();
          return;
        }
        if (this.following && !this.frame && Math.abs(this.scrollTop - this.followTop) > 1) {
          this.following = false;
          this.syncJump();
        }
      };
      this.resize ??= new ResizeObserver(() => {
        this.syncJump();
        this.scheduleFollow();
      });
      this.resize.observe(this);
      this.paint();
    }

    disconnectedCallback() {
      this.resize?.disconnect();
      cancelAnimationFrame(this.frame);
      this.frame = 0;
    }

    private toggle = (id: string) => {
      if (!this.folded.delete(id)) this.folded.add(id);
      this.following = false;
      this.paint();
    };

    private resume = () => {
      const nodes = this.data.revision!.nodes;
      let current = nodes.find(n => n.kind === "step" && n.status === "active");
      while (current?.parentId) {
        const parent: string = current.parentId;
        this.folded.delete(parent);
        current = nodes.find(n => n.id === parent);
      }
      this.following = true;
      this.focus({ preventScroll: true });
      this.paint();
    };

    private syncJump() {
      const jump = this.querySelector<HTMLButtonElement>(".plan-view__jump");
      if (this.scrollHeight <= this.clientHeight + 1) {
        this.following = true;
        if (jump) jump.hidden = true;
      } else if (jump) {
        jump.hidden = this.following;
      }
    }

    private scheduleFollow() {
      if (this.frame || !this.following) return;
      this.frame = requestAnimationFrame(() => {
        this.frame = 0;
        this.syncJump();
        if (!this.following) return;
        const current = this.querySelector<HTMLElement>('[aria-current="step"]')
          ?? (this.data.archived
            ? [...this.querySelectorAll<HTMLElement>('[data-kind="step"][data-status="active"], [data-kind="step"][data-status="completed"]')].at(-1) ?? null
            : null);
        if (current) {
          const box = current.getBoundingClientRect();
          const top = box.top - this.getBoundingClientRect().top;
          const notice = this.querySelector<HTMLElement>(".plan-view__error")?.offsetHeight ?? 0;
          if (top < notice || top + box.height > this.clientHeight) {
            this.scrollTop += top - notice - Math.max(0, (this.clientHeight - notice - box.height) / 2);
          }
        }
        this.followTop = this.scrollTop;
      });
    }

    private paint() {
      const { revision, previous, loading, error, replay } = this.data;
      const rows = revision ? planRows(revision, previous, this.folded) : [];
      const content: HTMLElement[] = [];
      if (error) content.push(h("p", { class: "plan-view__error", role: "alert" },
        rows.length ? "Plan unavailable. Showing the last update." : "Could not load the plan."));
      if (revision && rows.length) {
        const list = h("ol", { class: "plan-view__tree", "data-key": "tree" });
        for (const row of rows) list.append(renderRow(row, revision.life, this.toggle, this.data.archived));
        content.push(list);
        if (!this.data.archived && revision.nodes.some(n => n.kind === "step" && n.status === "active")) {
          content.push(h("button", { class: "jump plan-view__jump", type: "button", hidden: this.following,
            onclick: this.resume }, "Follow current step"));
        }
      } else if (!error) {
        content.push(h("p", { class: "plan-view__empty", role: "status" }, loading ? "Loading plan…"
          : replay ? "No plan recorded at this point." : revision ? "No steps in this plan." : "No model plan yet."));
      }
      reconcile(this, content);
      // In the expanded diagram the root sits beside all its visible descendants.
      const list = this.querySelector(".plan-view__tree");
      if (list) rows.forEach((row, i) => {
        if (!row.parent && row.expanded) (list.children[i] as HTMLElement).style.setProperty("--span", String(row.span));
      });
      this.syncJump();
      this.scheduleFollow();
    }
  });
}

export function planView(revision: PlanRevision | undefined, previous: PlanRevision | undefined, options: Options): HTMLElement {
  return h("gh-plan", {
    class: "plan-view", role: "region", tabIndex: 0, "aria-label": "Model plan", "aria-busy": String(options.loading),
    "data-key": options.replay ? "replay-plan" : "live-plan", "data-preserve": true,
    "data-archived": !!options.archived,
    snapshot: { revision, previous, ...options },
  });
}
