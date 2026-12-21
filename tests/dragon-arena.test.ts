import { expect, test } from "bun:test";
import { scoreTrials } from "../src/diagnostics/dragon-score.ts";
import { enterArena, fightEnd, prepareArena, practiceCommands, teamKit, trialKit, trialRespawn, trialSetup,
  verifiedKill, type ArenaMode } from "../src/diagnostics/dragon-arena.ts";

test("the 60% benchmark keeps failures and rejects mixed or recycled trials", () => {
  const attempts = Array.from({ length: 5 }, (_, i) => ({
    seed: String(i), actor: "actor", version: 2, model: "same", won: i < 3,
    elapsed: 70, deaths: i, remaining: 0, requests: 3, reason: "result",
  }));
  expect(scoreTrials(attempts)).toEqual({ wins: 3, trials: 5, rate: .6, reached: true, deaths: 10, requests: 15 });
  expect(scoreTrials([...attempts, { ...attempts[4]!, seed: "5" }]).reached).toBe(false);
  expect(() => scoreTrials(attempts.slice(0, 3))).toThrow("five");
  expect(() => scoreTrials([...attempts, attempts[0]!])).toThrow("Repeated");
  for (const change of [{ actor: "different" }, { version: 3 }, { model: "other" }]) {
    expect(() => scoreTrials([...attempts, { ...attempts[1]!, seed: "6", ...change }])).toThrow("fixed");
  }
});

test("only saved kill credit for the dragon counts", () => {
  expect(verifiedKill({ stats: { "minecraft:killed": { "minecraft:ender_dragon": 1 } } })).toBe(true);
  for (const data of [null, { won: true }, { stats: { "minecraft:killed": { "minecraft:enderman": 1 } } },
    { stats: { "minecraft:killed_by": { "minecraft:ender_dragon": 1 } } },
    { stats: { "minecraft:killed": { "minecraft:ender_dragon": "1" } } }]) expect(verifiedKill(data)).toBe(false);
});

test("full and portal preparation preserve the natural dragon and its crystals", () => {
  for (const mode of ["practice", "full", "portal"] as const) {
    const commands = [...prepareArena(mode), ...enterArena(mode, "HarnessAgent")];
    expect(commands).toContain("difficulty normal");
    expect(commands.some(command => /\b(?:kill|summon|damage|effect)\b/.test(command))).toBe(false);
    expect(commands.some(command => /dragon|end_crystal|Health|Invulnerable/.test(command))).toBe(false);
    expect(commands.filter(command => command.startsWith("gamemode"))).toEqual(["gamemode survival HarnessAgent"]);
  }
  expect(practiceCommands).toEqual([
    "execute in minecraft:the_end run kill @e[type=minecraft:end_crystal]",
  ]);
});

test("entry distinguishes direct combat from a vanilla portal transition", () => {
  expect(enterArena("practice", "Agent").at(-1)).toContain("in minecraft:the_end run tp Agent 20.5 65 0.5");
  expect(enterArena("full", "Agent").at(-1)).toContain("in minecraft:the_end run tp Agent 20.5 65 0.5");
  expect(enterArena("portal", "Agent").at(-1)).toContain("in minecraft:overworld run tp Agent 0.5 66 0.5");
  const portal = prepareArena("portal");
  expect(portal.filter(command => command.endsWith(" minecraft:end_portal"))).toHaveLength(1);
  expect(portal.filter(command => command.includes("end_portal_frame[eye=true"))).toHaveLength(4);
  expect(portal.some(command => command.includes("the_end run fill"))).toBe(false);
});

test("combatant receives usable equipment in distinct slots without changing spectators", () => {
  const commands = enterArena("full", "HarnessAgent");
  const equipment = commands.filter(command => command.startsWith("item replace entity"));
  const slots = equipment.map(command => command.split(" ")[4]);
  expect(new Set(slots).size).toBe(equipment.length);
  expect(equipment).toHaveLength(14);
  expect(equipment).toContain("item replace entity HarnessAgent hotbar.0 with minecraft:diamond_sword 1");
  expect(equipment).toContain("item replace entity HarnessAgent hotbar.1 with minecraft:bow 1");
  expect(equipment).toContain("item replace entity HarnessAgent hotbar.4 with minecraft:water_bucket 1");
  expect(equipment.filter(command => command.includes(" with minecraft:arrow 64"))).toHaveLength(2);
  expect(equipment.some(command => /potion|golden_apple/.test(command))).toBe(false);
  expect(equipment.filter(command => command.includes(" armor."))).toHaveLength(4);
  expect(commands.every(command => !command.includes("@"))).toBe(true);
  expect(commands.indexOf("clear HarnessAgent")).toBeLessThan(commands.indexOf(equipment[0]!));
});

