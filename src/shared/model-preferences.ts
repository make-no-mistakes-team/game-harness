import { z } from "zod";
import { REASONING_LEVELS, SURVIVAL_AGENT_GOALS, SURVIVAL_AGENT_STRATEGIES } from "./goals.ts";

// A saved preference is not a grant. Launch still checks the current account.
const identity = z.string().regex(/^[a-z0-9][a-z0-9._-]{0,63}\/[A-Za-z0-9][A-Za-z0-9._:/-]{0,191}$/);
export const modelPreferences = z.strictObject({
  model: z.union([z.literal(""), identity]),
  reasoning: z.record(identity, z.enum(REASONING_LEVELS)),
  goal: z.enum(SURVIVAL_AGENT_GOALS).optional(),
  mode: z.enum(SURVIVAL_AGENT_STRATEGIES).optional(),
  useJev: z.boolean().optional(),
});
