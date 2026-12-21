export type ArenaMode = "practice" | "full" | "portal";

/** Only a limit explicitly supplied by the operator can end a fight early. */
export function fightEnd(dragonDefeated: boolean, allPlayersDead: boolean, elapsedMs: number,
                         limitSeconds: number | null): "dragon" | "defeat" | "timeout" | null {
  if (dragonDefeated) return "dragon";
  if (allPlayersDead) return "defeat";
  return limitSeconds !== null && elapsedMs >= limitSeconds * 1000 ? "timeout" : null;
}

/** Read the combatant's own statistics in this fresh save, never a global boss disappearance. */
export function verifiedKill(data: unknown): boolean {
  if (!data || typeof data !== "object" || !("stats" in data)) return false;
  const stats = data.stats;
  if (!stats || typeof stats !== "object" || !("minecraft:killed" in stats)) return false;
  const killed = stats["minecraft:killed"];
  return !!killed && typeof killed === "object" && "minecraft:ender_dragon" in killed
    && killed["minecraft:ender_dragon"] === 1;
}

const end = "execute in minecraft:the_end run ";
const overworld = "execute in minecraft:overworld run ";

function checkMode(mode: ArenaMode): void {
  if (mode !== "practice" && mode !== "full" && mode !== "portal")
    throw new Error("Choose practice, full or portal for the dragon arena.");
}

function checkPlayer(name: string): void {
  if (!/^[A-Za-z0-9_]{1,16}$/.test(name)) throw new Error("Expected a Minecraft player name.");
}

/** Load the natural arena before admission. This neither edits terrain nor changes the boss. */
export function trialSetup(): string[] {
  return [
    "difficulty normal",
    "gamerule keepInventory false",
    "gamerule doMobSpawning true",
    "gamerule mobGriefing true",
    "gamerule naturalRegeneration true",
    `${end}forceload add -64 -64 63 63`,
  ];
}

/** Prepare a fresh, isolated vanilla world before admitting the combatant.
 * Wait for forceload to finish loading chunks before sending the terrain commands.
 * The ordinary End fight creates its dragon when a survival player arrives. */
export function prepareArena(mode: ArenaMode): string[] {
  checkMode(mode);
  const commands = trialSetup();
  if (mode === "portal") return [...commands,
    `${overworld}forceload add -16 -16 15 15`,
    `${overworld}fill -3 64 -3 3 64 3 minecraft:stone`,
    `${overworld}fill -3 65 -3 3 69 3 minecraft:air`,
    `${overworld}fill -1 65 -2 1 65 -2 minecraft:end_portal_frame[eye=true,facing=south]`,
    `${overworld}fill -1 65 2 1 65 2 minecraft:end_portal_frame[eye=true,facing=north]`,
    `${overworld}fill -2 65 -1 -2 65 1 minecraft:end_portal_frame[eye=true,facing=east]`,
    `${overworld}fill 2 65 -1 2 65 1 minecraft:end_portal_frame[eye=true,facing=west]`,
    `${overworld}fill -1 65 -1 1 65 1 minecraft:end_portal`,
  ];
  // A small supported arrival pad stays clear of the central fountain and the towers.
  return [...commands,
    `${end}fill 18 58 -2 22 64 2 minecraft:end_stone`,
    `${end}fill 18 65 -2 22 68 2 minecraft:air`,
  ];
}

/** Grant the declared kit once before the fight. Never use a selector for the combatant. */
export function enterArena(mode: ArenaMode, name: string, enchanted = false, potions = mode === "practice"): string[] {
  checkMode(mode);
  checkPlayer(name);
  const items: ReadonlyArray<readonly [slot: string, item: string, count: number]> = [
    ["hotbar.0", "diamond_sword", 1],
    ["hotbar.1", "bow", 1],
    ...(mode === "practice" ? [["hotbar.2", "golden_apple", 16] as const] : []),
    ["hotbar.3", "cooked_beef", 64],
    ["hotbar.4", "water_bucket", 1],
    ["hotbar.5", "cobblestone", 64],
    ["hotbar.6", "diamond_pickaxe", 1],
    ["hotbar.7", "cobblestone", 64],
    ["inventory.4", "cobblestone", 64],
    ["inventory.0", "arrow", 64],
    ["inventory.1", "arrow", 64],
    ...(potions ? ["inventory.2", "inventory.3", "hotbar.8"] : []).map(slot => [
      slot, 'potion[minecraft:potion_contents={potion:"minecraft:slow_falling"}]', 1,
    ] as const),
    ["armor.head", "diamond_helmet", 1],
    ["armor.chest", "diamond_chestplate", 1],
    ["armor.legs", "diamond_leggings", 1],
    ["armor.feet", "diamond_boots", 1],
  ];
  const equip = (item: string) => {
    if (!enchanted) return item;
    const enchantment = item === "bow" ? '"minecraft:power":5,"minecraft:infinity":1'
      : item === "diamond_sword" ? '"minecraft:sharpness":5'
      : item === "diamond_boots" ? '"minecraft:protection":4,"minecraft:feather_falling":4'
      : ["diamond_helmet", "diamond_chestplate", "diamond_leggings"].includes(item) ? '"minecraft:protection":4' : "";
    return enchantment ? `${item}[minecraft:enchantments={levels:{${enchantment}}}]` : item;
  };
  return [
    `gamemode survival ${name}`,
    `clear ${name}`,
    ...items.map(([slot, item, count]) => `item replace entity ${name} ${slot} with minecraft:${equip(item)} ${count}`),
    mode === "portal"
      ? `${overworld}tp ${name} 0.5 66 0.5 90 0`
      : `${end}tp ${name} 20.5 65 0.5 90 0`,
  ];
}

