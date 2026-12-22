import { isDeepStrictEqual } from "node:util";
import type { Context, Message, Model, RawSseEvent } from "@oh-my-pi/pi-ai";
import * as AIError from "@oh-my-pi/pi-ai/error";
import {
  buildTransformedCodexRequestBody, createCodexProviderStreamError,
  openCodexCompactionEventStream, resolveCodexResponsesUrl,
} from "@oh-my-pi/pi-ai/providers/openai-codex-responses";
import { requestBodyText } from "@oh-my-pi/pi-ai/utils/request-body";
import { transportFetch } from "@oh-my-pi/pi-ai/utils/transport-fetch";
import {
  buildCompactionV2RequestFromBody, compactionUsesResponsesLite, shouldUseCompactionV2Streaming,
} from "@oh-my-pi/pi-agent-core/compaction/compaction-v2-streaming";
import { CODEX_BASE_URL, getCodexAccountId, OPENAI_HEADERS } from "@oh-my-pi/pi-catalog/wire/codex";
import { isRecord } from "@oh-my-pi/pi-utils";
import { CODEX_WIRE_VERSION } from "./catalog.ts";
import { accessFailure, conversationLimits, measureConversation } from "./conversation.ts";
import { assertSingleDispatchEnvironment } from "./inference.ts";
import { strictRecord } from "./native-tools.ts";
import { assertPrivateTransport } from "./privacy.ts";
import { compactedMessages, completeHistory, prefixEstimate, transportContext, validPayload } from "./replay.ts";
import type { SelectedAccountInferenceSession } from "./session.ts";
import { normalizeUsage, type InferenceUsage } from "./usage.ts";

type Session = SelectedAccountInferenceSession;
type CodexModel = Model<"openai-codex-responses">;

export interface CompactionResult {
  dispatched: boolean;
  usage: InferenceUsage;
  prefixEstimate?: number;
  httpStatus?: number;
  accessFailure?: "quota" | "authorization";
  refusal?: "unsupported" | "capacity" | "invalid_history" | "invalid_response" | "aborted" | "provider";
}

interface CompactionOptions {
  signal: AbortSignal;
  onFirstEvent?: () => void;
  hideThinkingSummary?: boolean;
}

interface Grant {
  model: CodexModel;
  accountId: string;
  check(): void;
  track<T>(operation: Promise<T>): Promise<T>;
}
const grants = new WeakMap<Session, Grant>();
const completed = new WeakMap<CompactionResult, {
  session: Session;
  messages: Message[];
  fingerprint: number | bigint;
  encrypted: string;
}>();

/** Only the manager can associate the authenticated descriptor and live grant. */
export function bindCompaction(session: Session, model: Model, accountId: string, check: () => void, track: Grant["track"]) {
  const remote = model.remoteCompaction;
  if (model.api !== "openai-codex-responses" || model.provider !== "openai-codex" || model.baseUrl !== CODEX_BASE_URL ||
      model.transport === "pi-native" || !accountId || !session.accountScope || !session.singleInferenceDispatch ||
      !remote?.enabled || remote.api !== model.api || remote.v2Endpoint || remote.streamingEndpoint ||
      (remote.model !== undefined && remote.model !== (model.requestModelId ?? model.id)) ||
      !shouldUseCompactionV2Streaming(model)) return;
  grants.set(session, { model: model as CodexModel, accountId, check, track });
}

export function supportsNativeCompaction(session: Session): boolean {
  return grants.has(session) && !session.signal.aborted && !compactionUsesResponsesLite(session.model);
}

function fingerprint(context: Context, length = context.messages.length) {
  return Bun.hash(JSON.stringify([context.systemPrompt, context.messages.slice(0, length)]));
}

function settled(session: Session, context: Context): boolean {
  if (!completeHistory(session, context) || context.messages.at(-1)?.role !== "toolResult") return false;
  const start = prefixEstimate(context) ? 1 : 0;
  for (let i = start; i < context.messages.length; i += 3) {
    if (context.messages[i]?.role !== "user" || context.messages[i + 1]?.role !== "assistant" ||
        context.messages[i + 2]?.role !== "toolResult") return false;
  }
  return true;
}

/** Never shorten, rewrite, or re-order a submitted exchange. Keep the
 * post-snapshot suffix intact, even if it arrived during compaction. */
