/** Conditional permissions attached to one accepted revision in one visit. */
const kinds = [
  "gather_wood", "mine_stone", "mine_ore", "gather_flint", "fill_water",
  "explore_cave", "explore", "gather_food", "cast_portal", "smelt", "navigate", "hunt_entity",
] as const;

export interface FieldRule {
  when: "nearby" | "idle" | "if_partial";
  kind: (typeof kinds)[number];
  target: string;
  count: number;
  bearing?: number;
}

export const fieldWorkParameter = {
  description: "Up to three one-shot alternatives. A list normally replaces the remaining permissions. Null keeps them on append or clears on replacement. [] clears. Submit if_partial alone for a bounded search or a return to the last opening.",
  anyOf: [{
    type: "array", maxItems: 3,
    items: {
      type: "object", additionalProperties: false,
      required: ["when", "kind", "target", "count", "bearing"],
      properties: {
        when: { type: "string", enum: ["nearby", "idle", "if_partial"] },
        kind: { type: "string", enum: [...kinds] },
        target: { type: "string" },
        count: { type: "integer" },
        bearing: { type: ["integer", "null"], minimum: 0, maximum: 359,
          description: "For explore seek: only. Direction from where the reserve starts. 0 east, 90 south, 180 west, 270 north. Null lets the terrain guide the search. Use null for all other work." },
      },
    },
  }, { type: "null" }],
};

function validRule(r: FieldRule) {
  if (!r || !["nearby", "idle", "if_partial"].includes(r.when) || !kinds.includes(r.kind)
      || typeof r.target !== "string" || r.target.length > 85 || !Number.isSafeInteger(r.count)) return false;
  if (r.bearing != null && (r.kind !== "explore" || !r.target.startsWith("seek:")
      || !Number.isInteger(r.bearing) || r.bearing < 0 || r.bearing >= 360)) return false;
  if (r.kind === "navigate") return r.when === "if_partial" && r.target === "last_opening" && r.count === 2;
  if (r.when === "if_partial") return r.kind === "explore" && r.count >= 1 && r.count <= 512
    && r.target.startsWith("seek:") && !!r.target.replace(/^seek:(?:surface:|underground:)?/, "").trim();
  const stock = r.count >= 1 && r.count <= 64;
  switch (r.kind) {
    case "hunt_entity": return r.when === "nearby" && r.target === "enderman" && r.count === 1;
    case "gather_wood": return stock && r.target === "logs";
    case "mine_stone": return stock && r.target === "stone";
    case "mine_ore": return stock && ["iron", "coal", "diamond"].includes(r.target);
    case "gather_flint": return stock && r.target === "flint";
    case "fill_water": return r.count === 1 && r.target === "water";
    case "gather_food": return r.when === "idle" && stock && r.target === "food";
    case "smelt": return r.when === "idle" && stock
      && ["raw_iron", "raw_gold", "raw_copper", "raw_meat", "sand"].includes(r.target);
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
    if (!validRule(raw)) return "Use a listed fieldWork rule, target and count. Use if_partial for bounded explore or navigate last_opening with count 2.";
    if (raw.when === "if_partial" && value.length !== 1) return "Submit if_partial alone, without repeating current permissions.";
    const { when, kind, target, count, bearing } = raw;
    if (rules.some(r => r.when === when && r.kind === kind && r.target === target && r.count === count))
      return "Remove duplicate fieldWork rules.";
    rules.push({ when, kind, target, count, ...(bearing != null ? { bearing } : {}) });
  }
  return rules;
}
