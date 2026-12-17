import { z } from "zod";

const id = z.string().regex(/^[a-zA-Z0-9_-]{1,80}$/);
const node = z.strictObject({
  id, parentId: id.nullable(), kind: z.enum(["stage", "step"]),
  label: z.string().trim().min(1).max(100).regex(/^[^\p{Cc}]+$/u),
  status: z.enum(["planned", "active", "completed", "blocked", "cancelled"]),
});

// A revision is a bounded, parent-first snapshot. Never deserialize arbitrary
// provider objects, dangling edges, duplicate identifiers or recursive graphs.
export const planRevisionSchema = z.strictObject({
  seq: z.int().positive(), atMs: z.int().nonnegative(), life: z.int().positive(),
  nodes: z.array(node).max(96),
}).refine(({ nodes }) => {
  const depths = new Map<string, number>();
  for (const n of nodes) {
    const depth = n.parentId === null ? 0 : (depths.get(n.parentId) ?? Infinity) + 1;
    if (depth > 4 || depths.has(n.id)) return false;
    depths.set(n.id, n.kind === "stage" ? depth : Infinity);
  }
  return true;
});

export type PlanRevision = z.infer<typeof planRevisionSchema>;
export type PlanNode = z.infer<typeof node>;
