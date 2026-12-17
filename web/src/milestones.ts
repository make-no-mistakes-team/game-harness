import type { SurvivalAgentGoal, SurvivalAgentSnapshot } from "../../src/shared/goals.ts";

export interface Milestone { label: string; icon: string; has: (items: Map<string, number>) => boolean }

const any = (items: Map<string, number>, test: (id: string) => boolean) => {
  for (const [id, count] of items) if (count > 0 && test(id)) return true;
  return false;
};
const holds = (...ids: string[]) => (items: Map<string, number>) => ids.some(id => (items.get(`minecraft:${id}`) ?? 0) > 0);

const LOGS: Milestone = { label: "Logs", icon: "block/oak_log", has: items => any(items, id => id.endsWith("_log") || id.endsWith("_planks")) };
const TABLE: Milestone = { label: "Crafting table", icon: "block/crafting_table_front", has: holds("crafting_table") };
const WOOD: Milestone = { label: "Wooden pickaxe", icon: "item/wooden_pickaxe", has: holds("wooden_pickaxe") };
const STONE: Milestone = { label: "Stone pickaxe", icon: "item/stone_pickaxe", has: holds("stone_pickaxe") };
const IRON_ORE: Milestone = { label: "Iron ore", icon: "block/iron_ore", has: holds("raw_iron", "iron_ore") };
const IRON: Milestone = { label: "Iron pickaxe", icon: "item/iron_pickaxe", has: holds("iron_pickaxe") };
const DIAMOND: Milestone = { label: "Diamond", icon: "item/diamond", has: holds("diamond") };
const DIAMOND_PICK: Milestone = { label: "Diamond pickaxe", icon: "item/diamond_pickaxe", has: holds("diamond_pickaxe") };
const BUCKET: Milestone = { label: "Bucket", icon: "item/bucket", has: holds("bucket", "water_bucket", "lava_bucket") };
const FLINT: Milestone = { label: "Flint and steel", icon: "item/flint_and_steel", has: holds("flint_and_steel") };
const PORTAL: Milestone = { label: "Nether portal", icon: "item/flint_and_steel", has: () => false };

export const GOAL_NAMES: Record<SurvivalAgentGoal, string> = {
  wooden_pickaxe: "Wooden pickaxe", stone_pickaxe: "Stone pickaxe", iron_pickaxe: "Iron pickaxe",
  diamond: "Diamond", diamond_pickaxe: "Diamond pickaxe", nether_portal: "Nether portal",
  beat_game: "Beat Minecraft", custom: "Custom goal",
};
export const GOAL_ICONS: Record<SurvivalAgentGoal, string> = {
  wooden_pickaxe: "item/wooden_pickaxe", stone_pickaxe: "item/stone_pickaxe", iron_pickaxe: "item/iron_pickaxe",
  diamond: "item/diamond", diamond_pickaxe: "item/diamond_pickaxe", nether_portal: "item/flint_and_steel",
  beat_game: "item/ender_eye", custom: "item/writable_book",
};

const GOAL_STEPS: Record<SurvivalAgentGoal, Milestone[]> = {
  wooden_pickaxe: [LOGS, TABLE, WOOD],
  stone_pickaxe: [LOGS, TABLE, WOOD, STONE],
  iron_pickaxe: [LOGS, TABLE, WOOD, STONE, IRON_ORE, IRON],
  diamond: [LOGS, TABLE, WOOD, STONE, IRON_ORE, IRON, DIAMOND],
  diamond_pickaxe: [LOGS, TABLE, WOOD, STONE, IRON_ORE, IRON, DIAMOND, DIAMOND_PICK],
  nether_portal: [LOGS, TABLE, WOOD, STONE, IRON_ORE, IRON, BUCKET, FLINT, PORTAL],
  beat_game: [{ label: "Dragon defeated and End exited", icon: "item/ender_eye", has: () => false }],
  custom: [],
};

export function milestonesFor(goal: SurvivalAgentGoal): Milestone[] { return GOAL_STEPS[goal]; }

/**
 * A step stays reached once observed; holding a later item never fabricates earlier observations.
 * The last step is the goal itself, reached only when the supervisor verified it.
 */
export class Ladder {
  private reached = new Set<number>();
  private run: string | null = null;
  steps: Milestone[] = [];

  reset() { this.reached.clear(); this.run = null; this.steps = []; }
  done(index: number) { return this.reached.has(index); }
  get current() {
    let latest = -1;
    for (const index of this.reached) latest = Math.max(latest, index);
    return latest + 1 < this.steps.length ? latest + 1 : -1;
  }
  get count() { return this.reached.size; }

  update(s: Pick<SurvivalAgentSnapshot, "goal" | "run" | "slots" | "won" | "inventory">): number {
    if (!s.goal) { this.reset(); return 0; }
    if (this.run !== s.run || this.steps[this.steps.length - 1] !== GOAL_STEPS[s.goal].at(-1)) {
      this.run = s.run; this.reached.clear(); this.steps = GOAL_STEPS[s.goal];
    }
    const items = new Map<string, number>(Object.entries(s.inventory ?? {}));
    if (!s.inventory) for (const slot of s.slots ?? []) if (slot) items.set(slot.id, (items.get(slot.id) ?? 0) + slot.count);
    const last = this.steps.length - 1;
    this.steps.forEach((step, i) => { if (i < last && step.has(items)) this.reached.add(i); });
    if (s.won === true) this.reached.add(last);
    return this.count;
  }
}
