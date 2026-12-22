import type { AssistantMessage, Context, SimpleStreamOptions, ToolCall } from "@oh-my-pi/pi-ai";
import * as AIError from "@oh-my-pi/pi-ai/error";
import { resolveCodexResponsesUrl } from "@oh-my-pi/pi-ai/providers/openai-codex-responses";
import { requestBodyText } from "@oh-my-pi/pi-ai/utils/request-body";
import { Tokenizer } from "@oh-my-pi/pi-agent-core/tokenizer";
import type { ContextLimits } from "../shared/auth-types.ts";
import { CODEX_WIRE_VERSION } from "./catalog.ts";
import { inspectResponse, type NativeResponse } from "./native-tools.ts";
import { authorizeCall, completeHistory, prefixEstimate, transportContext, validPayload } from "./replay.ts";
import type { SelectedAccountInferenceSession } from "./session.ts";
import { normalizeUsage, type InferenceUsage } from "./usage.ts";

export type { InferenceUsage } from "./usage.ts";
type Session = SelectedAccountInferenceSession;

interface ConversationOptions {
  signal: AbortSignal;
  hideThinkingSummary?: boolean;
  onFirstEvent?: () => void;
  onThinking?: (delta: string) => void;
}

interface InferenceMetadata {
  dispatched: boolean;
  callCount: number;
  correction?: string;
  usage: InferenceUsage;
  category?: "missing_tool" | "unexpected_tool" | "invalid_arguments";
  accessFailure?: "quota" | "authorization";
}

/** message is volatile. Only call is eligible for the host's semantic checks. */
export type ConversationResult = InferenceMetadata & (
  | { message?: undefined; call?: undefined; refusal: "capacity" | "invalid_history" }
  | { message: AssistantMessage; call?: undefined; refusal: "invalid_tool" | "provider" | "aborted" }
  | { message: AssistantMessage; call: ToolCall; refusal?: undefined }
);

export function conversationLimits(session: Session): ContextLimits {
  if (session.contextLimits) return session.contextLimits;
  // An offline fixture has no authenticated catalog and no native history.
  const capacity = session.model.provider === "fixture" ? session.model.contextWindow ?? 128_000 : 0;
  return {
    extendedContext: true, sdkStandard: capacity, descriptor: capacity, source: "unknown",
    interpretation: "combined", conflict: false, outputReserve: 0, overheadReserve: 0, inputCeiling: capacity,
  };
}

/** Soft estimate including schemas, framing and retained native reasoning.
 * The hard check also bounds the actual (decompressed) wire bytes. */
export function measureConversation(context: Context, session?: Session): number {
  const tokenizer = new Tokenizer(session?.model);
  const count = (value: unknown) => tokenizer.countTokens(JSON.stringify(value), "strict");
  let tokens = 256 + count([context.systemPrompt, context.tools]) + prefixEstimate(context);
  for (const msg of context.messages) {
    tokens += 32;
    if (msg.role !== "assistant") {
      tokens += count(msg.content);
    } else {
      const output = msg.usage?.output;
      const replay = msg.providerPayload;
      // When the provider withholds usage, allow up to a token per
      // serialized byte of the native payload, including opaque items.
      tokens += Math.max(count(msg.content.filter(b => b.type === "toolCall" || b.type === "text")),
        output && Number.isSafeInteger(output) ? output : Buffer.byteLength(JSON.stringify(replay ?? msg.content)));
    }
  }
  return Math.ceil(tokens * 1.1);
}

export function accessFailure(message: Pick<AssistantMessage, "errorStatus" | "errorClassificationMessage" | "errorMessage">):
    InferenceMetadata["accessFailure"] {
  const status = message.errorStatus;
  const text = [message.errorClassificationMessage, message.errorMessage].filter(Boolean).join(" ");
  if (AIError.isUsageLimitOutcome(status, text)) return "quota";
  if (status === 401 || status === 402 || status === 403 || AIError.isOAuthExpiry(text) ||
      AIError.isAccountPolicyError(text) ||
      /\b(?:invalid_api_key|Credential unavailable|OAuth authorization|OAuth account cannot authorize)\b/i.test(text))
    return "authorization";
}

