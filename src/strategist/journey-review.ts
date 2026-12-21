/**
 * Measured travel since recent decisions, including time spent waiting for
 * replies. Replacing an order doesn't change the ground already covered.
 * No locations or elapsed counters persist outside this life and visit.
 */
type Position = { x: number; y: number; z: number };
export interface TravelSightings {
  travelLeads?: { nearest: (Position & { kind: string; dist: number })[] };
  targets?: { target: string; distance: number }[];
}
type Finding = Position & { kind: string; visible: boolean; tick: number };
interface TrailSample extends TravelSightings {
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
  activeTask: { id?: string; kind: string; target: string } | null;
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
  private ascent?: { id: string; high: number; gainedAt: number };
  private sightings: Finding[] = [];

  observe(state: TrailSample) {
    const scope = JSON.stringify([state.life, state.visit, state.dimension]);
    if (this.scope !== scope) {
      this.scope = scope;
      this.trail = [];
      this.sightings = [];
      this.ascent = undefined;
      this.reportedAt = -Infinity;
    }
    const last = this.trail.at(-1);
    // Outer polling and the in-flight sampler may deliver the same frame.
    if (last && state.tick - last.tick < 15) return;
    if (last && state.tick - last.tick > 100) {
      this.trail = [];
      this.ascent = undefined;
    }
    // Three bare-handed cuts can take over twenty seconds for a
    // single stair. Two samples must agree on each new level so that
    // a jump, or a return to the same shelf, cannot renew the grace.
    const task = state.activeTask;
    if (!task?.id || !travel.has(task.kind) || state.environment?.onSurface !== false) {
      this.ascent = undefined;
    } else if (this.ascent?.id !== task.id || !last) {
      this.ascent = { id: task.id, high: state.y, gainedAt: -Infinity };
    } else {
      const height = Math.min(last.y, state.y);
      if (height >= this.ascent.high + 1) {
        this.ascent.high = height;
        this.ascent.gainedAt = state.tick;
      } else if (state.y < this.ascent.high - 1) this.ascent.gainedAt = -Infinity;
    }
    this.trail.push(sample(state));
    while (this.trail.length && state.tick - this.trail[0]!.tick > 20 * 180) this.trail.shift();
  }

  climbing(state: TrailSample) {
    return !!this.ascent && state.activeTask?.id === this.ascent.id && state.environment?.onSurface === false
      && !state.environment.logInReach && state.tick - this.ascent.gainedAt <= 20 * 35;
  }

  // Only report a local landmark once per area, even as the nearest
  // brick changes. Mobile encounters use the observer's location. A
  // bearing is not a target and a later sighting can change the plan.
  discoveries(state: TrailSample): Finding[] {
    const { x, y, z, tick } = state;
    const found: Finding[] = [];
    for (const point of state.travelLeads?.nearest ?? []) {
      if (point.dist <= 56 && ["nether_fortress_clue", "stronghold_clue", "spawner", "end_portal_frame"].includes(point.kind))
        found.push({ kind: point.kind, x: point.x, y: point.y, z: point.z, visible: true, tick });
    }
    const cues = state.environment?.audioCues;
    for (const kind of ["blaze", "enderman"]) {
      const visible = !!state.targets?.some(t => t.target === kind && t.distance <= 56);
      if (visible || Array.isArray(cues) && cues.some(cue => cue?.kind === kind))
        found.push({ kind, x, y, z, visible, tick });
    }
    return found.filter(p => !this.sightings.some(old => old.kind === p.kind && (old.visible || !p.visible)
      && (tick - old.tick < 20 * 45 || Math.hypot(p.x - old.x, p.y - old.y, p.z - old.z) <= 56)));
  }

  reportedDiscoveries(findings: Finding[]) {
    this.sightings.push(...findings);
    if (this.sightings.length > 24) this.sightings.splice(0, this.sightings.length - 24);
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
