import type { z } from "zod";

type Issue = z.core.$ZodIssue;

// A union can wrap a single bad leaf in many mismatched forms. Only
// name that leaf when one form has a unique, localized error.
function locate(issue: Issue): { path: PropertyKey[]; issue: Issue } {
  if (issue.code === "invalid_union") {
    // The JSON Schema decoder wraps nullable unions and expands numeric
    // enums into nested literal alternatives. Keep the same explanation
    // as the original validator for both representations.
    const single = issue.errors.flatMap(group => group.length === 1 ? group : []);
    const values = single.flatMap(e => e.code === "invalid_value" && !e.path.length ? e.values : []);
    if (values.length && single.length === issue.errors.length && single.every(e => e.code === "invalid_value" && !e.path.length))
      return { path: issue.path, issue: { ...issue, code: "invalid_value", values } };
    const candidates = single.filter(e => (e.path.length || e.code === "invalid_union")
      && !(e.code === "invalid_value" && ["outcome", "when", "target", "by", "eye"].includes(String(e.path.at(-1)))));
    if (candidates.length === 1) {
      const nested = locate(candidates[0]!);
      return { path: [...issue.path, ...nested.path], issue: nested.issue };
    }
  }
  return { path: issue.path, issue };
}

function constraint(issue: Issue, field: string) {
  switch (issue.code) {
    case "too_big":
    case "too_small": {
      const bound = issue.code === "too_big" ? "maximum " + issue.maximum : "minimum " + issue.minimum;
      return bound + (issue.origin === "string" ? " characters" : issue.origin === "array" ? " entries" : "");
    }
    case "invalid_type":
      if (issue.expected === "int" || issue.expected === "number" && ["x", "y", "z", "stock", "gain", "blocks"].includes(field))
        return "expected an integer";
      return "expected " + issue.expected;
    case "invalid_format":
      if (["hunt", "attack", "item", "block", "pickup", "clear", "place"].includes(field))
        return "use a lowercase Minecraft ID without spaces";
      if (["label", "purpose", "landmark", "path"].includes(field)) return "use a nonblank short name";
      return "use the specified format";
    case "invalid_value": {
      const values = issue.values;
      const first = values[0];
      if (typeof first === "number" && values.every((v, i) => v === first + i))
        return values.length === 1 ? "expected " + first : "expected an integer from " + first + " to " + (first + values.length - 1);
      return "use a listed value";
    }
    case "invalid_union": return "choose one listed form with all its required fields";
    case "unrecognized_keys": return "remove unlisted fields";
    default: return "use the specified format";
  }
}

// Both the verified native response and the planner can reject a call.
// Only report schema keys, array offsets and constraints. Never expose an
// issue's message, input, unrecognized property names or rejected values.
export function describeToolIssue(schema: unknown, failure: Issue, root?: "observation") {
  const keys = new Set<string>();
  JSON.stringify(schema, (name, value) => {
    if (name === "properties" && value && typeof value === "object")
      for (const key of Object.keys(value)) keys.add(key);
    return value;
  });
  const { path, issue } = locate(failure);
  const parts = path.slice(0, 7).map(p => typeof p === "number" && Number.isSafeInteger(p) && p >= 0 && p < 1000 ? p
    : typeof p === "string" && keys.has(p) && /^[a-zA-Z0-9_]{1,48}$/.test(p) ? p : "?");
  if (root) parts.unshift(root);
  return "Invalid " + (parts.join(".") || "arguments") + " (" + constraint(issue, String(parts.at(-1))) + ").";
}
