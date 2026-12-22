import { expect, test } from "bun:test";
import type { ContextLimits } from "../../src/shared/auth-types.ts";
import { contextLabel } from "../../src/shared/model-context.ts";
import { launcherState } from "./api.ts";

const provider = "openai-codex", id = "fixture";
const model = `${provider}/${id}`;
const reasoning = { [model]: "high" } as const;
function state(modelPreferences: unknown, context_limits?: ContextLimits) {
  return launcherState.parse({
    auth: { status: "ready", authenticated: true, provider, account_label: null, login: null, error: null,
      models: [{ id, name: "Fixture", provider, reasoning_levels: ["high"], context_window: 500_000, context_limits }] },
    eulaAccepted: false, preparing: false, preparationError: null, modelPreferences,
  });
}

test("the launcher restores effort but waits for a new selection after upgrading from Player only", () => {
  expect(state(null).modelPreferences).toEqual({ model: "", reasoning: {} });
  expect(state({ model, reasoning }).modelPreferences).toEqual({ model: "", reasoning });
  expect(state({ model, reasoning, selectedForPlay: true }).modelPreferences).toEqual({ model, reasoning });
  expect(state({ model: "", reasoning, selectedForPlay: true }).modelPreferences).toEqual({ model: "", reasoning });
});

test("the launcher reports the account input limit independently of the model descriptor", () => {
  const label = (limits?: ContextLimits) => contextLabel(state(null, limits).auth.models[0]!.context_limits);
  const standard: ContextLimits = { extendedContext: true, source: "account_standard", accountStandard: 128_000,
    sdkStandard: 128_000, descriptor: 128_000, interpretation: "combined", conflict: false,
    outputReserve: 32_000, overheadReserve: 16_000, inputCeiling: 80_000 };
  expect(label()).toContain("Limit unknown");
  expect(label(standard)).toBe("Extended Context · Standard window · Up to 80,000 input tokens");
  expect(label({ ...standard, source: "account_maximum", accountMaximum: 450_000, sdkMaximum: 500_000,
    descriptor: 500_000, inputCeiling: 402_000, conflict: true }))
    .toBe("Extended Context · Maximum window (limits differ) · Up to 402,000 input tokens");
  expect(label({ ...standard, source: "unknown", accountStandard: undefined, inputCeiling: 0 }))
    .toContain("No usable input budget");
});
