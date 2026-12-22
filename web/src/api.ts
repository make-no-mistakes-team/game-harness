import { z } from "zod";
import { MODEL_STOP_KINDS, REASONING_LEVELS, SURVIVAL_AGENT_GOALS, SURVIVAL_AGENT_STRATEGIES, SURVIVAL_AGENT_STRATEGY_OUTCOMES,
  type ReconnectRequest, type SurvivalAgentSnapshot, type SurvivalAgentStart, type SurvivalThoughts } from "../../src/shared/goals.ts";
import type { AuthState } from "../../src/shared/auth-types.ts";
import type { SurvivalReadiness, SurvivalReplay, SurvivalRun } from "../../src/shared/gui.ts";
import { modelPreferences } from "../../src/shared/model-preferences.ts";
import { planRevisionSchema } from "../../src/shared/plan.ts";
const nullableText = z.string().nullable();
const reasoning = z.enum(REASONING_LEVELS);
const auth: z.ZodType<AuthState> = z.object({
  status: z.enum([
    "signed_out",
    "authorizing",
    "discovering",
    "ready",
    "unavailable",
    "error",
  ]),
  authenticated: z.boolean(),
  provider: z.literal("openai-codex"),
  account_label: nullableText,
  models: z.array(
    z.object({
      id: z.string(),
      name: z.string(),
      provider: z.string(),
      context_window: z.number().nullable(),
      context_limits: z.object({
        extendedContext: z.literal(true),
        accountStandard: z.number().optional(),
        accountMaximum: z.number().optional(),
        effectivePercent: z.number().optional(),
        sdkStandard: z.number(),
        sdkMaximum: z.number().optional(),
        descriptor: z.number(),
        source: z.enum(["account_maximum", "account_standard", "unknown"]),
        conflict: z.boolean(),
        interpretation: z.literal("combined"),
        outputReserve: z.number(),
        overheadReserve: z.number(),
        inputCeiling: z.number().int().nonnegative(),
      }).optional(),
      reasoning_levels: z.array(reasoning).default([]),
      input_modalities: z.array(z.string()).optional(),
      capability_provenance: z.literal("discovered_sdk_descriptor_not_live_vision").optional(),
    }),
  ),
  login: z
    .object({
      id: z.string(),
      mode: z.enum(["browser", "device"]),
      url: nullableText,
      instructions: nullableText,
      prompt: z
        .object({
          label: z.string(),
          secret: z.boolean(),
          allow_empty: z.boolean(),
        })
        .nullable(),
    })
    .nullable(),
  error: nullableText,
});
export class ApiError extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly code: string,
  ) {
    super(message);
  }
}

let csrfToken: string | null = null;

