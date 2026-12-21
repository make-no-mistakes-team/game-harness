/**
 * Measured travel since recent decisions, including time spent waiting for
 * replies. Replacing an order doesn't change the ground already covered.
 * No locations or elapsed counters persist outside this life and visit.
 */
interface TrailSample {
  life: number;
  visit?: number;
  tick: number;
  dimension: string;
  x: number;
  y: number;
  z: number;
  health: number;
  food: number;
  inventory: Record<string, number>;
  activeTask: { kind: string; target: string } | null;
  queuedTasks: { kind: string }[];
  environment?: Record<string, unknown>;
  combat?: { foodCount?: number; rawMeat?: number };
  portal?: {
    active?: unknown;
    frameBlocks?: unknown;
    casting?: { ready: boolean; canPrepare?: boolean };
    frame?: { ready: boolean };
    lavaLead?: { available: boolean };
  };
  nearbyFluids?: Record<string, unknown>;
  tools?: { stable: boolean; pickUses: number };
}

const travel = new Set(["explore", "explore_cave", "navigate", "gather_food", "gather_wood", "descend_drop"]);
function sample(s: TrailSample) {
  const { tick, x, y, z, health, food, activeTask: task, environment, combat, tools, portal, inventory } = s;
  const stable = tools?.stable;
  const moving = !!task && travel.has(task.kind);
  return {
    tick, x, y, z, health, food, moving,
    navigating: task?.kind === "navigate",
    foraging: task?.kind === "gather_food" || moving && s.queuedTasks.some(order => order.kind === "gather_food"),
    seekingLava: task?.kind === "explore" && task.target === "lava",
    meals: stable && combat?.foodCount != null && combat.rawMeat != null
      ? combat.foodCount + combat.rawMeat : null,
    iron: stable ? (inventory.raw_iron ?? 0) + (inventory.iron_ingot ?? 0) : null,
    wood: stable ? Object.keys(inventory).reduce((sum, id) =>
      sum + (/_log$|_wood$|_stem$|_hyphae$/.test(id) ? inventory[id]! : 0), 0) : null,
    biome: typeof environment?.biome === "string" ? environment.biome : undefined,
    outdoors: environment?.onSurface === true && Number(environment.skyLight) >= 12,
    building: portal?.active === true || portal?.casting?.ready || portal?.casting?.canPrepare || portal?.frame?.ready,
    lead: portal?.lavaLead?.available === true,
    lava: Number(s.nearbyFluids?.stillLavaCount ?? 0),
    frame: Number(portal?.frameBlocks ?? 0),
  };
}
type Point = ReturnType<typeof sample>;
const horizontal = (a: Point, b: Point) => Math.hypot(a.x - b.x, a.z - b.z);
const seconds = (ticks: number) => Math.round(ticks / 20);

export class JourneyReview {
  private scope = "";
  private trail: Point[] = [];
  private reportedAt = -Infinity;

  observe(state: TrailSample) {
    const scope = JSON.stringify([state.life, state.visit, state.dimension]);
    if (this.scope !== scope) {
      this.scope = scope;
      this.trail = [];
      this.reportedAt = -Infinity;
    }
    const last = this.trail.at(-1);
    // Outer polling and the in-flight sampler may deliver the same frame.
    if (last && state.tick - last.tick < 15) return;
    if (last && state.tick - last.tick > 100) this.trail = [];
    this.trail.push(sample(state));
    while (this.trail.length && state.tick - this.trail[0]!.tick > 20 * 180) this.trail.shift();
  }

  assess(current?: TrailSample) {
    if (current) {
      const now = sample(current);
      if (!now.moving || now.building || now.navigating || now.meals == null) return;
    }
    const last = this.trail.at(-1);
    if (!last?.moving || last.building || last.navigating || last.meals == null) return;
    const points = this.trail;
    let walking = 0, forage = 0, survey = 0, distance = 0;
    let lastFoodGain = -Infinity, lastGain = -Infinity, lastLava = -Infinity;
    let stable = 0;
    let previous: Point | undefined;
    let lastOpen: Point | undefined;
    for (let i = 0; i < points.length; i++) {
      const p = points[i]!;
      if (p.meals != null) {
        if (previous?.meals != null) {
          if (p.meals > previous.meals) lastFoodGain = p.tick;
          if (p.iron! > previous.iron! || p.wood! > previous.wood! || p.frame > previous.frame) lastGain = p.tick;
        }
        previous = p;
        stable++;
      }
      if (p.lava >= 4 || p.lead) lastLava = p.tick;
      if (p.outdoors) lastOpen = p;
      const prev = points[i - 1];
      if (!prev) continue;
      const dt = p.tick - prev.tick;
      distance += horizontal(p, prev);
      if (prev.moving) walking += dt;
      if (prev.foraging) forage += dt;
      if (prev.seekingLava) survey += dt;
    }
    if (stable < .75 * points.length) return;
    const first = points[0]!;
    const net = horizontal(first, last);
    const reasons: string[] = [];
    const recent = last.tick - 20 * 45;
    if (walking >= 20 * 50 && walking >= .75 * (last.tick - first.tick) && distance >= 50
        && net < .25 * distance && Math.abs(last.y - first.y) < 10
        && lastGain < recent && lastFoodGain < recent && first.frame === last.frame)
      reasons.push("large detour for little displacement");
    if (last.foraging && forage >= 20 * 75 && (last.food < 18 || last.health < 18 || forage >= 20 * 120)
        && last.tick - lastFoodGain >= 20 * 60 && last.meals <= 1)
      reasons.push("long food search without a recent stock increase");
    if (last.seekingLava && survey >= 20 * 120 && distance >= 150 && lastLava < recent)
      reasons.push("long surface survey without a recent bank or investigation lead");
    if (!reasons.length) return;
    const mark = (p: Point) => ({
      x: Math.floor(p.x), y: Math.floor(p.y), z: Math.floor(p.z), biome: p.biome, secondsAgo: seconds(last.tick - p.tick),
    });
    return {
      reasons, sampledSeconds: seconds(last.tick - first.tick), travelSeconds: seconds(walking),
      foodSearchSeconds: seconds(forage), lavaSurveySeconds: seconds(survey),
      sampledHorizontalBlocks: Math.round(distance), netHorizontalBlocks: Math.round(net),
      from: mark(first), lastOutdoorPoint: !last.outdoors && lastOpen ? mark(lastOpen) : undefined,
      healthChange: Math.round(last.health - first.health), hungerChange: last.food - first.food,
      foodStockAtStartAndNow: [first.meals, last.meals], recentLavaLead: lastLava >= recent,
    };
  }

  due(tick: number) { return tick - this.reportedAt >= 20 * 110; }
  reported(state: TrailSample) {
    if (JSON.stringify([state.life, state.visit, state.dimension]) === this.scope) this.reportedAt = state.tick;
  }
}