export function rebaseCompaction(session: Session, result: CompactionResult, current: Context): Message[] | undefined {
  const proof = completed.get(result);
  if (!proof || result.refusal || proof.session !== session || !supportsNativeCompaction(session)) return;
  const cut = proof.messages.length;
  if (!settled(session, current) || proof.messages.some((m, i) => m !== current.messages[i]) ||
      fingerprint(current, cut) !== proof.fingerprint) return;
  try { grants.get(session)!.check(); }
  catch { return; }
  completed.delete(result);
  return compactedMessages(session, current, cut, proof.encrypted);
}

/**
 * Collect the authoritative native event stream. Also require an unambiguous
 * original frame for every parsed event: the SDK accepts duplicate JSON keys
 * and can discard a cut-off trailing frame. A hook alone cannot prove success.
 */
class CompactionProof {
  private frames = 0;
  private events = 0;
  private invalid = false;
  private terminal = false;
  private responseId?: string;
  private added?: Record<string, unknown>;
  private item?: Record<string, unknown>;

  constructor(private readonly session: Session) {}

  original(event: RawSseEvent) {
    if (!event.data || event.data === "[DONE]") return;
    this.frames++;
    try {
      const frame = strictRecord(event.data);
      if (event.event && frame.type !== event.event) this.invalid = true;
    } catch { this.invalid = true; }
  }

  accept(event: Record<string, unknown>, result: CompactionResult, onFirstEvent?: () => void) {
    if (++this.events === 1) onFirstEvent?.();
    const { type, item, response } = event;
    if (isRecord(response)) {
      if (response.usage != null) result.usage = normalizeUsage(response.usage);
      if (response.model !== undefined && response.model !== (this.session.model.requestModelId ?? this.session.model.id))
        this.invalid = true;
      if (this.session.thinkingLevel && isRecord(response.reasoning) && response.reasoning.effort !== undefined &&
          response.reasoning.effort !== this.session.thinkingLevel) this.invalid = true;
    }
    if (this.terminal || typeof type !== "string") this.invalid = true;
    if (type === "response.failed" || type === "error") throw createCodexProviderStreamError(event);
    if (type === "response.created") {
      if (this.responseId || !isRecord(response) || typeof response.id !== "string") this.invalid = true;
      else this.responseId = response.id;
    } else if (type === "response.output_item.added" || type === "response.output_item.done") {
      if (!isRecord(item) || item.type !== "compaction" || this.item ||
          (event.output_index !== undefined && event.output_index !== 0)) this.invalid = true;
      else if (type === "response.output_item.added") {
        if (this.added || (item.status !== undefined && item.status !== "in_progress")) this.invalid = true;
        this.added = item;
      } else {
        if ((this.added?.id != null && item.id !== this.added.id) ||
            (item.status !== undefined && item.status !== "completed")) this.invalid = true;
        this.item = item;
      }
    } else if (type === "response.compaction.compacting") {
      // Progress belongs to the single open item. It is never a completion.
      if (!this.added || this.item || event.output_index !== 0 ||
          (event.item_id !== undefined && this.added.id !== undefined && event.item_id !== this.added.id))
        this.invalid = true;
    } else if (type === "response.completed" || type === "response.done") {
      this.terminal = true;
      if (!this.item || !isRecord(response) || response.status !== "completed" || response.error != null ||
          response.incomplete_details != null || typeof response.id !== "string" || !response.id ||
          (this.responseId && this.responseId !== response.id) ||
          (response.output !== undefined && !isDeepStrictEqual(response.output, [this.item]))) this.invalid = true;
    } else if (type !== "response.in_progress" && type !== "response.metadata" && type !== "response.queued") {
      this.invalid = true;
    }
  }

  finish(): string | undefined {
    const encrypted = this.item?.encrypted_content;
    if (this.terminal && !this.invalid && this.frames === this.events &&
        typeof encrypted === "string" && encrypted.trim()) return encrypted;
  }
}

/** The SDK's higher-level compaction helper retries and may trim tool output.
 * Use its normal serializer and V2 event stream for one exact, standalone turn. */
export async function compactConversation(
  session: Session, context: Context, options: CompactionOptions,
): Promise<CompactionResult> {
  const result: CompactionResult = { dispatched: false, usage: { inconsistent: false } };
  const signal = AbortSignal.any([options.signal, session.signal]);
  const grant = grants.get(session);
  if (signal.aborted) return { ...result, refusal: "aborted" };
  if (!grant || !supportsNativeCompaction(session)) return { ...result, refusal: "unsupported" };
  if (!settled(session, context)) return { ...result, refusal: "invalid_history" };
  const snapshot = { ...context, messages: [...context.messages], tools: context.tools?.slice(),
    systemPrompt: context.systemPrompt?.slice() };
  return grant.track(dispatchCompaction(session, snapshot, grant, signal, options, result));
}

