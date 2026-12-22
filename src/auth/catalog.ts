import { mapOpenAIReasoningEffort } from "@oh-my-pi/pi-ai/providers/openai-shared";
import { buildModel } from "@oh-my-pi/pi-catalog/build";
import { resolveMaxContextWindow } from "@oh-my-pi/pi-catalog/compat/context-window";
import { AmbiguousIdentityError } from "@oh-my-pi/pi-catalog/compat/taxonomy";
import { fetchCodexModels } from "@oh-my-pi/pi-catalog/discovery/codex";
import { STANDARD_EFFORTS, type Effort } from "@oh-my-pi/pi-catalog/effort";
import { getSupportedEfforts } from "@oh-my-pi/pi-catalog/model-thinking";
import { modelKind, type Model } from "@oh-my-pi/pi-catalog/types";
import { discoveryFetch, isRecord } from "@oh-my-pi/pi-catalog/utils";
import { CODEX_BASE_URL, applyCodexResidencyHeader } from "@oh-my-pi/pi-catalog/wire/codex";
import { survivalModelIdentity } from "../shared/goals.ts";
import type { ContextLimits } from "../shared/auth-types.ts";
import { assertPrivateTransport } from "./privacy.ts";

// The backend gates both the roster and Responses on the client version.
// Match the published @openai/codex release; pi-catalog 19.8.8 pins 0.172.0.
export const CODEX_WIRE_VERSION = "0.178.0";

export interface AccountModel {
  model: Model;
  limits: ContextLimits;
}

type AdvertisedCapacity = Pick<ContextLimits, "accountStandard" | "accountMaximum" | "effectivePercent">;

function numeric(value: unknown): number | undefined {
  return typeof value === "number" && Number.isFinite(value) ? value : undefined;
}

function positive(value: number | undefined | null): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0;
}

/** The SDK's extended descriptor and the account's safe dispatch bound are distinct. */
export function extendedAccountModel(model: Model, capacity: AdvertisedCapacity): AccountModel {
  const { accountStandard, accountMaximum, effectivePercent } = capacity;
  const sdkStandard = positive(model.contextWindow) ? model.contextWindow : 0;
  const sdkMaximum = resolveMaxContextWindow(model);
  const descriptor = Math.max(sdkStandard, positive(sdkMaximum) ? sdkMaximum : 0);
  const standard = positive(accountStandard) ? accountStandard : undefined;
  const maximum = positive(accountMaximum) && accountMaximum >= (standard ?? 0) ? accountMaximum : undefined;
  const percent = effectivePercent === undefined ? 100 :
    effectivePercent > 0 && effectivePercent <= 100 ? effectivePercent : 0;
  const source = maximum ? "account_maximum" : standard ? "account_standard" : "unknown";
  const conflict = (accountStandard !== undefined && accountStandard !== sdkStandard)
    || (accountMaximum !== undefined && (!maximum || maximum !== descriptor))
    || (maximum === undefined && descriptor > sdkStandard) || percent === 0;
  // The endpoint does not accept a generation cap. Treat the advertised
  // window as combined, reserve output (including reasoning) once, and
  // leave space for unmeasured server framing.
  const total = Math.min(descriptor, maximum ?? standard ?? 0);
  const outputReserve = positive(model.maxTokens) ? model.maxTokens : total;
  const overheadReserve = 16_000;
  const inputCeiling = Math.max(0, Math.floor(total * (percent / 100)) - outputReserve - overheadReserve);
  const limits: ContextLimits = Object.freeze({
    extendedContext: true, accountStandard, accountMaximum, effectivePercent,
    sdkStandard, sdkMaximum, descriptor, source, conflict, interpretation: "combined",
    outputReserve, overheadReserve, inputCeiling,
  });
  return { model: { ...model, contextWindow: descriptor }, limits };
}

