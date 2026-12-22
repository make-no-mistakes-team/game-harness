import type { ContextLimits } from "./auth-types.ts";

/** Describe the launch limit, never an estimate of actual usage. */
export function contextLabel(limits: ContextLimits | undefined): string {
  if (!limits) return "Extended Context · Limit unknown";
  const tier = limits.source === "unknown" ? "Unknown window"
    : limits.source === "account_standard" || limits.accountMaximum === limits.accountStandard
      ? "Standard window" : "Maximum window";
  const budget = limits.inputCeiling > 0
    ? `Up to ${limits.inputCeiling.toLocaleString("en-US")} input tokens` : "No usable input budget";
  return `Extended Context · ${tier}${limits.conflict ? " (limits differ)" : ""} · ${budget}`;
}
