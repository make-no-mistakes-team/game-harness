import type { ContextMaintenance } from "./maintenance.ts";
import type { AssistantMessage, Context, Message, Tool, ToolCall } from "@oh-my-pi/pi-ai";
import type { SelectedAccountInferenceSession } from "../auth/session.ts";
import { conversationLimits, measureConversation, type InferenceUsage } from "../auth/conversation.ts";

export interface Basis { life: number; visit?: number; dimension: string; tick: number }
type Entry = { at: Basis; proposal: string; disposition: string };
export interface PreparedTurn {
  at: Basis;
  context: Context;
  span: number;
  estimated: number;
  handoff?: string;
}
export interface Exchange {
  turn: PreparedTurn;
  message: AssistantMessage;
  call: ToolCall;
}
function scope({life, visit, dimension}: Basis) {
  return JSON.stringify([life, visit, dimension]);
}

// Conversation spans are volatile and session-local. A span is always a prefix
// of complete, validated exchanges. No past assistant items are ever edited.
export class Conversation {
  private scope = "";
  private messages: Message[] = [];
  private span = 0;
  private history: Entry[] = [];
  private intent?: { at: Basis; notes: string };
  private handoff = "start";
  private unapplied?: "invalid" | "stale" | "refused";
  private readonly workingBudget: number;
  get budget() { return this.workingBudget; }
  private readonly ceiling: number;
  private previousTokens = 0;
  private growth = 8_000;
  constructor(private session: SelectedAccountInferenceSession, private instructions: string, initialBudget?: number,
              private maintenance?: ContextMaintenance) {
    this.ceiling = conversationLimits(session).inputCeiling;
    this.workingBudget = Math.min(this.ceiling, initialBudget ?? this.ceiling);
  }

  private reopen(reason: string) {
    this.maintenance?.invalidate();
    this.previousTokens = 0;
    this.messages = [];
    this.span++;
    this.handoff = reason;
    this.unapplied = undefined;
  }

  prepare({tick, life, visit, dimension}: Basis, live: string, tools: Tool[]): PreparedTurn {
    const at = {tick, life, visit, dimension};
    const next = scope(at);
    if (next !== this.scope) {
      this.reopen(this.scope ? "visit" : "start");
      this.scope = next;
    }
    if (this.unapplied)
      live = "The last proposed change was " + this.unapplied + " and gave no authority. Check current work.\n" + live;
    const build = (historical: Message[], summary = ""): Context => {
      const request: Message = { role: "user", timestamp: Date.now(), content: summary + live };
      return { systemPrompt: [this.instructions], messages: [...historical, request], tools };
    };
    let handoff = this.messages.length ? undefined : this.handoff;
    let context = build(this.messages, this.messages.length ? "" : this.brief());
    let estimated = measureConversation(context, this.session);
    if (this.messages.length && estimated > this.workingBudget) {
      // The speculative response has no authority until its exact prefix
      // matches. Preserve every later observation, decision and tool receipt.
      const span = this.span;
      const retained = this.maintenance?.take(span, { ...context, messages: this.messages });
      const compressed = retained && build(retained, this.intent
        ? "Current intent (historical model note): " + JSON.stringify(this.intent) + "\n" : "");
      const size = compressed ? measureConversation(compressed, this.session) : Infinity;
      if (retained && compressed && size < this.workingBudget * .9) {
        this.span++;
        this.messages = retained;
        this.previousTokens = 0;
        context = compressed;
        handoff = "native";
        estimated = size;
      } else {
        this.reopen("budget");
        handoff = "budget";
        context = build([], this.brief());
        estimated = measureConversation(context, this.session);
      }
      this.maintenance?.committed(span, handoff === "native");
    }
    return { at, context, span: this.span, estimated, handoff };
  }

  private brief() {
    if (!this.history.length) return "";
    const recent: Entry[] = [];
    let left = Math.min(7_500, Math.floor(this.ceiling * .10));
    for (let i = this.history.length - 1; i >= 0; i--) {
      const entry = this.history[i]!;
      left -= Math.ceil(JSON.stringify(entry).length / 2);
      if (left < 0) break;
      recent.unshift(entry);
    }
    return "Conversation handoff. Historical observations and decisions are fallible. Recheck live stock and current authority.\n"
      + JSON.stringify({ intent: this.intent, recent, omitted: this.history.length - recent.length }) + "\n\n";
  }

  private retain({turn, message, call}: Exchange, result: object) {
    if (turn.span !== this.span || this.scope !== scope(turn.at) || turn.context.messages.length !== this.messages.length + 1)
      throw new Error("Cannot append an exchange to a different conversation.");
    if (!call.id || message.role !== "assistant") {
      this.reopen("portable");
      return;
    }
    this.unapplied = undefined;
    // Preserve the very same verified SDK object including its native payload.
    this.messages = [...turn.context.messages, message, {
      role: "toolResult", toolCallId: call.id, toolName: call.name,
      content: [{type: "text", text: JSON.stringify(result)}], isError: false, timestamp: Date.now(),
    }];
    if (this.maintenance) {
      const snapshot: Context = { ...turn.context, messages: this.messages };
      const estimate = measureConversation(snapshot, this.session);
      if (this.previousTokens) this.growth = Math.floor((this.growth + Math.max(0, estimate - this.previousTokens)) / 2);
      this.previousTokens = estimate;
      this.maintenance.consider(this.span, snapshot, estimate, this.workingBudget, this.growth);
    }
  }

  // Publication alone never commits a decision or its notes. Failed proposals
  // are recorded without their untrusted arguments, including notebook text.
  decided(exchange: Exchange, notes: string, summary: string, accepted: boolean, result: object) {
    const {at} = exchange.turn;
    if (accepted && notes.trim()) this.intent = { at, notes };
    this.history.push({ at, proposal: accepted ? summary : "refused", disposition: JSON.stringify(result) });
    if (this.history.length > 128) this.history.shift();
    if (accepted) this.retain(exchange, result);
    else this.recover("refused");
  }

  recover(reason: "provider" | "stale" | "invalid" | "capacity" | "refused") {
    // The failed exchange was never appended. A late reply or a bad field
    // cannot invalidate earlier settled exchanges in this visit.
    if (reason === "invalid" || reason === "stale" || reason === "refused") {
      this.unapplied = reason;
      return;
    }
    this.reopen(reason);
  }

  close() {
    this.maintenance?.invalidate();
    this.messages = [];
    this.history = [];
    this.intent = undefined;
  }
}

// Missing counters stay unknown. Count coverage even for rejected, invalid
// and cancelled requests. A previously observed size is not a provider limit.
export class UsageTotals {
  private fields: Partial<Record<Exclude<keyof InferenceUsage, "inconsistent">, {reported: number; sum: number}>> = {};
  private inconsistent = 0;
  private dispatched = 0;
  private maximum = 0;
  add(usage: InferenceUsage, dispatched: boolean, acceptedByProvider: boolean) {
    if (dispatched) this.dispatched++;
    if (usage.inconsistent) this.inconsistent++;
    for (const [k,v] of Object.entries(usage)) if (typeof v === "number" && Number.isSafeInteger(v) && v >= 0) {
      const field = this.fields[k as keyof typeof this.fields] ??= {reported: 0, sum: 0};
      field.reported++;
      field.sum += v;
    }
    if (acceptedByProvider && !usage.inconsistent && usage.input !== undefined)
      this.maximum = Math.max(this.maximum, usage.input);
  }
  summary() {
    return { dispatched: this.dispatched, fields: structuredClone(this.fields),
      inconsistent: this.inconsistent, observedInputHighWater: this.maximum || null };
  }
}
