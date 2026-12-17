import { mapOpenAIReasoningEffort } from "@oh-my-pi/pi-ai/providers/openai-shared";
import { buildModel } from "@oh-my-pi/pi-catalog/build";
import { AmbiguousIdentityError } from "@oh-my-pi/pi-catalog/compat/taxonomy";
import { fetchCodexModels } from "@oh-my-pi/pi-catalog/discovery/codex";
import { THINKING_EFFORTS, type Effort } from "@oh-my-pi/pi-catalog/effort";
import { getSupportedEfforts } from "@oh-my-pi/pi-catalog/model-thinking";
import { modelKind, type Model } from "@oh-my-pi/pi-catalog/types";
import { discoveryFetch, isRecord } from "@oh-my-pi/pi-catalog/utils";
import { CODEX_BASE_URL, applyCodexResidencyHeader } from "@oh-my-pi/pi-catalog/wire/codex";
import { survivalModelIdentity } from "../shared/goals.ts";

// The backend gates both the roster and Responses on the client version.
// Match the published @openai/codex release; pi-catalog 18.12.3 pins 0.159.0.
export const CODEX_WIRE_VERSION = "0.178.0";

/** Retain the exact advertised IDs and capabilities lost by SDK normalization. */
function advertisedModels(payload: unknown) {
  const rows = isRecord(payload) ? payload.models ?? payload.data : undefined;
  if (!Array.isArray(rows)) throw new Error("Missing Codex catalog");
  const advertised = new Map<string, Effort[]>();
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
    const efforts = Array.isArray(levels) ? THINKING_EFFORTS.filter(effort =>
      levels.some(level => (isRecord(level) ? level.effort : level) === effort)) : [];
    advertised.set(id, efforts);
  }
  if (rows.length && !validId) throw new Error("Malformed Codex catalog");
  return advertised;
}

export async function discoverAccountModels(accessToken: string, accountId: string | undefined, signal: AbortSignal) {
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

  const models = new Map<string, Model>();
  for (const spec of result.models) {
    // The pinned SDK also invents a plain alias for certain worker slugs.
    // An alias not returned for this account must never become selectable.
    const efforts = advertised.get(spec.id);
    if (!efforts || models.has(spec.id)) continue;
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
    models.set(model.id, model);
  }
  return { models };
}
