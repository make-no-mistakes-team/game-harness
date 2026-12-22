import type { ContextMaintenance } from "./maintenance.ts";
import { z } from "zod";
import type { AssistantMessage, Context, Message, Tool, ToolCall } from "@oh-my-pi/pi-ai";
import type { SelectedAccountInferenceSession } from "../auth/session.ts";
import { conversationLimits, measureConversation, type InferenceUsage } from "../auth/conversation.ts";
import type { Plan } from "./outcomes.ts";

export interface Basis { life: number; visit?: number; dimension: string; tick: number }
export interface Decision {
  at: Basis;
  revision: number;
  actorThrough: number;
  hostThrough: number;
}
// A manual reconnect is a new actor visit. These are bounded, public
// descriptions for the same objective and account, never executable messages.
const place = z.strictObject({
  tick: z.int().nonnegative(), life: z.int().positive(), visit: z.int().positive().optional(),
  dimension: z.enum(["minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"]),
});
const historyLine = z.strictObject({
  at: place, proposal: z.string().max(8000), result: z.string().max(3000),
});
export const strategicReconnect = z.strictObject({
  v: z.literal(1), notes: z.string().max(1200), recent: z.array(historyLine).max(128),
  interrupted: z.array(z.strictObject({ kind: z.string().max(64), target: z.string().max(100), count: z.int() })).max(16),
}).refine(value => Buffer.byteLength(JSON.stringify(value)) <= 16_384);
export type StrategicReconnect = z.infer<typeof strategicReconnect>;
type Entry = Decision & { plan: string; proposal: string; accepted: boolean; disposition: string };
export interface PreparedTurn extends Decision {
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

export function summarize(plan: Plan) {
  const work = plan.tasks.map(t => [t.kind, t.target, t.count, ...(t.x === null ? [] : [t.x,t.y,t.z])]);
  return JSON.stringify({ work, replace: plan.replaceQueue, standing: plan.standing ?? undefined, field: plan.fieldWork ?? undefined,
    alternatives: plan.onEnd ?? undefined, encounter: plan.encounter ?? undefined, stance: plan.combatStance,
    purpose: plan.rationale });
}

// Conversation spans are volatile and session-local. A span is always a prefix
// of complete, validated exchanges. No past assistant items are ever edited.
export class Conversation {
  private scope = "";
  private messages: Message[] = [];
  private span = 0;
  private history: Entry[] = [];
  private inherited?: StrategicReconnect;
  private intent?: { at: Basis; notes: string };
  private handoff = "start";
  private unapplied?: "invalid" | "stale" | "refused";
  private inspection?: { at: Basis; answer: string };
  private readonly workingBudget: number;
  get budget() { return this.workingBudget; }
  private readonly ceiling: number;
  private previousTokens = 0;
  private growth = 8_000;
  constructor(private session: SelectedAccountInferenceSession, private instructions: string, initialBudget = 96_000,
              private maintenance?: ContextMaintenance) {
    this.ceiling = conversationLimits(session).inputCeiling;
    this.workingBudget = Math.min(this.ceiling, initialBudget);
  }

  restore(input: unknown) {
    if (this.span || this.inherited) throw new Error("Cannot replace a running conversation.");
    this.inherited = strategicReconnect.parse(input);
  }

  checkpoint(jobs: {kind: string; target: string; count: number}[]): StrategicReconnect {
    const interrupted = jobs.slice(0, 16).map(({kind,target,count}) => ({kind,target,count}));
    const notes = this.intent?.notes ?? this.inherited?.notes ?? "";
    const recent: StrategicReconnect["recent"] = [];
    const sequence = [...(this.inherited?.recent ?? []), ...this.history.map(e => ({
      at: e.at, proposal: e.proposal, result: e.disposition,
    }))];
    for (const entry of sequence.reverse()) {
      const checked = historyLine.safeParse(entry);
      if (!checked.success) continue;
      if (!strategicReconnect.safeParse({v:1, notes, interrupted, recent: [entry, ...recent]}).success) break;
      recent.unshift(checked.data);
    }
    return strategicReconnect.parse({v:1, notes, interrupted, recent});
  }

