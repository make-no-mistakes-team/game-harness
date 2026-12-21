/** Conditional permissions attached to one accepted revision in one visit. */
const kinds = [
  "gather_wood", "mine_stone", "mine_ore", "gather_flint", "fill_water",
  "explore_cave", "explore", "gather_food", "cast_portal",
] as const;

export interface FieldRule {
  when: "nearby" | "idle";
  kind: (typeof kinds)[number];
  target: string;
  count: number;
}

export const fieldWorkParameter = {
  description: "Up to three one-shot alternatives in priority order. Null keeps them on append or clears on replacement. [] explicitly clears.",
  anyOf: [{
    type: "array", maxItems: 3,
    items: {
      type: "object", additionalProperties: false,
      required: ["when", "kind", "target", "count"],
      properties: {
        when: { type: "string", enum: ["nearby", "idle"] },
        kind: { type: "string", enum: [...kinds] },
        target: { type: "string" },
        count: { type: "integer" },
      },
    },
  }, { type: "null" }],
};

function validRule(r: FieldRule) {
  if (!r || !["nearby", "idle"].includes(r.when) || !kinds.includes(r.kind)
      || typeof r.target !== "string" || r.target.length > 85 || !Number.isSafeInteger(r.count)) return false;
  const stock = r.count >= 1 && r.count <= 64;
  switch (r.kind) {
    case "gather_wood": return stock && r.target === "logs";
    case "mine_stone": return stock && r.target === "stone";
    case "mine_ore": return stock && ["iron", "coal", "diamond"].includes(r.target);
    case "gather_flint": return stock && r.target === "flint";
    case "fill_water": return r.count === 1 && r.target === "water";
    case "gather_food": return r.when === "idle" && stock && r.target === "food";
    case "explore": return r.when === "idle" && r.count >= 0 && r.count <= 512
      && (["surface", "lava"].includes(r.target) || (r.target.startsWith("seek:") && !!r.target.slice(5).trim()));
    case "explore_cave": return r.count >= -64 && r.count <= 320 && (r.target === "lava"
      || r.when === "idle" && ["iron", "coal", "diamond"].includes(r.target));
    case "cast_portal": return r.count === 1 && ["shore", "frame", "either"].includes(r.target);
  }
}

export function parseFieldWork(value: unknown): FieldRule[] | null | string {
  if (value == null) return null;
  if (!Array.isArray(value) || value.length > 3) return "Submit up to three fieldWork rules, or null.";
  const rules: FieldRule[] = [];
  for (const raw of value) {
    if (!validRule(raw)) return "Use a listed fieldWork rule, target and count. Only idle allows food, long travel or cave ore searches.";
    const { when, kind, target, count } = raw;
    if (rules.some(r => r.when === when && r.kind === kind && r.target === target && r.count === count))
      return "Remove duplicate fieldWork rules.";
    rules.push({ when, kind, target, count });
  }
  return rules;
}
