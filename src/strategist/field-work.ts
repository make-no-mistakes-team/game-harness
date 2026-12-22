/** Conditional permissions attached to one accepted revision in one visit. */
const kinds = [
  "gather_wood", "mine_stone", "mine_ore", "gather_flint", "fill_water",
  "explore_cave", "explore", "gather_food", "cast_portal", "smelt", "craft",
] as const;

// Shared by the model's outcome schema and the physical permission checks.
export const fieldItems = {
  ores: ["iron", "coal", "diamond"],
  recipes: ["crafting_table", "furnace", "stone_pickaxe", "iron_pickaxe", "stone_axe", "bucket", "flint_and_steel", "shield"],
  inputs: ["raw_iron", "raw_gold", "raw_copper", "raw_meat", "sand"],
  scouts: ["surface", "lava"],
  portals: ["shore", "frame", "either"],
} as const;

export interface FieldRule {
  when: "nearby" | "idle" | "if_partial";
  kind: (typeof kinds)[number];
  target: string;
  count: number;
}

function validRule(r: FieldRule) {
  if (!r || !["nearby", "idle", "if_partial"].includes(r.when) || !kinds.includes(r.kind)
      || typeof r.target !== "string" || r.target.length > 85 || !Number.isSafeInteger(r.count)) return false;
  if (r.when === "if_partial") return r.kind === "explore" && r.count >= 1 && r.count <= 512
    && r.target.startsWith("seek:") && !!r.target.replace(/^seek:(?:surface:|underground:)?/, "").trim();
  const stock = r.count >= 1 && r.count <= 64;
  const allowed = (items: readonly string[]) => items.includes(r.target);
  switch (r.kind) {
    case "gather_wood": return stock && r.target === "logs";
    case "mine_stone": return stock && r.target === "stone";
    case "mine_ore": return stock && allowed(fieldItems.ores);
    case "gather_flint": return stock && r.target === "flint";
    case "fill_water": return r.count === 1 && r.target === "water";
    case "gather_food": return r.when === "idle" && stock && r.target === "food";
    case "craft": return r.when === "idle" && (r.target === "torch" ? r.count === 4
      : r.count === 1 && allowed(fieldItems.recipes));
    case "smelt": return r.when === "idle" && stock && allowed(fieldItems.inputs);
    case "explore": return r.when === "idle" && r.count >= 0 && r.count <= 512
      && (allowed(fieldItems.scouts) || (r.target.startsWith("seek:") && !!r.target.slice(5).trim()));
    case "explore_cave": return r.count >= -64 && r.count <= 320 && (r.target === "lava"
      || r.when === "idle" && allowed(fieldItems.ores));
    case "cast_portal": return r.count === 1 && allowed(fieldItems.portals);
  }
}

export function parseFieldWork(value: unknown): FieldRule[] | null | string {
  if (value == null) return null;
  if (!Array.isArray(value) || value.length > 3) return "Submit up to three fieldWork rules, or null.";
  const rules: FieldRule[] = [];
  for (const raw of value) {
    if (!validRule(raw)) return "Use a listed fieldWork rule, target and count. Use if_partial only for a bounded explore search.";
    if (raw.when === "if_partial" && value.length !== 1) return "Submit if_partial alone, without repeating current permissions.";
    const { when, kind, target, count } = raw;
    if (rules.some(r => r.when === when && r.kind === kind && r.target === target && r.count === count))
      return "Remove duplicate fieldWork rules.";
    rules.push({ when, kind, target, count });
  }
  return rules;
}
