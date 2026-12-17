import { randomUUID } from "node:crypto";
import { constants } from "node:fs";
import { open, rename, unlink, writeFile } from "node:fs/promises";

interface Sample {
  tick: number;
  life: number;
  dimension: string;
  y: number;
  inventory: Record<string, number>;
  environment?: Record<string, unknown>;
  tools?: { stable: boolean; pickUses: number; woodPlanks: number; pickaxes: number };
  activeTask: { kind: string; count: number } | null;
  queuedTasks: { kind: string; count: number }[];
}

// Only bounded, world-independent measurements cross run boundaries. No locations,
// player names, model prose, actions or world identifiers are accepted here.
const limits = { version: 1, strandedEscapes: 10000, longestStrandedSeconds: 86400,
  lastReturnSeconds: 86400, lastReturnRise: 384, toolsBrokenUnderground: 10000 };
const empty = () => ({ version: 1, strandedEscapes: 0, longestStrandedSeconds: 0,
  lastReturnSeconds: 0, lastReturnRise: 0, toolsBrokenUnderground: 0 });

type Episode = { event: "stranded" | "returned" | "lost_pick"; seconds: number; rise: number };
const seconds = (ticks: number) => Math.min(86400, Math.floor(ticks / 20));

export class ExpeditionExperience {
  private lessons = empty();
  private episodes: Episode[] = [];
  private previous?: Sample;
  private stranded?: Sample;
  private returning?: Sample;
  private surfaceY?: number;
  private dirty = false;