async function request(
  path: string,
  body?: unknown,
  method?: "POST" | "DELETE",
  signal?: AbortSignal,
): Promise<unknown> {
  const controller = new AbortController();
  const deadline = window.setTimeout(() => controller.abort(), 90_000);
  try {
    if (body !== undefined && !csrfToken)
      throw new ApiError(
        "Local session is not connected. Reconnect before sending a command.",
        0,
        "session_missing",
      );
    const response = await fetch(path, {
      method: body === undefined ? "GET" : (method ?? "POST"),
      credentials: "same-origin",
      signal: signal
        ? AbortSignal.any([controller.signal, signal])
        : controller.signal,
      headers:
        body === undefined
          ? { Accept: "application/json" }
          : {
              Accept: "application/json",
              "Content-Type": "application/json",
              "X-CSRF-Token": csrfToken!,
            },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    let data: unknown;
    try {
      data = response.status === 204 ? null : await response.json();
    } catch {
      throw new ApiError(
        "The local service returned an unreadable response. Check the backend and reconnect.",
        response.status,
        "invalid_response",
      );
    }
    if (!response.ok) {
      const error = z
        .object({ error: z.object({ code: z.string(), message: z.string() }) })
        .safeParse(data);
      throw new ApiError(
        error.success
          ? error.data.error.message
          : `Local service request failed (HTTP ${response.status}).`,
        response.status,
        error.success ? error.data.error.code : "request_failed",
      );
    }
    return data;
  } catch (error) {
    if (error instanceof ApiError) throw error;
    throw new ApiError(
      controller.signal.aborted
        ? "The local service did not respond in time. Command outcome is unknown; reconnect to inspect state before trying again."
        : "Cannot reach the local GameHarness service. Check that the backend is running, then reconnect.",
      0,
      "service_unavailable",
    );
  } finally {
    window.clearTimeout(deadline);
  }
}

export async function openSession(): Promise<void> {
  const parsed = z
    .object({ csrf_token: z.string().min(1) })
    .safeParse(await request("/v1/session"));
  if (!parsed.success)
    throw new ApiError(
      "The local service returned an invalid session. Reconnect after checking the backend.",
      0,
      "invalid_session",
    );
  csrfToken = parsed.data.csrf_token;
}

export async function mutate(path: string, body: unknown = {}): Promise<void> {
  await request(path, body);
}

const modelStop = z.object({
  kind: z.enum(MODEL_STOP_KINDS), stage: z.enum(["saving", "saved", "failed"]),
  serverSaved: z.boolean(), reconnectable: z.boolean(), hasContext: z.boolean(),
});
const survivalAgentSnapshot: z.ZodType<SurvivalAgentSnapshot> = z.object({
  phase: z.enum(["idle", "starting", "playing", "stopping", "ended"]),
  goal: z.enum(SURVIVAL_AGENT_GOALS).nullable(),
  objective: z.string().max(500).optional(),
  strategy: z.literal("model").nullable(),
  model: z.string().min(1).nullable(),
  reasoning: reasoning.optional(),
  wikiEnabled: z.boolean().optional(),
  strategyOutcome: z.enum(SURVIVAL_AGENT_STRATEGY_OUTCOMES).nullable(),
  status: z.string(), won: z.boolean().nullable(), run: nullableText,
  elapsedMs: z.number().nonnegative(), health: z.number().nullable(), food: z.number().nullable(),
  deaths: z.number().int().nonnegative().nullable(),
  slots: z.array(z.object({ id: z.string(), count: z.number().int().positive() }).nullable()).nullable(),
  craftingSlots: z.array(z.object({ id: z.string(), count: z.number().int().positive() }).nullable()).length(5).nullable().optional(),
  thoughtCount: z.number().int().nonnegative(),
  result: nullableText.optional(), continuedFrom: nullableText.optional(), canContinue: z.boolean().optional(),
  modelStop: modelStop.optional(), reconnectFrom: z.string().optional(), reconnectContext: z.boolean().optional(),
  retryReconnect: z.object({ run: z.string(), hasContext: z.boolean(), wikiEnabled: z.boolean().optional() }).optional(),
  inventory: z.record(z.string(), z.number().nonnegative()).nullable().optional(),
});

const thought = z.object({ n: z.number().int(), atMs: z.number(), text: z.string(), source: z.enum(["summary", "rationale"]) });
const thoughts: z.ZodType<SurvivalThoughts> = z.object({
  items: z.array(thought),
  live: z.string().nullable(),
});
export async function fetchThoughts(run: string, after: number, signal: AbortSignal): Promise<SurvivalThoughts> {
  const query = new URLSearchParams({ run, after: String(after) });
  return thoughts.parse(await request(`/v1/survival-agent/thoughts?${query}`, undefined, undefined, signal));
}

const jevState = z.object({ connected: z.boolean(), source: z.enum(["environment", "file"]).nullable() });
export type JevState = z.infer<typeof jevState>;
export async function fetchJev(): Promise<JevState> { return jevState.parse(await request("/v1/jev")); }
export async function saveJev(key: string): Promise<JevState> { return jevState.parse(await request("/v1/jev", { key })); }
export async function removeJev(): Promise<JevState> { return jevState.parse(await request("/v1/jev/remove", {})); }

function survivalAgentResponse(value: unknown): SurvivalAgentSnapshot {
  const parsed = survivalAgentSnapshot.safeParse(value);
  if (!parsed.success)
    throw new ApiError("Player status could not be read. Reconnect before starting again.", 0, "invalid_agent");
  return parsed.data;
}

export async function fetchSurvivalAgent(signal: AbortSignal): Promise<SurvivalAgentSnapshot> {
  return survivalAgentResponse(await request("/v1/survival-agent", undefined, undefined, signal));
}

export async function startSurvivalAgent(input: SurvivalAgentStart): Promise<SurvivalAgentSnapshot> {
  return survivalAgentResponse(await request("/v1/survival-agent/start", input));
}

export async function reconnectSurvivalAgent(input: ReconnectRequest): Promise<SurvivalAgentSnapshot> {
  return survivalAgentResponse(await request("/v1/survival-agent/reconnect", input));
}

export async function stopSurvivalAgent(): Promise<SurvivalAgentSnapshot> {
  return survivalAgentResponse(await request("/v1/survival-agent/stop", {}));
}

export const launcherState = z.object({ auth, eulaAccepted: z.boolean(), preparing: z.boolean(), preparationError: nullableText,
  modelPreferences: modelPreferences.nullable().transform(saved => ({
    model: saved?.selectedForPlay ? saved.model : "",
    reasoning: saved?.reasoning ?? {},
  })) });
export async function fetchState() { return launcherState.parse(await request("/v1/state")); }

const run: z.ZodType<SurvivalRun> = z.object({
  run: z.string(), goal: z.enum(SURVIVAL_AGENT_GOALS), strategy: z.enum(SURVIVAL_AGENT_STRATEGIES),
  objective: z.string().max(500).optional(),
  completionReport: z.string().max(400).optional(),
  model: nullableText, startedAt: z.string(), durationMs: z.number().nonnegative().nullable(),
  reasoning: reasoning.optional(),
  wikiEnabled: z.boolean().optional(),
  deaths: z.number().int().nonnegative().nullable(), result: z.string(), won: z.boolean().nullable(),
  modelStop: modelStop.optional(),
  continuedFrom: nullableText, canContinue: z.boolean(), hasVideo: z.boolean(),
});
const readiness: z.ZodType<SurvivalReadiness> = z.object({
  checks: z.array(z.object({ id: z.string(), label: z.string(), ready: z.boolean() })), laneBusy: z.boolean(),
});
const replay: z.ZodType<SurvivalReplay> = z.object({
  run, thoughts: z.array(thought), videoOffsetMs: z.number().nullable(),
  timeline: z.array(z.object({
    atMs: z.number().nonnegative(), inventory: z.record(z.string(), z.number().nonnegative()).nullable(),
    slots: z.array(z.object({ id: z.string(), count: z.number().int().positive() }).nullable()).nullable(),
    health: z.number().nullable(), food: z.number().nullable(), deaths: z.number().int().nonnegative().nullable(),
    won: z.boolean().nullable(),
  })),
});
export async function fetchReadiness() { return readiness.parse(await request("/v1/readiness", undefined, undefined, AbortSignal.timeout(8000))); }
export async function fetchHistory(goal: SurvivalAgentStart["goal"] | "", before: string | null, signal: AbortSignal) {
  const query = new URLSearchParams();
  if (goal) query.set("goal", goal);
  if (before) query.set("before", before);
  return z.object({ items: z.array(run), next: nullableText }).parse(await request(`/v1/history?${query}`, undefined, undefined, signal));
}
export async function fetchReplay(id: string, signal: AbortSignal) {
  return replay.parse(await request(`/v1/history/${encodeURIComponent(id)}`, undefined, undefined, signal));
}
const planPage = z.object({ items: z.array(planRevisionSchema) });
export async function fetchPlan(id: string, after: number, signal: AbortSignal) {
  const items = [];
  for (;;) {
    const url = `/v1/history/${encodeURIComponent(id)}/plan?after=${after}`;
    const page = planPage.parse(await request(url, undefined, undefined, signal));
    items.push(...page.items);
    if (page.items.length < 128) return { items };
    const last = page.items.at(-1)!.seq;
    if (last <= after) throw new Error("Plan cursor did not advance.");
    after = last;
  }
}
