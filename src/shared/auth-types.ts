import type { ReasoningLevel } from "./goals.ts";

/** Catalog capacities in tokens. No inference probe or entitlement is implied. */
export interface ContextLimits {
  readonly extendedContext: true;
  readonly accountStandard?: number;
  readonly accountMaximum?: number;
  readonly effectivePercent?: number;
  readonly sdkStandard: number;
  readonly sdkMaximum?: number;
  readonly descriptor: number;
  readonly source: "account_maximum" | "account_standard" | "unknown";
  readonly conflict: boolean;
  readonly interpretation: "combined";
  readonly outputReserve: number;
  readonly overheadReserve: number;
  readonly inputCeiling: number;
}

export interface ModelOption {
  id: string;
  name: string;
  provider: string;
  context_window: number | null;
  context_limits?: ContextLimits;
  reasoning_levels: readonly ReasoningLevel[];
  input_modalities?: readonly string[];
  capability_provenance?: "discovered_sdk_descriptor_not_live_vision";
}

export interface AuthState {
  status:
    | "signed_out"
    | "authorizing"
    | "discovering"
    | "ready"
    | "unavailable"
    | "error";
  authenticated: boolean;
  provider: "openai-codex";
  account_label: string | null;
  models: ModelOption[];
  login: null | {
    id: string;
    mode: "browser" | "device";
    url: string | null;
    instructions: string | null;
    prompt: null | { label: string; secret: boolean; allow_empty: boolean };
  };
  error: string | null;
}