  private reopen(reason: string) {
    this.maintenance?.invalidate();
    this.previousTokens = 0;
    this.messages = [];
    this.span++;
    this.handoff = reason;
    this.unapplied = undefined;
  }

  prepare(point: Decision, live: string, tools: Tool[]): PreparedTurn {
    const next = scope(point.at);
    if (next !== this.scope) {
      this.reopen(this.scope ? "visit" : "start");
      this.inspection = undefined;
      this.scope = next;
    }
    if (this.unapplied)
      live = "The last proposed change was " + this.unapplied + " and gave no authority. Check current work.\n" + live;
    const build = (historical: Message[], summary = ""): Context => {
      const request: Message = { role: "user", timestamp: Date.now(), content: summary + live };
      return { systemPrompt: [this.instructions], messages: [...historical, request], tools };
    };
    let handoff = this.messages.length ? undefined : this.handoff;
    let context = build(this.messages, this.messages.length ? "" : this.brief(point));
    let estimated = measureConversation(context, this.session);
    const allowance = tools.length > 1 ? 12_000 : 0;
    if (this.messages.length && estimated + allowance > this.workingBudget) {
      // The speculative response has no authority until its exact prefix
      // matches. Preserve every later observation, decision and tool receipt.
      const span = this.span;
      const retained = this.maintenance?.take(span, { ...context, messages: this.messages });
      const compressed = retained && build(retained, this.intent
        ? "Current intent (historical model note): " + JSON.stringify(this.intent) + "\n" : "");
      const size = compressed ? measureConversation(compressed, this.session) : Infinity;
      if (retained && compressed && size + allowance < Math.min(this.ceiling, this.workingBudget * .9)) {
        this.span++;
        this.messages = retained;
        this.previousTokens = 0;
        context = compressed;
        handoff = "native";
        estimated = size;
      } else {
        this.reopen("budget");
        handoff = "budget";
        context = build([], this.brief(point));
        estimated = measureConversation(context, this.session);
      }
      this.maintenance?.committed(span, handoff === "native");
    }
    return { ...point, context, span: this.span, estimated, handoff };
  }

  private brief(point: Decision) {
    if (!this.history.length && !this.inspection && !this.inherited) return "";
    const recent: Entry[] = [];
    let left = Math.min(7_500, Math.floor(this.ceiling * .10));
    for (let i = this.history.length - 1; i >= 0; i--) {
      const entry = this.history[i]!;
      left -= Math.ceil(JSON.stringify(entry).length / 2);
      if (left < 0) break;
      recent.unshift(entry);
    }
    return "Conversation handoff. Historical observations and decisions are fallible. Recheck live stock and current authority.\n"
      + JSON.stringify({ actorThrough: point.actorThrough, hostThrough: point.hostThrough,
        previousLaunch: this.inherited ? {
          ...this.inherited, warning: "Previous launch ended. These old actions have no authority. Recheck all observations and payments.",
        } : undefined,
        intent: this.intent, recent, previousInspection: this.inspection, omitted: this.history.length - recent.length }) + "\n\n";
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

  inspected(exchange: Exchange, result: object) {
    this.inspection = { at: exchange.turn.at, answer: JSON.stringify(result) };
    this.retain(exchange, result);
  }

  // Publication alone never commits a decision or its notes. Failed proposals
  // are recorded without their untrusted arguments, including notebook text.
  decided(exchange: Exchange, id: string, plan: Plan, accepted: boolean, result: object) {
    const {at, revision, actorThrough, hostThrough} = exchange.turn;
    if (accepted && plan.memoryNotes.trim()) this.intent = { at, notes: plan.memoryNotes };
    this.history.push({ at, revision, actorThrough, hostThrough, plan: id,
      proposal: accepted ? summarize(plan) : "refused", accepted, disposition: JSON.stringify(result) });
    if (this.history.length > 128) this.history.shift();
    this.inspection = undefined;
    if (exchange.turn.span === 0) return; // A conditional proposal from loading has no native in-world prefix.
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
    this.inspection = undefined;
    this.intent = undefined;
    this.inherited = undefined;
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
