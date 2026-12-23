/**
 * Measured travel since recent decisions, including time spent waiting for
 * replies. Replacing an order doesn't change the ground already covered.
 * No locations or elapsed counters persist outside this life and visit.
 */
type Position = { x: number; y: number; z: number };
export interface TravelSightings {
  travelLeads?: {
    nearest: (Position & { kind: string; dist: number; ageTicks?: number })[];
    masonry?: { highest: Position & { ageTicks: number }; clearAbove?: Position & { ageTicks: number } };
  };
  targets?: { target: string; distance: number }[];
}
type Finding = Position & { kind: string; visible: boolean; near: boolean; tick: number };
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
  activeTask: { id?: string; kind: string; target: string; pos?: readonly number[] } | null;
  recentReceipts?: { id: string; kind: string; outcome: string; detail: string; tick: number }[];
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
const quarry = ["blaze", "enderman", "hoglin"];
function sighted(state: TrailSample, kind: string, radius: number) {
  if (state.targets?.some(t => t.target === kind && t.distance <= radius)) return true;
  const calm = state.environment?.calmEnderman;
  return kind === "enderman" && !!calm && typeof calm === "object" && "distance" in calm
    && typeof calm.distance === "number" && calm.distance >= 0 && calm.distance <= radius;
}

function trader(state: TrailSample) {
  const nearby = state.environment?.nearbyPiglins;
  return state.dimension === "minecraft:the_nether" && Array.isArray(nearby)
    && nearby.some(piglin => piglin?.equippedToTrade === true && piglin.distance <= 12);
}
const distance = (a: Position, b: Position) => Math.hypot(a.x - b.x, a.y - b.y, a.z - b.z);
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
  private wall?: { anchor: Position; last: Position };
  private missingSince = new Map<string, number>();
  private visited = new Set<string>();
  private lastNewGround = 0;
  private lastReceipt = -1;
  private probes: { x: number; y: number; z: number; tick: number; result: string }[] = [];

  // Count ground actually crossed, including passages walked while the
  // provider was thinking. A different order label does not make it new.
  private recordGround(state: TrailSample) {
    const key = `${Math.floor(state.x / 16)},${Math.floor(state.z / 16)}`;
    if (!this.visited.has(key)) {
      if (this.visited.size >= 4096) this.visited.delete(this.visited.values().next().value!);
      this.visited.add(key);
      this.lastNewGround = state.tick;
    }
    const cutoff = this.lastReceipt;
    for (const receipt of state.recentReceipts ?? []) {
      if (receipt.tick <= cutoff || receipt.tick > state.tick || receipt.kind !== "explore"
          || receipt.outcome !== "partial") continue;
      this.lastReceipt = Math.max(this.lastReceipt, receipt.tick);
      if (state.tick - receipt.tick > 20) continue;
      this.probes.push({x: Math.floor(state.x), y: Math.floor(state.y), z: Math.floor(state.z),
        tick: receipt.tick, result: receipt.detail.slice(0, 100)});
      if (this.probes.length > 8) this.probes.shift();
    }
  }

  coverage(state: TrailSample) {
    if (!this.visited.size || state.dimension !== "minecraft:the_nether") return;
    // Sample ahead from the *arrival* point during a return, so the
    // strategist can append work without waiting for another turn there.
    const task = state.activeTask;
    const dest = task?.kind === "navigate" ? task.pos : undefined;
    const x = Math.floor(dest?.[0] ?? state.x), z = Math.floor(dest?.[2] ?? state.z);
    const directions = ["E", "SE", "S", "SW", "W", "NW", "N", "NE"];
    const walked: Record<string, number[]> = {};
    for (let i = 0; i < directions.length; i++) {
      const bearing = i * Math.PI / 4;
      const dx = Math.cos(bearing), dz = Math.sin(bearing);
      const seen = [];
      for (let d = 16; d <= 128; d += 16) {
        const sx = Math.floor((x + Math.round(dx * d)) / 16);
        const sz = Math.floor((z + Math.round(dz * d)) / 16);
        if (this.visited.has(`${sx},${sz}`)) seen.push(d);
      }
      if (seen.length) walked[directions[i]!] = seen;
    }
    return { fromXZ: [x,z], walked, sectorsVisited: this.visited.size,
      secondsSinceNewSector: seconds(state.tick - this.lastNewGround), recentPartialSearches: this.probes };
  }

  observe(state: TrailSample) {
    const scope = JSON.stringify([state.life, state.visit, state.dimension]);
    if (this.scope !== scope) {
      this.scope = scope;
      this.trail = [];
      this.sightings = [];
      this.wall = undefined;
      this.missingSince.clear();
      this.ascent = undefined;
      this.reportedAt = -Infinity;
      this.visited.clear();
      this.probes = [];
      this.lastReceipt = state.tick - 1;
    }
    const last = this.trail.at(-1);
    if (state.dimension === "minecraft:the_nether" && (!last || state.tick >= last.tick)) this.recordGround(state);
    // Measure a real break in visibility, including during inference.
    // A long continuous sighting or a brief occlusion is one encounter.
    if (state.targets) for (const kind of [...quarry, "barter"]) {
      const missing = this.missingSince.get(kind);
      if (!(kind === "barter" ? trader(state) : sighted(state, kind, 56))) {
        if (missing === undefined) this.missingSince.set(kind, state.tick);
      } else if (missing !== undefined) {
        if (state.tick - missing >= 20 * 20) this.sightings = this.sightings.filter(p => p.kind !== kind);
        this.missingSince.delete(kind);
      }
    }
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

  // Distinguish a recent long sightline from a remembered local landmark.
  // Keep the first brick as the anchor as successive neighbors come into
  // view, but allow a different cluster to trigger a review immediately.
  discoveries(state: TrailSample): Finding[] {
    const { x, y, z, tick } = state;
    const found: Finding[] = [];
    // The high span can come into view after the player has already
    // reported the bottom of its support. Don't let that suppress a look
    // at a much better destination. A past Blaze is context only.
    const masonry = state.travelLeads?.masonry;
    if (masonry && state.dimension === "minecraft:the_nether") {
      const { highest, clearAbove } = masonry;
      const top = clearAbove && clearAbove.y >= highest.y - 5 ? clearAbove : highest;
      if (top.y >= y + 8 && top.ageTicks >= 0 && top.ageTicks <= 100
          && distance(state, top) <= Number(state.environment?.sightRangeBlocks)) {
        found.push({ kind: "upper_masonry", x: top.x, y: top.y, z: top.z, visible: true, near: false, tick });
      }
    }
    const lookingForWood = state.dimension === "minecraft:overworld" && state.activeTask?.kind === "gather_wood"
      && !state.environment?.rememberedLogs && !Object.keys(state.inventory).some(k => k.endsWith("_log"));
    for (const point of state.travelLeads?.nearest ?? []) {
      const near = point.dist <= 56;
      if (lookingForWood && (point.kind === "planks" || point.kind === "chest" || point.kind === "rail")
          && (near || point.dist <= Number(state.environment?.sightRangeBlocks) && (point.ageTicks ?? Infinity) <= 100)) {
        found.push({ kind: point.kind, x: point.x, y: point.y, z: point.z, visible: true, near, tick });
      } else if (point.kind === "nether_fortress_clue") {
        if (!near && !(point.dist <= Number(state.environment?.sightRangeBlocks)
            && point.ageTicks !== undefined && point.ageTicks >= 0 && point.ageTicks <= 20 * 5)) continue;
        if (!this.wall || distance(this.wall.last, point) > 16) this.wall = { anchor: point, last: point };
        else this.wall.last = point;
        const { x, y, z } = this.wall.anchor;
        found.push({ kind: point.kind, x, y, z, visible: true, near, tick });
      } else if (near && ["stronghold_clue", "spawner", "end_portal_frame"].includes(point.kind)) {
        found.push({ kind: point.kind, x: point.x, y: point.y, z: point.z, visible: true, near, tick });
      }
    }
    const cues = state.environment?.audioCues;
    if (trader(state) && state.activeTask?.kind !== "barter")
      found.push({ kind: "barter", x, y, z, visible: true, near: true, tick });
    for (const kind of quarry) {
      if (kind === "hoglin" && (state.dimension !== "minecraft:the_nether" || state.activeTask?.kind === "hunt_entity"
          || (state.combat?.foodCount ?? Infinity) + (state.combat?.rawMeat ?? 0) > 5
          || !sighted(state, kind, 28))) continue;
      const visible = sighted(state, kind, 56);
      // Match the player's local pursuit radius. The live actor still
      // checks visibility, safety and the approach before closing.
      const near = sighted(state, kind, 28);
      if (visible || Array.isArray(cues) && cues.some(cue => cue?.kind === kind))
        found.push({ kind, x, y, z, visible, near, tick });
    }
    return found.filter(p => !this.sightings.some(old => old.kind === p.kind
      && (old.visible || !p.visible) && (old.near || !p.near)
      && (p.kind === "nether_fortress_clue" ? distance(p, old) <= 32
        : tick - old.tick < 20 * 45 || distance(p, old) <= 56)));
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
