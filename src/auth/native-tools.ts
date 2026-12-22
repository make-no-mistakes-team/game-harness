import { isDeepStrictEqual } from "node:util";
import type { ToolCall } from "@oh-my-pi/pi-ai";
import { sanitizeCodexCallId } from "@oh-my-pi/pi-ai/providers/openai-codex/request-transformer";
import { encodeResponsesToolCallId } from "@oh-my-pi/pi-ai/providers/openai-shared";
import { isRecord, readSseEvents } from "@oh-my-pi/pi-utils";

type JsonRecord = Record<string, unknown>;
const MAX_ARGUMENT_BYTES = 64 * 1024;
const MAX_FRAME_BYTES = 4 * 1024 * 1024;

function requireValid(value: unknown): asserts value {
  if (!value) throw new Error("Untrusted provider exchange");
}

function exactInteger(part: string): boolean {
  const value = Number(part);
  if (!Number.isSafeInteger(value)) return false;
  // Accept 2.0 and 20e-1, while rejecting fractions that round to an
  // integer in binary64, including underflow to zero.
  const significant = (s: string) => s.replace(/[-.]/g, "").replace(/^0+|0+$/g, "");
  return significant(part.split(/[Ee]/, 1)[0]!) === significant(String(value));
}

/**
 * JSON.parse validates syntax but accepts duplicate keys. Walk its original
 * tokens too, comparing decoded keys at each depth, including escaped ones.
 * The gameplay protocol uses only bounded integers for numbers.
 */
export function strictRecord(text: unknown, argumentsOnly = false): JsonRecord {
  requireValid(typeof text === "string" && Buffer.byteLength(text) <= (argumentsOnly ? MAX_ARGUMENT_BYTES : MAX_FRAME_BYTES));
  const parsed: unknown = JSON.parse(text);
  requireValid(isRecord(parsed));
  const stack: Set<string>[] = [];
  for (const [part] of text.matchAll(/"(?:\\.|[^"\\])*"(?:\s*:)?|[{}\[\]]|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g)) {
    if (part === "{" || part === "[") {
      requireValid(stack.length < 48);
      stack.push(new Set());
    } else if (part === "}" || part === "]") {
      stack.pop();
    } else if (part.endsWith(":")) {
      const key: string = JSON.parse(part.slice(0, -1));
      const keys = stack.at(-1)!;
      requireValid(!keys.has(key));
      keys.add(key);
    } else if (argumentsOnly && part.startsWith('"')) {
      requireValid(!/\p{Cs}/u.test(JSON.parse(part)));
    } else if (argumentsOnly) {
      requireValid(exactInteger(part));
    }
  }
  return parsed;
}

export interface NativeCall {
  id: string;
  callId: string;
  itemId?: string;
  name: string;
  arguments: JsonRecord;
}

function identity(item: JsonRecord) {
  const { call_id: callId, id: itemId, name } = item;
  requireValid(item.type === "function_call" && item.namespace == null && item.encrypted_function_args == null);
  requireValid(typeof callId === "string" && callId === sanitizeCodexCallId(callId));
  requireValid(itemId === undefined || typeof itemId === "string" && /^[\w-]{1,256}$/.test(itemId));
  requireValid(typeof name === "string" && /^[\w-]{1,64}$/.test(name));
  return { id: encodeResponsesToolCallId(callId, itemId), callId, itemId, name };
}

/** Match the original item and the SDK's lossless callId|itemId representation. */
export function matchesSdkCall(call: NativeCall, sdk: ToolCall): boolean {
  return sdk.id === call.id && sdk.name === call.name && !sdk.namespace && !sdk.customWireName &&
    isDeepStrictEqual(sdk.arguments, call.arguments);
}

export function matchesNativeItem(call: NativeCall, item: unknown, transformed = false): boolean {
  if (!isRecord(item) || item.status !== "completed") return false;
  const other = identity(item);
  // The HTTP transformer intentionally removes item IDs, retaining call_id.
  return other.callId === call.callId && other.name === call.name &&
    (transformed ? other.itemId === undefined : other.itemId === call.itemId) &&
    isDeepStrictEqual(strictRecord(item.arguments, true), call.arguments);
}

export interface NativeResponse {
  call?: NativeCall;
  responseId?: string;
  usage?: unknown;
  itemTypes: string[];
  valid: boolean;
}