test("invalid modes and player names cannot introduce commands or selectors", () => {
  for (const name of ["", "@a", "@e[type=player]", "a b", "a\nkill @e", "a;stop", "a".repeat(17)])
    expect(() => enterArena("full", name)).toThrow();
  for (const mode of ["", "other", "full\nstop"])
    expect(() => prepareArena(mode as ArenaMode)).toThrow();
  expect(() => enterArena("full", "Valid_Name123")).not.toThrow();
});

test("enhanced equipment is opt-in and does not change dragon health", () => {
  expect(enterArena("practice", "HarnessAgent").join(" ")).not.toContain("enchantments");
  const commands = enterArena("practice", "HarnessAgent", true);
  expect(commands.filter(c => c.includes("minecraft:enchantments"))).toHaveLength(6);
  expect(commands.join(" ")).toContain('"minecraft:feather_falling":4');
  expect(commands.join(" ")).not.toContain("dragon");
});

test("teammates share the ordinary equipment without potions or enchantments", () => {
  const single = enterArena("full", "Agent");
  const expected = single.slice(0, -1).filter(command => !command.includes(" with minecraft:potion["));
  expect(enterArena("full", "Agent", false, false)).toEqual([...expected, single.at(-1)!]);
  for (let slot = 0; slot < 4; slot++) {
    const commands = teamKit("Agent", slot);
    expect(commands.slice(0, -1)).toEqual(expected);
    expect(commands.slice(0, 2)).toEqual(["gamemode survival Agent", "clear Agent"]);
    expect(commands.filter(command => command.startsWith("item replace entity"))).toHaveLength(14);
    expect(commands.join(" ")).not.toMatch(/potion|enchantment|\beffect\b/);
  }
  expect(single.filter(command => command.includes(" with minecraft:potion["))).toHaveLength(0);
  expect(enterArena("practice", "Agent").filter(command => command.includes(" with minecraft:potion["))).toHaveLength(3);
});

test("four teammates arrive separately within the supported pad and face the center", () => {
  const positions: number[][] = [];
  for (let slot = 0; slot < 4; slot++) {
    const arrival = teamKit(`Agent${slot}`, slot).at(-1)!;
    const match = arrival.match(/^execute in minecraft:the_end run tp Agent\d ([\d.]+) 65 (-?[\d.]+) facing 0 65 0$/);
    expect(match).not.toBeNull();
    const x = Number(match![1]), z = Number(match![2]);
    expect(x).toBeGreaterThanOrEqual(18.5);
    expect(x).toBeLessThanOrEqual(22.5);
    expect(z).toBeGreaterThanOrEqual(-1.5);
    expect(z).toBeLessThanOrEqual(2.5);
    for (const [otherX, otherZ] of positions) expect(Math.hypot(x - otherX!, z - otherZ!)).toBeGreaterThanOrEqual(2);
    positions.push([x, z]);
  }
});

test("team slots and names must identify one of the four combatants", () => {
  for (const slot of [-1, 4, 0.5, NaN, Infinity]) expect(() => teamKit("Agent", slot)).toThrow();
  for (const name of ["", "@a", "a b", "a\nkill @e", "a".repeat(17)]) expect(() => teamKit(name, 0)).toThrow();
});

test("a fight without a deadline lasts until the last player or dragon dies", () => {
  for (const elapsed of [0, 331_000, 480_000, 10_800_000, 86_400_000]) {
    expect(fightEnd(false, false, elapsed, null)).toBeNull();
    expect(fightEnd(false, true, elapsed, null)).toBe("defeat");
    expect(fightEnd(true, false, elapsed, null)).toBe("dragon");
  }
  expect(fightEnd(true, true, 480_000, null)).toBe("dragon");
  expect(fightEnd(false, false, 480_000, 480)).toBe("timeout");
});

test("seeded trial equipment and position reproduce without depending on the player name", () => {
  const first = trialKit("recorded-seed", "Agent");
  expect(trialKit("recorded-seed", "Agent")).toEqual(first);
  expect(trialKit("recorded-seed", "Other").items).toEqual(first.items);
  expect(trialKit("recorded-seed", "Other").spawn).toEqual(first.spawn);
  expect(trialKit("different-seed", "Agent").spawn).not.toEqual(first.spawn);
  expect(first.commands.slice(0, 2)).toEqual(["gamemode survival Agent", "clear Agent"]);
  expect(first.commands.at(-1)).toBe(`execute in minecraft:the_end positioned ${first.spawn.x} 0 ${first.spawn.z}`
    + ` positioned over motion_blocking_no_leaves run tp Agent ~ ~ ~ ${first.spawn.yaw} ${first.spawn.pitch}`);
});

