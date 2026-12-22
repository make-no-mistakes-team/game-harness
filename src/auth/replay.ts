import { isDeepStrictEqual } from "node:util";
import type { AssistantMessage, Context, ToolCall } from "@oh-my-pi/pi-ai";
import { encodeResponsesToolResultOutput } from "@oh-my-pi/pi-ai/providers/openai-shared";
import { getOpenAIResponsesHistoryPayload, normalizeSystemPrompts,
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
}>();

function priorCallIds(context: Context): Set<string> {
  const ids = new Set<string>();
  for (const msg of context.messages) {
    if (msg.role !== "assistant") continue;
    const call = verified.get(msg)?.call;
    if (call) ids.add(call.callId);
  }
  return ids;
}

/** Match terminal wire, SDK event, returned block and native replay before authorizing. */
export function authorizeCall(
  session: Session, context: Context, wire: NativeResponse, end: ToolCall[], message: AssistantMessage,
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
  if (!parsed.success || !isDeepStrictEqual(parsed.data, call.arguments)) return;
  const replay = sanitizeOpenAIResponsesAssistantHistoryItemsForReplay(payload.items, { keepItemStatus: true });
  if (!replay || replay.length !== payload.items.length || !matchesNativeItem(call, replay[position], true)) return;
  verified.set(message, { session, call, fingerprint: Bun.hash(JSON.stringify(message)), at: context.messages.length });
  return block[0];
}

/** The SDK repairs orphan results, silently drops duplicates and can insert
 * interruption output. Refuse all of those before entering the converter. */
export function completeHistory(session: Session, context: Context): boolean {
  const ids = new Set<string>();
  if (!context.tools?.length || new Set(context.tools.map(t => t.name)).size !== context.tools.length) return false;
  for (let i = 0; i < context.messages.length; ++i) {
    const msg = context.messages[i]!;
    if (msg.role === "user" || msg.role === "developer") {
      if ("providerPayload" in msg || typeof msg.content !== "string" || !msg.content.trim()) return false;
      continue;
    }
    if (msg.role !== "assistant") return false;
    const active = verified.get(msg);
    if (!active || active.session !== session || i !== active.at || active.fingerprint !== Bun.hash(JSON.stringify(msg))) return false;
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
export function validPayload(session: Session, context: Context, body: unknown): boolean {
  if (!isRecord(body) || body.model !== (session.model.requestModelId ?? session.model.id) ||
      body.stream !== true || body.store !== false || body.previous_response_id !== undefined ||
      body.prompt_cache_key !== undefined || body.tool_choice !== "required" ||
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
    if (msg.role === "assistant") {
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
  return i === input.length;
}