export async function inferConversation(
  session: Session, context: Context, options: ConversationOptions,
): Promise<ConversationResult> {
  const { model, streamFn } = session;
  const limits = conversationLimits(session);
  const native = model.provider === "openai-codex" && model.api === "openai-codex-responses";
  const meta: InferenceMetadata = { dispatched: false, callCount: 0, usage: { inconsistent: false } };
  if (!streamFn || (!native && model.provider !== "fixture") ||
      (native && (!session.singleInferenceDispatch || !completeHistory(session, context)))) {
    return { ...meta, refusal: "invalid_history" };
  }
  if (limits.inputCeiling <= 0 || measureConversation(context, session) > limits.inputCeiling)
    return { ...meta, refusal: "capacity" };

  const signal = AbortSignal.any([options.signal, session.signal]);
  const observer = new AbortController();
  const observed = AbortSignal.any([signal, observer.signal]);
  let proof: Promise<NativeResponse> | undefined;
  let refused: "capacity" | "invalid_history" | undefined;
  const inspectFetch: NonNullable<SimpleStreamOptions["fetch"]> = async (input, init) => {
    const text = requestBodyText(init);
    const url = input instanceof Request ? input.url : input.toString();
    if (text && Buffer.byteLength(text) > limits.inputCeiling) refused = "capacity";
    else if (!text || url !== resolveCodexResponsesUrl(model.baseUrl) || init?.method !== "POST" ||
        new Headers(init.headers).get("version") !== CODEX_WIRE_VERSION ||
        !validPayload(session, context, JSON.parse(text))) refused = "invalid_history";
    if (refused) throw new Error("Provider request failed preflight");
    signal.throwIfAborted();
    meta.dispatched = true;
    const response = await globalThis.fetch(input, init);
    if (signal.aborted) {
      await response.body?.cancel().catch(() => {});
      signal.throwIfAborted();
    }
    if (response.ok && response.body) {
      const [sdk, wire] = response.body.tee();
      // The proof reader may see the first frame just before the SDK has
      // acquired its reader. Revocation in that gap must release both tees.
      signal.addEventListener("abort", () => {
        if (!sdk.locked) void sdk.cancel().catch(() => {});
        if (!wire.locked) void wire.cancel().catch(() => {});
      }, { once: true, signal: observer.signal });
      proof = inspectResponse(wire, observed, options.onFirstEvent);
      return new Response(sdk, { status: response.status, headers: response.headers });
    }
    return response;
  };

  const end: ToolCall[] = [];
  let thinking = false;
  let first = true;
  try {
    const stream = await streamFn(model, transportContext(session, context), {
      apiKey: session.getApiKey(model), sessionId: session.sessionId, signal,
      reasoning: session.thinkingLevel, hideThinkingSummary: options.hideThinkingSummary,
      toolChoice: "required", cacheRetention: "none", fetch: native ? inspectFetch : undefined,
    });
    if (!native) meta.dispatched = true;
    for await (const event of stream) {
      if (!native && first) { first = false; options.onFirstEvent?.(); }
      if (event.type === "toolcall_end") end.push(event.toolCall);
      if (event.type === "thinking_start" && thinking) options.onThinking?.("\n\n");
      if (event.type === "thinking_delta") {
        thinking = true;
        options.onThinking?.(event.delta);
      }
    }
    const message = await stream.result();
    if (refused) return { ...meta, refusal: refused };
    const wire = await proof;
    const calls = message.content.filter(b => b.type === "toolCall");
    meta.callCount = calls.length;
    meta.usage = normalizeUsage(wire?.usage, message.stopReason === "toolUse" ? message.usage : undefined);
    if (message.stopReason === "error") meta.accessFailure = accessFailure(message);
    if (signal.aborted || message.stopReason === "aborted") return { ...meta, message, refusal: "aborted" };
    if (message.stopReason === "error") return { ...meta, message, refusal: "provider" };

    const offered = calls.length === 1 && context.tools?.some(t => t.name === calls[0]?.name);
    if (offered) {
      if (!native) return { ...meta, message, call: calls[0]! };
      try {
        const call = wire && authorizeCall(session, context, wire, end, message, value => { meta.correction = value; });
        if (call) return { ...meta, message, call };
      } catch {
        // A parser can include the rejected tool or raw value in an error.
      }
    }
    const category = !calls.length ? "missing_tool" : offered ? "invalid_arguments" : "unexpected_tool";
    return { ...meta, message, category, refusal: "invalid_tool" };
  } finally {
    observer.abort();
    await proof;
  }
}