test("trials preserve the natural arena and equip normal resources with rare ranged disadvantages", () => {
  expect(trialSetup()).toContain("difficulty normal");
  expect(trialSetup().join(" ")).not.toMatch(/\b(fill|setblock|kill|summon|damage|effect|tp)\b/);
  const frequency = { bow: 0, crossbow: 0, none: 0, low: 0, infinity: 0 };
  const positions = new Set<string>(), yaws = new Set<number>(), materials = new Set<string>();
  for (let seed = 0; seed < 1000; seed++) {
    const trial = trialKit(`trial-${seed}`, "Agent");
    frequency[trial.ranged]++;
    if (trial.ammunition.profile === "low") frequency.low++;
    if (trial.ammunition.infinity) frequency.infinity++;
    const radius = Math.hypot(trial.spawn.x, trial.spawn.z);
    expect(radius).toBeGreaterThan(17);
    expect(radius).toBeLessThan(31);
    positions.add(`${trial.spawn.x},${trial.spawn.z}`);
    yaws.add(trial.spawn.yaw);
    expect(trial.spawn.pitch).toBeGreaterThanOrEqual(18);
    expect(trial.spawn.pitch).toBeLessThanOrEqual(30);
    for (const item of [...Object.values(trial.armor), trial.sword, trial.pickaxe]) {
      expect(item).toMatch(/^(iron|diamond)_(helmet|chestplate|leggings|boots|sword|pickaxe)$/);
      materials.add(item.split("_")[0]!);
    }
    expect(trial.food.count).toBeGreaterThanOrEqual(48);
    expect(trial.food.count).toBeLessThanOrEqual(64);
    expect(trial.blocks.count).toBeGreaterThanOrEqual(128);
    expect(trial.blocks.count).toBeLessThanOrEqual(192);
    expect(trial.commands.join(" ")).not.toMatch(/potion|golden_apple|\b(effect|fill|setblock|kill|summon|damage)\b/);
    expect(new Set(trial.items.map(item => item.slot)).size).toBe(trial.items.length);
    expect(trial.items.filter(item => item.item === "arrow").reduce((sum, item) => sum + item.count, 0)).toBe(trial.ammunition.count);
    expect(trial.items.filter(item => item.item === "cobblestone").reduce((sum, item) => sum + item.count, 0)).toBe(trial.blocks.count);
    expect(trial.items.every(item => Number.isInteger(item.count) && item.count >= 1 && item.count <= 64)).toBe(true);
    const enchanted = trial.items.filter(item => item.item.includes("enchantments"));
    expect(enchanted.length).toBe(trial.ammunition.infinity ? 1 : 0);
    if (trial.ammunition.infinity) {
      expect(trial.ranged).toBe("bow");
      expect(enchanted[0]!.item).toBe('bow[minecraft:enchantments={levels:{"minecraft:infinity":1}}]');
    }
    if (trial.ranged === "none") expect(trial.ammunition.count).toBe(0);
    else if (trial.ammunition.profile === "normal") expect(trial.ammunition.count).toBeGreaterThanOrEqual(64);
    else expect(trial.ammunition.count).toBeLessThanOrEqual(16);
  }
  expect(frequency.bow).toBeGreaterThan(600);
  expect(frequency.crossbow).toBeGreaterThan(0);
  expect(frequency.crossbow).toBeLessThan(80);
  expect(frequency.none).toBeGreaterThan(0);
  expect(frequency.none).toBeLessThan(50);
  expect(frequency.low).toBeGreaterThan(0);
  expect(frequency.low).toBeLessThan(60);
  expect(frequency.infinity).toBeGreaterThan(0);
  expect(frequency.infinity).toBeLessThan(70);
  expect(positions.size).toBeGreaterThan(500);
  expect(yaws.size).toBeGreaterThan(250);
  expect(materials).toEqual(new Set(["iron", "diamond"]));
});

test("trial respawn records actual entry and invalid inputs cannot alter commands", () => {
  expect(trialRespawn("Agent")).toBe("execute at Agent run spawnpoint Agent ~ ~ ~");
  for (const name of ["", "@a", "a b", "a\nkill @e", "a".repeat(17)]) {
    expect(() => trialKit("seed", name)).toThrow();
    expect(() => trialRespawn(name)).toThrow();
  }
  for (const seed of ["", "x".repeat(257)]) expect(() => trialKit(seed, "Agent")).toThrow();
  const injected = trialKit("seed\nkill @e", "Agent");
  expect(injected.commands.every(command => !/[\r\n@]/.test(command))).toBe(true);
});


test("trial credit requires a timely saved kill after clearing the crystals without gear loss", async () => {
  const { trialWon } = await import("../src/diagnostics/dragon-arena.ts");
  expect(trialWon(500, 2700000, false, true)).toBe(true);
  expect(trialWon(500, 2700001, false, true)).toBe(false);
  expect(trialWon(500, 500, false, true)).toBe(false);
  expect(trialWon(undefined, 500, false, true)).toBe(false);
  expect(trialWon(400, undefined, false, true)).toBe(false);
  expect(trialWon(400, 500, true, true)).toBe(false);
  expect(trialWon(400, 500, false, false)).toBe(false);
});