/**
 * Read a second branch of the exact HTTP stream. The SDK's diagnostic
 * observer can swallow errors, and its normal parser repairs arguments and
 * can promote an incomplete turn. Neither alone can authorize a call.
 */
export async function inspectResponse(
  body: ReadableStream<Uint8Array>, signal: AbortSignal, onFirstEvent?: () => void,
): Promise<NativeResponse> {
  const result: NativeResponse = { valid: false, itemTypes: [] };
  const ids = new Set<string>();
  const open = new Map<number, unknown>();
  let added: ReturnType<typeof identity> | undefined;
  let index = -1;
  let accumulated = "";
  let completedArgs: JsonRecord | undefined;
  let terminal = false;
  let invalid = false;
  let first = true;
  try {
    for await (const event of readSseEvents(body, signal)) {
      if (!event.data || event.data === "[DONE]") continue;
      if (first) { first = false; onFirstEvent?.(); }
      try {
        const frame = strictRecord(event.data);
        const { type, output_index: position, item, response } = frame;
        requireValid(typeof type === "string" && (!event.event || event.event === type));
        if (isRecord(response) && response.usage != null) result.usage = response.usage;
        requireValid(!terminal);
        if (type === "response.created") {
          requireValid(isRecord(response) && typeof response.id === "string" && !result.responseId);
          result.responseId = response.id;
        } else if (type === "response.output_item.added") {
          requireValid(isRecord(item) && position === result.itemTypes.length);
          requireValid(item.type === "function_call" || item.type === "message" || item.type === "reasoning");
          if (item.id !== undefined) {
            requireValid(typeof item.id === "string" && !ids.has(item.id));
            ids.add(item.id);
          }
          result.itemTypes.push(item.type);
          open.set(position, item.id);
          if (item.type === "function_call") {
            requireValid(!added && (item.status === undefined || item.status === "in_progress"));
            index = position;
            added = identity(item);
            requireValid(item.arguments === undefined || typeof item.arguments === "string");
            accumulated = item.arguments ?? "";
          }
        } else if (type === "response.function_call_arguments.delta" || type === "response.function_call_arguments.done") {
          requireValid(added && !result.call && !completedArgs && position === index && frame.item_id === added.itemId &&
            (frame.name === undefined || frame.name === added.name) &&
            (frame.call_id === undefined || frame.call_id === added.callId));
          if (type.endsWith(".delta")) {
            requireValid(typeof frame.delta === "string");
            accumulated += frame.delta;
            requireValid(accumulated.length <= MAX_ARGUMENT_BYTES);
          } else completedArgs = strictRecord(frame.arguments, true);
        } else if (type === "response.output_item.done") {
          requireValid(isRecord(item) && typeof position === "number" && open.has(position) &&
            item.id === open.get(position) && item.type === result.itemTypes[position]);
          open.delete(position);
          if (item.type === "function_call") {
            requireValid(added && position === index && !result.call && item.status === "completed" &&
              isDeepStrictEqual(identity(item), added));
            const args = strictRecord(item.arguments, true);
            if (accumulated) requireValid(isDeepStrictEqual(strictRecord(accumulated, true), args));
            if (completedArgs) requireValid(isDeepStrictEqual(completedArgs, args));
            result.call = { ...added, arguments: args };
          } else requireValid(item.status === undefined || item.status === "completed");
        } else if (type === "response.completed" || type === "response.done") {
          terminal = true;
          requireValid(isRecord(response) && response.status === "completed" && response.error == null &&
            response.incomplete_details == null && typeof response.id === "string" && response.id.length > 0 &&
            (!result.responseId || response.id === result.responseId) && open.size === 0 && result.call);
          result.responseId = response.id;
          if (response.output !== undefined) {
            requireValid(Array.isArray(response.output) && response.output.length === result.itemTypes.length &&
              response.output.every((entry, i) => isRecord(entry) && entry.type === result.itemTypes[i]));
            requireValid(matchesNativeItem(result.call, response.output[index]));
          }
        } else if (type === "error" || type === "response.failed" || type === "response.incomplete" ||
            type === "response.cancelled" || type.includes("refusal") || type.includes("call") || frame.error != null) {
          invalid = true;
        }
      } catch {
        // Continue to the end for usage and to drain the transport. Never
        // expose malformed values or the parser's source-bearing exception.
        invalid = true;
      }
    }
    result.valid = terminal && !invalid && !signal.aborted;
  } catch {
    result.valid = false;
  }
  return result;
}