type TrialItem = { slot: string; item: string; count: number };

/** A seeded trial changes equipment and arrival only. The natural fight supplies all ten crystals. */
export function trialKit(seed: string, name: string) {
  checkPlayer(name);
  if (typeof seed !== "string" || seed.length < 1 || seed.length > 256)
    throw new Error("Expected a trial seed from 1 to 256 characters.");
  let state = 2166136261;
  for (let i = 0; i < seed.length; i++) state = Math.imul(state ^ seed.charCodeAt(i), 16777619) >>> 0;
  const random = () => {
    state = (state + 0x6d2b79f5) >>> 0;
    let value = Math.imul(state ^ state >>> 15, state | 1);
    value ^= value + Math.imul(value ^ value >>> 7, value | 61);
    return ((value ^ value >>> 14) >>> 0) / 4294967296;
  };
  const integer = (low: number, high: number) => low + Math.floor(random() * (high - low + 1));
  const material = () => random() < 0.35 ? "diamond" : "iron";
  const armor = { head: `${material()}_helmet`, chest: `${material()}_chestplate`,
    legs: `${material()}_leggings`, feet: `${material()}_boots` };
  const sword = `${material()}_sword`, pickaxe = `${material()}_pickaxe`;
  const rangedRoll = random();
  const ranged = rangedRoll < 0.02 ? "none" : rangedRoll < 0.06 ? "crossbow" : "bow";
  const infinity = ranged === "bow" && random() < 0.05;
  const profile = ranged === "none" ? "none" : !infinity && random() < 0.03 ? "low" : "normal";
  const ammunition = { profile, count: profile === "none" ? 0 : profile === "low" ? integer(4, 16) : integer(64, 128), infinity };
  const food = { item: random() < 0.5 ? "cooked_beef" : "cooked_porkchop", count: integer(48, 64) };
  const blocks = { item: "cobblestone", count: integer(2, 3) * 64 };
  const angle = random() * Math.PI * 2, radius = 18 + random() * 12;
  const spawn = { x: Math.floor(Math.cos(angle) * radius) + 0.5,
    z: Math.floor(Math.sin(angle) * radius) + 0.5,
    heightmap: "motion_blocking_no_leaves", yaw: integer(-180, 179), pitch: integer(18, 30) };
  const items: TrialItem[] = [
    { slot: "hotbar.0", item: sword, count: 1 },
    { slot: "hotbar.3", ...food },
    { slot: "hotbar.4", item: "water_bucket", count: 1 },
    { slot: "hotbar.5", item: blocks.item, count: 64 },
    { slot: "hotbar.6", item: pickaxe, count: 1 },
    { slot: "hotbar.7", item: blocks.item, count: 64 },
    ...Object.entries(armor).map(([slot, item]) => ({ slot: `armor.${slot}`, item, count: 1 })),
  ];
  if (ranged !== "none") items.push({ slot: "hotbar.1", item: infinity
    ? 'bow[minecraft:enchantments={levels:{"minecraft:infinity":1}}]' : ranged, count: 1 });
  if (blocks.count > 128) items.push({ slot: "hotbar.8", item: blocks.item, count: blocks.count - 128 });
  if (ammunition.count > 0) items.push({ slot: "inventory.0", item: "arrow", count: Math.min(64, ammunition.count) });
  if (ammunition.count > 64) items.push({ slot: "inventory.1", item: "arrow", count: ammunition.count - 64 });
  const commands = [
    `gamemode survival ${name}`,
    `clear ${name}`,
    ...items.map(({ slot, item, count }) => `item replace entity ${name} ${slot} with minecraft:${item} ${count}`),
    `execute in minecraft:the_end positioned ${spawn.x} 0 ${spawn.z} positioned over ${spawn.heightmap} run tp ${name} ~ ~ ~ ${spawn.yaw} ${spawn.pitch}`,
  ];
  return { version: 2, seed, armor, sword, pickaxe, ranged, ammunition, food, blocks, spawn, items, commands } as const;
}

/** Record the actual vanilla surface height after entry, once per prepared attempt. */
export function trialRespawn(name: string): string {
  checkPlayer(name);
  return `execute at ${name} run spawnpoint ${name} ~ ~ ~`;
}

/** Equip identical teammates and separate their arrival positions on the existing pad. */
export function teamKit(name: string, slot: number): string[] {
  if (!Number.isInteger(slot) || slot < 0 || slot > 3) throw new Error("Expected a team slot from 0 to 3.");
  const x = 19.5 + (slot % 2) * 2;
  const z = -0.5 + Math.floor(slot / 2) * 2;
  return [
    ...enterArena("full", name, false, false).slice(0, -1),
    `${end}tp ${name} ${x} 65 ${z} facing 0 65 0`,
  ];
}

/** Remove crystals before the player arrives. Breaking one linked to a live dragon would hurt it. */
export const practiceCommands: string[] = [
  `${end}kill @e[type=minecraft:end_crystal]`,
];


/** The match clock and the ground-truth crystal count stay in the evaluator. */
export function trialWon(firstClearMs: number | undefined, killMs: number | undefined,
                         gearLost: boolean, credited: boolean): boolean {
  return credited && !gearLost && firstClearMs !== undefined && killMs !== undefined
    && firstClearMs < killMs && killMs <= 45 * 60 * 1000;
}