async function dispatchCompaction(
  session: Session, snapshot: Context, grant: Grant, signal: AbortSignal,
  options: CompactionOptions, result: CompactionResult,
): Promise<CompactionResult> {
  const original = fingerprint(snapshot);
  const { model, accountId, check } = grant;
  const limit = conversationLimits(session).inputCeiling;
  const proof = new CompactionProof(session);
  const guard = () => {
    signal.throwIfAborted();
    assertPrivateTransport();
    assertSingleDispatchEnvironment();
    check();
  };
  try {
    guard();
    if (measureConversation(snapshot, session) > limit) return { ...result, refusal: "capacity" };
    const controls = {
      signal, sessionId: session.sessionId, reasoning: session.thinkingLevel,
      reasoningSummary: options.hideThinkingSummary ? null : undefined,
      cacheRetention: "none", preferWebsockets: false, codexSseMaxAttempts: 1,
      responsesLite: false, codexAccessPrograms: false, dumpRefusals: false,
      codexCompaction: { operationId: crypto.randomUUID(), trigger: "auto", reason: "context_limit",
        phase: "standalone_turn", strategy: "prefix_compaction", implementation: "responses_compaction_v2" },
    } as const;
    const turn = await buildTransformedCodexRequestBody(model, transportContext(session, snapshot), controls);
    const request = buildCompactionV2RequestFromBody(model, turn, { sessionId: session.sessionId, retainedUserItems: [] });
    const key = await session.getApiKey(model)({ lastChance: false, error: undefined, signal });
    if (!key.apiKey || getCodexAccountId(key.apiKey) !== accountId)
      return { ...result, refusal: "provider", accessFailure: "authorization" };
    guard();
    const stream = await openCodexCompactionEventStream(model, {
      ...request.body, input: [...request.input, { type: "compaction_trigger" }], store: false, stream: true,
    }, {
      ...controls, apiKey: key.apiKey,
      onSseEvent: event => proof.original(event),
      fetch: transportFetch(model, async (input, init) => {
        guard();
        if (result.dispatched) throw new Error("Compaction replay refused");
        const headers = new Headers(init?.headers);
        const text = requestBodyText(init);
        const url = input instanceof Request ? input.url : input.toString();
        if (text && Buffer.byteLength(text) > limit) result.refusal = "capacity";
        else if (!text || url !== resolveCodexResponsesUrl(model.baseUrl) || init?.method !== "POST" ||
            headers.get(OPENAI_HEADERS.ACCOUNT_ID) !== accountId || !validPayload(session, snapshot, JSON.parse(text), true) ||
            original !== fingerprint(snapshot)) result.refusal = "invalid_history";
        if (result.refusal) throw new Error("Compaction request failed preflight");
        headers.set("version", CODEX_WIRE_VERSION);
        result.dispatched = true;
        const response = await globalThis.fetch(input, { ...init, headers, redirect: "manual" });
        result.httpStatus = response.status;
        if (signal.aborted) {
          await response.body?.cancel().catch(() => {});
          signal.throwIfAborted();
        }
        return response;
      }, guard),
    });
    for await (const event of stream) proof.accept(event, result, options.onFirstEvent);
    guard();
    const encrypted = proof.finish();
    if (!encrypted || !result.dispatched) return { ...result, refusal: "invalid_response" };
    if (original !== fingerprint(snapshot)) return { ...result, refusal: "invalid_history" };
    result.prefixEstimate = Buffer.byteLength(JSON.stringify({ type: "compaction", encrypted_content: encrypted }));
    if (result.prefixEstimate > limit) return { ...result, refusal: "capacity" };
    completed.set(result, { session, messages: snapshot.messages, fingerprint: original, encrypted });
    return result;
  } catch (error) {
    if (signal.aborted && !result.dispatched) return { ...result, refusal: "aborted" };
    const code = isRecord(error) && typeof error.code === "string" ? error.code : undefined;
    result.accessFailure = accessFailure({
      errorStatus: AIError.status(error) ?? result.httpStatus, errorClassificationMessage: code,
      errorMessage: error instanceof Error ? error.message : undefined,
    });
    result.refusal ??= signal.aborted ? "aborted" : "provider";
    return result;
  }
}
