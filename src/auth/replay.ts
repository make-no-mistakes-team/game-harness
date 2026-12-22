import { isDeepStrictEqual } from "node:util";
import type { AssistantMessage, Context, Message, ToolCall } from "@oh-my-pi/pi-ai";
import { encodeResponsesToolResultOutput } from "@oh-my-pi/pi-ai/providers/openai-shared";
import { createOpenAIResponsesHistoryPayload, getOpenAIResponsesHistoryPayload, normalizeSystemPrompts,
  sanitizeOpenAIResponsesAssistantHistoryItemsForReplay } from "@oh-my-pi/pi-ai/utils";
import { isRecord } from "@oh-my-pi/pi-utils";
import { z } from "zod";
import { matchesNativeItem, matchesSdkCall, type NativeCall, type NativeResponse } from "./native-tools.ts";
import type { SelectedAccountInferenceSession } from "./session.ts";

type Session = SelectedAccountInferenceSession;

// Only an original, verified message can cross a turn boundary. No opaque
// provider items are copied into a journal or reused under another grant.
const verified = new WeakMap<AssistantMessage, {
  session: Session;
  call: NativeCall;
  fingerprint: number | bigint;
  at: number;
  origin?: symbol;
}>();

// A compacted prefix is a private capability. The marker contains no
// provider data. Its native item exists only in this session's volatile map.
const prefixes = new WeakMap<Message, {
  session: Session;
  item: { type: "compaction"; encrypted_content: string };
  instructions: string;
  origin: symbol;
  inherited: WeakMap<Message, number>;
  ids: Set<string>;
}>();

function prefix(context: Context) {
  return context.messages.length ? prefixes.get(context.messages[0]!) : undefined;
}

export function prefixEstimate(context: Context): number {
  const first = prefix(context);
  return first ? Buffer.byteLength(JSON.stringify(first.item)) : 0;
}

/** Materialize the native item only at the SDK boundary, after completeHistory. */
export function transportContext(session: Session, context: Context): Context {
  const first = prefix(context);
  if (!first) return context;
  if (first.session !== session || session.signal.aborted) throw new Error("Inactive conversation prefix");
  return { ...context, messages: [{
    role: "user", content: "", timestamp: context.messages[0]!.timestamp,
    providerPayload: createOpenAIResponsesHistoryPayload(session.model.provider, [first.item]),
  }, ...context.messages.slice(1)] };
}

/** Only rebase the already checked suffix. Keep the original chain valid
 * until the host decides to switch, without widening any other message. */
export function compactedMessages(
  session: Session, context: Context, cut: number, encrypted: string,
): Message[] {
  const marker: Message = Object.freeze({ role: "user", content: "", timestamp: Date.now() });
  const messages = [marker, ...context.messages.slice(cut)];
  const inherited = new WeakMap<Message, number>();
  messages.forEach((m, i) => { if (m.role === "assistant") inherited.set(m, i); });
  prefixes.set(marker, {
    session, item: { type: "compaction", encrypted_content: encrypted },
    instructions: JSON.stringify(context.systemPrompt ?? []), origin: Symbol(), inherited,
    ids: priorCallIds({ messages: context.messages.slice(0, cut) }),
  });
  return messages;
}

function priorCallIds(context: Context): Set<string> {
  const ids = new Set(prefix(context)?.ids);
  for (const msg of context.messages) {
    if (msg.role !== "assistant") continue;
    const call = verified.get(msg)?.call;
    if (call) ids.add(call.callId);
  }
  return ids;
}

// Keep explanations useful without copying a rejected value or an arbitrary
// unrecognized key into the event log or back into the model's prompt.
function describeIssue(schema: unknown, issue: z.core.$ZodIssue) {
  const keys = new Set<string>();
  JSON.stringify(schema, (name, value) => {
    if (name === "properties" && isRecord(value))
      for (const key of Object.keys(value)) keys.add(key);
    return value;
  });
  const path = issue.path.slice(0, 7).map(p => typeof p === "number" && p >= 0 && p < 1000 ? p
    : typeof p === "string" && keys.has(p) && /^[a-zA-Z0-9_]{1,48}$/.test(p) ? p : "?").join(".");
  const reason = issue.code === "too_big" ? "maximum " + issue.maximum
    : issue.code === "too_small" ? "minimum " + issue.minimum
    : issue.code === "invalid_type" ? "expected " + issue.expected
    : issue.code === "invalid_union" ? "choose one of the listed forms with all its required fields"
    : issue.code === "unrecognized_keys" ? "remove unlisted fields"
    : "use a listed value and format";
  return "Invalid " + (path || "arguments") + " (" + reason + ").";
}