/** Retain the exact advertised IDs and capabilities lost by SDK normalization. */
function advertisedModels(payload: unknown) {
  const rows = isRecord(payload) ? payload.models ?? payload.data : undefined;
  if (!Array.isArray(rows)) throw new Error("Missing Codex catalog");
  const advertised = new Map<string, { efforts: Effort[]; capacity: AdvertisedCapacity }>();
  let validId = false;
  for (const row of rows) {
    if (!isRecord(row)) continue;
    const id = row.slug ?? row.id;
    if (typeof id !== "string" || advertised.has(id)) continue;
    try {
      survivalModelIdentity({ provider: "openai-codex", modelId: id });
    } catch {
      continue;
    }
    validId = true;
    // supported_in_api is about API keys, not subscription entitlement.
    if (typeof row.visibility === "string" && /^(hide|hidden)$/i.test(row.visibility.trim())) continue;
    if (typeof row.kind === "string" && row.kind !== "chat") continue;
    if (row.supports_tools === false || row.supports_tool_calls === false || row.supportsTools === false) continue;
    if (Array.isArray(row.input_modalities) && !row.input_modalities.some(
      value => typeof value === "string" && value.trim().toLowerCase() === "text")) continue;
    const levels = row.supported_reasoning_levels;
    const efforts = Array.isArray(levels) ? STANDARD_EFFORTS.filter(effort =>
      levels.some(level => (isRecord(level) ? level.effort : level) === effort)) : [];
    advertised.set(id, { efforts, capacity: {
      accountStandard: numeric(row.context_window),
      accountMaximum: numeric(row.max_context_window),
      effectivePercent: numeric(row.effective_context_window_percent),
    } });
  }
  if (rows.length && !validId) throw new Error("Malformed Codex catalog");
  return advertised;
}

export async function discoverAccountModels(accessToken: string, accountId: string | undefined, signal: AbortSignal) {
  assertPrivateTransport();
  const fetch = discoveryFetch();
  const headers: Record<string, string> = {};
  applyCodexResidencyHeader(headers, accessToken);
  let advertised: ReturnType<typeof advertisedModels> | undefined;
  let paymentRequired = false;
  const result = await fetchCodexModels({
    accessToken, accountId, signal, headers, clientVersion: CODEX_WIRE_VERSION,
    // /models is the ChatGPT web roster, not a fallback for /codex/models.
    paths: ["/codex/models"],
    fetchFn: async (input, init) => {
      const response = await fetch(input, { ...init, redirect: "manual" });
      paymentRequired = response.status === 402;
      if (response.ok) advertised = advertisedModels(await response.clone().json());
      return response;
    },
  });
  if (paymentRequired) return { rejectedStatus: 402 } as const;
  if (result?.rejectedStatus) return { rejectedStatus: result.rejectedStatus };
  if (!result || !advertised) return null;

  const models = new Map<string, AccountModel>();
  for (const spec of result.models) {
    // The pinned SDK also invents a plain alias for certain worker slugs.
    // An alias not returned for this account must never become selectable.
    const row = advertised.get(spec.id);
    if (!row || models.has(spec.id)) continue;
    const { efforts } = row;
    if (efforts.length) {
      spec.reasoning = true;
      spec.thinking = { mode: "effort", efforts };
    }
    let model: Model<"openai-codex-responses">;
    try {
      model = buildModel(spec);
    } catch (error) {
      if (!(error instanceof AmbiguousIdentityError)) throw error;
      // A single ambiguous SDK classification must not discard sibling IDs.
      continue;
    }
    if (model.provider !== "openai-codex" || model.api !== "openai-codex-responses" ||
        model.baseUrl !== CODEX_BASE_URL || modelKind(model) !== "chat" ||
        !model.input.includes("text") || model.supportsTools === false) continue;
    // The SDK can infer a ladder or remap a tier. Offer only advertised
    // efforts it will send unchanged. Auto must not trigger its minimum tier.
    if (model.thinking) {
      const supported = getSupportedEfforts(model);
      const exact = efforts.filter(effort => supported.includes(effort) &&
        mapOpenAIReasoningEffort(model, model.compat, effort) === effort);
      model.thinking = exact.length ? { ...model.thinking, efforts: exact, requiresEffort: false } : undefined;
    }
    // Use the same versioned HTTP transport for every selected account session.
    model.preferWebsockets = false;
    models.set(model.id, extendedAccountModel(model, row.capacity));
  }
  return { models };
}