  async load(path: string) {
    const file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK)
      .catch((error: NodeJS.ErrnoException) => { if (error.code !== "ENOENT") throw error; });
    if (!file) return;
    try {
      const stat = await file.stat();
      if (!stat.isFile() || stat.nlink !== 1 || stat.size > 1024 || stat.mode & 0o077 || stat.uid !== process.getuid?.()) {
        throw new Error("Unsafe experience file");
      }
      const data = JSON.parse(await file.readFile("utf8"));
      const measured = empty();
      if (data?.version !== 1 || Object.keys(data).length !== Object.keys(limits).length) throw new Error("Unsupported experience format");
      for (const key of Object.keys(limits) as Array<keyof typeof limits>) {
        if (!Number.isSafeInteger(data[key]) || data[key] < 0 || data[key] > limits[key]) throw new Error("Invalid experience value");
        measured[key] = data[key];
      }
      this.lessons = measured;
    } finally { await file.close(); }
  }

  async save(path: string) {
    if (!this.dirty) return;
    const temp = `${path}.${randomUUID()}.tmp`;
    try {
      await writeFile(temp, JSON.stringify(this.lessons) + "\n", { mode: 0o600, flag: "wx" });
      await rename(temp, path);
      this.dirty = false;
    } finally { await unlink(temp).catch((err: NodeJS.ErrnoException) => { if (err.code !== "ENOENT") throw err; }); }
  }

  private record(event: Episode["event"], start: Sample, end: Sample) {
    const duration = seconds(end.tick - start.tick);
    const rise = Math.min(384, Math.max(0, Math.round(end.y - start.y)));
    this.episodes.push({ event, seconds: duration, rise });
    if (this.episodes.length > 6) this.episodes.shift();
    if (event === "stranded") {
      this.lessons.strandedEscapes = Math.min(10000, this.lessons.strandedEscapes + 1);
      this.lessons.longestStrandedSeconds = Math.max(duration, this.lessons.longestStrandedSeconds);
    } else if (event === "returned") {
      this.lessons.lastReturnSeconds = duration;
      this.lessons.lastReturnRise = rise;
    } else {
      this.lessons.toolsBrokenUnderground = Math.min(10000, this.lessons.toolsBrokenUnderground + 1);
    }
    this.dirty = true;
  }

  observe(s: Sample) {
    if (!s.tools?.stable) return;
    let prev = this.previous;
    if (prev && (prev.life !== s.life || prev.dimension !== s.dimension || s.tick < prev.tick)) {
      prev = this.stranded = this.returning = undefined;
      this.surfaceY = undefined;
      this.episodes = [];
    }
    if (prev?.tick === s.tick) return;
    this.previous = s;
    if (s.dimension !== "minecraft:overworld") return;
    const surface = s.environment?.onSurface === true;
    const work = s.activeTask?.kind;
    if (surface) this.surfaceY = Math.round(s.y);
    if (!surface && prev?.tools && s.tools.pickaxes < prev.tools.pickaxes) {
      this.record("lost_pick", s, s);
    }
    // Do not infer a tool shortage from spawn, equipment on the cursor or a death.
    if (!surface && prev?.tools?.pickaxes && !s.tools.pickaxes && s.tools.woodPlanks < 2 && (s.inventory.stick ?? 0) < 2) {
      this.stranded = s;
    }
    if (this.stranded && (surface || s.tools.pickaxes || s.tools.woodPlanks >= 2 || (s.inventory.stick ?? 0) >= 2)) {
      if (s.tick - this.stranded.tick >= 200) this.record("stranded", this.stranded, s);
      this.stranded = undefined;
    }
    if (!surface && (work === "gather_food" || work === "gather_wood" || work === "navigate")) {
      if (!this.returning || s.y < this.returning.y) this.returning = s;
    } else if (surface || work === "dig_down" || work === "explore_cave") {
      if (surface && this.returning && s.y - this.returning.y >= 12) this.record("returned", this.returning, s);
      this.returning = undefined;
    }
  }

  context(s: Sample) {
    const tools = s.tools?.stable ? s.tools : this.previous?.tools;
    if (!tools) return;
    const currentY = Math.round(s.y);
    let bottom = currentY;
    for (const order of [s.activeTask, ...s.queuedTasks]) {
      if (order && (order.kind === "dig_down" || order.kind === "explore_cave")) {
        bottom = Math.min(bottom, Math.max(-64, order.count));
      }
    }
    const rise = Math.max(0, (this.surfaceY ?? currentY) - bottom);
    const cuts = 3 * (currentY - bottom + rise);
    // Estimate a freshly dug staircase, not a mandatory journey. A known return
    // path is much cheaper. Stone is the conservative replacement tier (131 uses).
    const sparePicks = Math.ceil(Math.max(0, cuts - tools.pickUses) / 131);
    const lightSticks = Math.ceil(Math.max(0, Math.ceil(cuts / 24) - (s.inventory.torch ?? 0)) / 4);
    // Lighting takes one coal or charcoal per stick. Show the cost of the
    // charcoal alternative separately: the player may see coal en route.
    const lightingFuelShortfall = Math.max(0, lightSticks - (s.inventory.coal ?? 0) - (s.inventory.charcoal ?? 0));
    const costlyEscape = this.lessons.longestStrandedSeconds >= 60;
    const spareSticks = rise > 0 && costlyEscape ? 4 : 0;
    const sticksShort = Math.max(0, sparePicks * 2 + lightSticks + spareSticks - (s.inventory.stick ?? 0));
    const plankDemand = 2 * Math.ceil(sticksShort / 4) + (rise > 0 && !s.inventory.crafting_table ? 4 : 0);
    const suggestedAdditionalLogs = Math.max(0, Math.ceil((plankDemand - tools.woodPlanks) / 4));
    const charcoalPlanks = lightingFuelShortfall * 4 + Math.ceil(2 * lightingFuelShortfall / 3);
    let logs = 0;
    if (lightingFuelShortfall) {
      for (const id in s.inventory) if (id.endsWith("_log") || id.endsWith("_wood")) logs += s.inventory[id]!;
    }
    const additionalLogsIfMakingCharcoal = Math.max(0, lightingFuelShortfall - logs,
      Math.ceil((plankDemand + charcoalPlanks - tools.woodPlanks) / 4));
    return {
      episodes: this.episodes, lessons: this.lessons,
      budget: { riseToLastSurface: rise, newStaircaseCutsEstimate: cuts, spareStonePicksEstimate: sparePicks,
        pickUsesRemaining: tools.pickUses, suggestedAdditionalLogs, spareSticks, lightSticks,
        lightingFuelShortfall, additionalLogsIfMakingCharcoal },
      ...(this.stranded ? { currentlyStrandedSeconds: seconds(s.tick - this.stranded.tick) } : {}),
    };
  }
}