/** Match terminal wire, SDK event, returned block and native replay before authorizing. */
export function authorizeCall(
  session: Session, context: Context, wire: NativeResponse, end: ToolCall[], message: AssistantMessage,
  onIssue?: (correction: string) => void,
): ToolCall | undefined {
  const { model } = session;
  const { call } = wire;
  const block = message.content.filter(b => b.type === "toolCall");
  if (!wire.valid || !call || message.responseId !== wire.responseId || message.stopReason !== "toolUse" ||
      message.provider !== model.provider || message.api !== model.api || message.model !== model.id ||
      message.inputTransformations?.length || block.length !== 1 || end.length !== 1 ||
      !matchesSdkCall(call, block[0]!) || !matchesSdkCall(call, end[0]!) || priorCallIds(context).has(call.callId)) return;
  const tool = context.tools?.find(t => t.name === call.name);
  if (!tool || !isRecord(tool.parameters)) return;
  const payload = getOpenAIResponsesHistoryPayload(message.providerPayload, model.provider);
  if (!payload?.dt || !isDeepStrictEqual(payload.items.map(i => i.type), wire.itemTypes)) return;
  const position = wire.itemTypes.indexOf("function_call");
  if (!matchesNativeItem(call, payload.items[position])) return;
  // The SDK's validation helper intentionally repairs arguments. Use the
  // declared JSON schema directly and accept only identity-preserving parses.
  const parsed = z.fromJSONSchema(tool.parameters).safeParse(call.arguments);
  if (!parsed.success) {
    if (parsed.error.issues[0]) onIssue?.(describeIssue(tool.parameters, parsed.error.issues[0]));
    return;
  }
  if (!isDeepStrictEqual(parsed.data, call.arguments)) return;
  const replay = sanitizeOpenAIResponsesAssistantHistoryItemsForReplay(payload.items, { keepItemStatus: true });
  if (!replay || replay.length !== payload.items.length || !matchesNativeItem(call, replay[position], true)) return;
  verified.set(message, { session, call, fingerprint: Bun.hash(JSON.stringify(message)),
    at: context.messages.length, origin: prefix(context)?.origin });
  return block[0];
}

/** The SDK repairs orphan results, silently drops duplicates and can insert
 * interruption output. Refuse all of those before entering the converter. */
export function completeHistory(session: Session, context: Context): boolean {
  const first = prefix(context);
  if (first && (first.session !== session || first.instructions !== JSON.stringify(context.systemPrompt ?? []))) return false;
  const ids = new Set(first?.ids);
  if (!context.tools?.length || new Set(context.tools.map(t => t.name)).size !== context.tools.length) return false;
  for (let i = first ? 1 : 0; i < context.messages.length; ++i) {
    const msg = context.messages[i]!;
    if (msg.role === "user" || msg.role === "developer") {
      if ("providerPayload" in msg || typeof msg.content !== "string" || !msg.content.trim()) return false;
      continue;
    }
    if (msg.role !== "assistant") return false;
    const active = verified.get(msg);
    if (!active || active.session !== session || active.fingerprint !== Bun.hash(JSON.stringify(msg))) return false;
    if (active.origin === first?.origin ? active.at !== i : first?.inherited.get(msg) !== i) return false;
    const { call } = active;
    const result = context.messages[++i];
    if (ids.has(call.callId) || result?.role !== "toolResult" || result.toolCallId !== call.id ||
        result.toolName !== call.name || result.prunedAt !== undefined || result.providerMetadata !== undefined ||
        !result.content.length || result.content.some(b => b.type !== "text" || !b.text)) return false;
    ids.add(call.callId);
  }
  return true;
}

/** Check the final serialized input, including pairing after the SDK's ID transform. */
export function validPayload(session: Session, context: Context, body: unknown, compaction = false): boolean {
  if (!isRecord(body) || body.model !== (session.model.requestModelId ?? session.model.id) ||
      body.stream !== true || body.store !== false || body.previous_response_id !== undefined ||
      body.prompt_cache_key !== undefined || body.tool_choice !== (compaction ? undefined : "required") ||
      (isRecord(body.reasoning) ? body.reasoning.effort : undefined) !== session.thinkingLevel ||
      !Array.isArray(body.tools) || !Array.isArray(body.input) ||
      !isDeepStrictEqual(body.tools.map(t => t.type === "function" ? t.name : undefined), context.tools?.map(t => t.name))) return false;
  // The pinned transformer moves base instructions to the first developer item.
  const developer = normalizeSystemPrompts(context.systemPrompt);
  if (body.instructions !== undefined) return false;
  const input = body.input;
  let i = 0;
  const textItem = (role: string, text: string) => {
    const item = input[i++];
    return item?.role === role && item.content?.length === 1 &&
      item.content[0]?.type === "input_text" && item.content[0]?.text === text;
  };
  if (developer.some(text => !textItem("developer", text))) return false;
  for (const msg of context.messages) {
    const compact = prefixes.get(msg);
    if (compact) {
      if (compact.session !== session || !isDeepStrictEqual(input[i++], compact.item)) return false;
    } else if (msg.role === "assistant") {
      const active = verified.get(msg);
      const payload = getOpenAIResponsesHistoryPayload(msg.providerPayload, session.model.provider);
      if (!active || !payload?.dt) return false;
      for (const original of payload.items) {
        const item = input[i++];
        if (item?.type !== original.type) return false;
        if (item.type === "function_call" && !matchesNativeItem(active.call, item, true)) return false;
      }
    } else if (msg.role === "toolResult") {
      const item = input[i++];
      if (item?.type !== "function_call_output" || item.call_id !== msg.toolCallId.split("|")[0] ||
          item.output !== encodeResponsesToolResultOutput(msg, session.model, false).output) return false;
    } else if (typeof msg.content !== "string" || !textItem(msg.role, msg.content)) return false;
  }
  if (compaction && !isDeepStrictEqual(input[i++], { type: "compaction_trigger" })) return false;
  return i === input.length;
}
