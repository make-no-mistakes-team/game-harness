import { z } from "zod";
import { REASONING_LEVELS } from "./goals.ts";

// A saved preference is not a grant. Launch still checks the current account.
const identity = z.string().regex(/^[a-z0-9][a-z0-9._-]{0,63}\/[A-Za-z0-9][A-Za-z0-9._:/-]{0,191}$/);
export const modelPreferences = z.strictObject({
  model: z.union([z.literal(""), identity]),
  // Older desktops saved a model even when the user switched back to Player only.
  selectedForPlay: z.literal(true).optional(),
  reasoning: z.record(identity, z.enum(REASONING_LEVELS)),
});
