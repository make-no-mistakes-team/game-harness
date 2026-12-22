import type { Context, Message } from "@oh-my-pi/pi-ai";
import { mkdir, appendFile } from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { AuthManager } from "../auth/manager.ts";
import type { SelectedAccountInferenceSession } from "../auth/session.ts";
import { compactConversation, rebaseCompaction, supportsNativeCompaction } from "../auth/compaction.ts";
import { conversationLimits, inferConversation, measureConversation } from "../auth/conversation.ts";
import { survivalModelIdentity, type SurvivalModelSelection } from "../shared/goals.ts";
import { osMonotonicNs } from "../agent/paths.ts";
import type { ProviderPendingSpan } from "../agent/pause-evidence.ts";
import type { WorldMemory } from "../agent/world-memory.ts";
import type { Observation, Policy, PlayerLink } from "./link.ts";
import {
  explicitLimits,
  inspect,
  instructions,
  proposal,
  readScene,
  research,
  revise,
  sameVisit,
} from "./strategy-policy.ts";
import { reference, type Reference, type Topic } from "./strategy-reference.ts";

type Failure = "network" | "authorization" | "quota" | "evidence" | "provider";
type Session = SelectedAccountInferenceSession;
export interface PlayerStrategyOptions {
  dir: string;
  objective: string;
  goal: string;
  model: SurvivalModelSelection;
  signal: AbortSignal;
  authDirectory: string;
  link: PlayerLink;
  onFailure?: (reason: string, kind: Failure) => void;
  assertDisplay: () => void;
  systemOne?: () => { enabled: boolean; model: string | null; calls: number; errors: number };
  wiki?: boolean;
  worldMemory?: WorldMemory;
  reconnect?: boolean;
  reconnectScope?: (account?: string) => boolean;
  elapsedMs?: () => number;
  startedAt?: string;
  // Credentials, recovery and run clocks belong to the launcher. No
  // experience path is ever read by the player.
  experiencePath?: string;
  prepareOpening?: string | boolean;
  immediateWork?: boolean;
}

export function failureKind(status?: number): Failure {
  if (status === 401 || status === 402 || status === 403) return "authorization";
  if (status === 429) return "quota";
  return status === undefined || status === 0 || status === 408 || status >= 500 ? "network" : "provider";
}

// Matching complete item families keeps stock subscriptions meaningful
// even when a goal intentionally leaves the exact species to the actor.
function counted(s: Observation, id: string) {
  if (id !== "logs") return s.inventory[id] ?? 0;
  return Object.entries(s.inventory).reduce((n, [k, v]) => (/_log$|_wood$|_stem$|_hyphae$/.test(k) ? n + v : n), 0);
}

const keyOf = (s: Observation) => [s.life, s.visit, s.dimension].join("/");
const changed = (s: Observation, watch: string[]) =>
  JSON.stringify([
    keyOf(s),
    s.health < 10,
    s.food < 8,
    s.goal,
    s.choices.length === 0,
    s.rejected.length > 0,
    s.contacts.some((c) => c.hostile && c.attacking),
    watch.map((id) => [
      id,
      counted(s, id),
      s.contacts.some((c) => c.drop === id || c.kind === id),
      s.landmarks.some((l) => l.id === id),
    ]),
  ]);

interface Revision {
  policy: Policy;
  remember: string;
  watch: string[];
  reference: Topic | null;
}
interface Pending extends Revision {
  basis?: Observation;
  request: number;
  span: number;
}

// No call to this host is required on the physical input path. It observes
// immutable projections and publishes complete replacement policies.
export function composePlayerStrategy(options: PlayerStrategyOptions) {
  const { link, model, dir, objective, goal } = options;
  const selection = { ...model };
  const declaration = {
    strategy: "model" as const,
    control: "local" as const,
    model: survivalModelIdentity(selection),
    selection,
    task: objective || null,
    mode: "observed-conversation",
    architecture: "local-outcomes",
    extendedContext: true,
    wikiEnabled: !!options.wiki,
  };
  const cancel = new AbortController();
  const signal = AbortSignal.any([options.signal, cancel.signal]);
  const limits = explicitLimits(objective);
  const eventFile = join(dir, "player", "strategy.jsonl");
  const spans: ProviderPendingSpan[] = [];
  let admission: "pending" | "admitted" | "unavailable" = "pending";
  let drain: "open" | "closed" = "open";
  let failure: Failure | undefined;
  let manager: AuthManager | undefined, session: Session | undefined;
  let requests = 0,
    plansPublished = 0,
    plansApplied = 0,
    providerErrors = 0,
    invalid = 0,
    hostSeq = 0;
  let maintenanceRequests = 0,
    compactions = 0,
    handoffs = 0;
  let ready: Promise<void> | undefined, running: Promise<void> | undefined, closing: Promise<void> | undefined;
  let maintenance: Promise<void> | undefined, compacted: Awaited<ReturnType<typeof compactConversation>> | undefined;
  let maintenanceEpoch = 0,
    maintainAt = 0;
  let writing = Promise.resolve();
  let active: Revision | undefined, pending: Pending | undefined, lastDecision: Observation | undefined;
  let messages: Message[] = [];
  let feedback = "",
    inspection: unknown;
  let activationKey = "",
    basisTime = 0,
    publishedAt = 0;
  let revision = 0,
    transportLosses = 0,
    retryAt = 0;
  let wikiReply: Reference | undefined, reading: Promise<void> | undefined;
  const topics = new Set<Topic>();
  let complete: { tick: number; revision: number; evidence: string } | undefined;
  const settlements: NonNullable<WorldMemory["reconnect"]>["recent"] = [];
  const fail = (kind: Failure) => {
    if (failure || signal.aborted) return;
    failure = kind;
    cancel.abort();
    options.onFailure?.("Strategic session stopped (" + kind + ").", kind);
  };
  function log(event: string, fields: Record<string, unknown> = {}) {
    const row = JSON.stringify({ event, hostSeq: ++hostSeq, monoNs: osMonotonicNs().toString(), ...fields }) + "\n";
    writing = writing.then(() => appendFile(eventFile, row, { mode: 0o600 })).catch(() => fail("evidence"));
  }
  async function joinWork() {
    await Promise.all([running, maintenance, reading]);
    await writing;
  }
  async function prepare() {
    await mkdir(join(dir, "player"), { recursive: true, mode: 0o700 });
    signal.throwIfAborted();
    try {
      manager = await AuthManager.create(options.authDirectory, () => {}, {
        reasoning: model.reasoning,
        singleInferenceDispatch: true,
        autoRefreshModels: false,
      });
      const discovery = AbortSignal.any([signal, AbortSignal.timeout(30_000)]);
      while (manager.snapshot().status === "discovering") await sleep(50, undefined, { signal: discovery });
      discovery.throwIfAborted();
      const state = manager.snapshot();
      if (
        state.status !== "ready" ||
        !state.authenticated ||
        state.provider !== model.provider ||
        !state.models.some((m) => m.id === model.modelId && m.provider === model.provider)
      )
        throw Error("Unavailable model");
      session = manager.createInferenceSession({
        modelId: model.modelId,
        consumer: {
          revoke: () => {
            if (!signal.aborted) fail("authorization");
          },
          drain: joinWork,
        },
      });
      if (options.reconnect && !options.reconnectScope?.(session.accountScope)) throw Error("Account changed");
      if (session.model.provider !== model.provider || session.model.id !== model.modelId)
        throw Error("The selected model changed.");
      const capacity = conversationLimits(session);
      if (capacity.inputCeiling <= 0 || !capacity.extendedContext) throw Error("Missing context capacity");
      signal.throwIfAborted();
      admission = "admitted";
      log("strategy_ready", { capacity, nativeCompaction: supportsNativeCompaction(session) });
    } catch {
      admission = "unavailable";
      throw Error("Selected model or account unavailable.");
    }
  }

  function lookup(topic: Topic) {
    if (!options.wiki || reading || topics.has(topic) || signal.aborted) return;
    topics.add(topic);
    log("reference_requested", { topic });
    reading = reference(topic, signal)
      .then((article) => {
        if (signal.aborted) return;
        wikiReply = article;
        log("reference_returned", { topic, available: !!article.excerpt, revision: article.revision });
      })
      .finally(() => {
        reading = undefined;
      });
  }
  function reconcile(s: Observation | undefined) {
    if (!pending || !s) return;
    if (pending.basis ? !sameVisit(pending.basis, s) : s.life !== 1 || s.visit !== 1) {
      feedback = "The pending physical revision expired at a visit change. Recheck the new situation.";
      log("policy_expired", { revision: pending.policy.revision, tick: s.tick });
      pending = undefined;
      return;
    }
    if (s.revision !== pending.policy.revision) return;
    const { policy, remember, watch, reference, request, span } = pending;
    active = { policy, remember, watch, reference };
    if (pending.basis)
      activationKey = changed(pending.basis, [...new Set([...watch, ...policy.goals.map((g) => g.subject)])]);
    pending = undefined;
    plansApplied++;
    spans[span] = { ...spans[span]!, admittedNs: osMonotonicNs() };
    log("policy_admitted", { request, revision: policy.revision, tick: s.tick, life: s.life, visit: s.visit });
    if (policy.complete) complete = { revision: policy.revision, tick: s.tick, evidence: remember };
    if (reference) lookup(reference);
    if (
      s.dimension === "minecraft:overworld" ||
      s.dimension === "minecraft:the_nether" ||
      s.dimension === "minecraft:the_end"
    )
      settlements.push({
        at: { tick: s.tick, life: s.life, visit: s.visit, dimension: s.dimension },
        proposal: JSON.stringify(policy),
        result: JSON.stringify({ admission: "accepted", effect: s.effect, remember }),
      });
    if (settlements.length > 32) settlements.shift();
  }

  function localHandoff(why: string) {
    messages = [];
    compacted = undefined;
    maintenanceEpoch++;
    maintainAt = 0;
    handoffs++;
    log("local_handoff", { why, revision: active?.policy.revision, actorTick: link.latest()?.tick });
  }
  function compact(session: Session, context: Context, estimate: number) {
    const limit = conversationLimits(session).inputCeiling;
    if (
      signal.aborted ||
      maintenance ||
      compacted ||
      !supportsNativeCompaction(session) ||
      estimate < Math.max(limit * 0.7, maintainAt)
    )
      return;
    const generation = maintenanceEpoch;
    const startNs = osMonotonicNs(),
      index = spans.length;
    spans.push({ startNs, endNs: null, terminalObserved: false, stage: "live_observation" });
    maintainAt = estimate + Math.ceil(limit * 0.08);
    log("compaction_started", { estimate, actorTick: link.latest()?.tick, revision: active?.policy.revision });
    maintenance = compactConversation(session, context, {
      signal: AbortSignal.any([signal, AbortSignal.timeout(45_000)]),
      hideThinkingSummary: true,
    })
      .then((result) => {
        if (result.dispatched) maintenanceRequests++;
        spans[index] = { ...spans[index]!, endNs: osMonotonicNs(), terminalObserved: !result.refusal };
        log("compaction_returned", { reason: result.refusal, dispatched: result.dispatched, usage: result.usage });
        if (result.accessFailure) return fail(result.accessFailure);
        if (!result.refusal && generation === maintenanceEpoch) compacted = result;
      })
      .catch(() => {
        spans[index] = { ...spans[index]!, endNs: osMonotonicNs() };
        log("compaction_unavailable");
      })
      .finally(() => {
        maintenance = undefined;
      });
  }

  function reviewContext(session: Session, scene: Observation | undefined) {
    const tools = options.wiki ? [research] : [revise];
    if (scene && !inspection && active) tools.push(inspect);
    const context: Context = { systemPrompt: instructions, messages, tools };
    // Apply a prepared prefix only between turns. Both rebase and local
    // handoff keep any pending read result and the exact current revision.
    if (compacted) {
      const rebased = rebaseCompaction(session, compacted, context);
      compacted = undefined;
      if (rebased) {
        context.messages = messages = rebased;
        compactions++;
        maintainAt = 0;
        log("compaction_applied", { actorTick: scene?.tick, revision: active?.policy.revision });
      }
    }
    function appendBasis() {
      const user: Message = {
        role: "user",
        timestamp: Date.now(),
        content: JSON.stringify({
          objective: objective || goal,
          hardLimits: limits,
          actor: scene ?? "Loading. Only nonpositional goals are possible.",
          admitted: active,
          correction: feedback || undefined,
          inspection,
          untrustedReference: wikiReply,
          ...(messages.length
            ? {}
            : {
                priorAdventure: options.worldMemory?.initial,
                reconnect: options.worldMemory?.reconnect,
                recentAdmissions: settlements.slice(-4),
              }),
        }),
      };
      return { ...context, messages: [...messages, user] };
    }
    let next = appendBasis();
    if (messages.length && measureConversation(next, session) >= 0.88 * conversationLimits(session).inputCeiling) {
      localHandoff("capacity");
      next = appendBasis();
    }
    return next;
  }
  function loss(kind: Failure) {
    providerErrors++;
    log("strategy_failure", { kind, request: requests });
    if (kind !== "network" || ++transportLosses > 1) return fail(kind);
    retryAt = performance.now() + 3500;
    feedback = "Reassess with the latest observation after transport loss.";
  }
  async function turn(session: Session, basis: Observation | undefined) {
    options.assertDisplay();
    const context = reviewContext(session, basis);
    const deliveredReference = wikiReply;
    const stage = basis ? "live_observation" : "pre_spawn_goal_only";
    const purpose = inspection ? "read" : basis ? "live" : "pre_spawn";
    const request = ++requests;
    const startNs = osMonotonicNs(),
      span = spans.length;
    spans.push({ startNs, endNs: null, terminalObserved: false, stage, purpose });
    log("decision_started", {
      request,
      purpose,
      basisTick: basis?.tick,
      revision: basis?.revision,
      messages: context.messages.length,
      estimatedTokens: measureConversation(context, session),
    });
    let result: Awaited<ReturnType<typeof inferConversation>> | undefined;
    try {
      // Healthy long reasoning is permitted. Gameplay has no dependency
      // on this deadline or on the latency of a correction.
      const timeout = AbortSignal.timeout(360_000);
      result = await inferConversation(session, context, {
        signal: AbortSignal.any([signal, timeout]),
        hideThinkingSummary: true,
      });
    } catch {
      if (!signal.aborted) loss(session.signal.aborted ? "authorization" : "network");
      return;
    } finally {
      const endNs = osMonotonicNs();
      spans[span] = { ...spans[span]!, endNs, terminalObserved: !!result?.message };
      log("decision_returned", {
        request,
        purpose,
        latencyMs: Number(endNs - startNs) / 1e6,
        dispatched: result?.dispatched,
        usage: result?.usage,
        refusal: result?.refusal,
      });
    }
    if (signal.aborted) return;
    if (result.accessFailure) return loss(result.accessFailure);
    if (result.refusal === "provider" || result.refusal === "aborted")
      return loss(failureKind(result.message.errorStatus));
    if (result.refusal === "capacity" && messages.length) {
      localHandoff("wire_capacity");
      feedback = "The provider input limit required a handoff. Recheck the latest state.";
      return;
    }
    if (result.refusal === "capacity" || result.refusal === "invalid_history") return loss("provider");
    transportLosses = 0;
    retryAt = 0;
    if (!result.call) {
      feedback = "The last answer did not supply one valid tool. Submit one complete policy.";
      if (++invalid >= 3) fail("provider");
      return;
    }
    const current = link.latest();
    const { call, message } = result;
    if (deliveredReference && deliveredReference === wikiReply) {
      log("reference_included", { request, topic: deliveredReference.topic, revision: deliveredReference.revision });
      wikiReply = undefined;
    }
    let summary: object;
    let error = false;
    const stale = basis
      ? !current || !sameVisit(basis, current) || basis.revision !== current.revision
      : !!current && (current.life !== 1 || current.visit !== 1 || current.revision > 0);
    if (stale) {
      feedback = "The reply expired because the player changed visit, life or revision. Reassess now.";
      summary = { refused: feedback };
      inspection = undefined;
      error = true;
    } else if (call.name === inspect.name && current && basis && !inspection) {
      inspection = readScene(call.arguments, current);
      feedback = inspection ? "Submit a policy using this observation." : "Invalid read. Submit a policy.";
      summary = inspection ? { read: inspection } : { refused: feedback };
      error = !inspection;
      log("observation_read", { request, tick: current.tick, accepted: !error });
    } else {
      const nextRevision = Math.max(current?.revision ?? 0, revision) + 1;
      const next = proposal(call.arguments, !!options.wiki, nextRevision, limits, basis, current);
      if (!next || (next.policy.complete && (!basis || goal !== "custom" || !next.remember.trim()))) {
        feedback =
          "Invalid policy or changed evidence. Use observed landmarks for REACH only. Completion needs live evidence.";
        summary = { refused: feedback };
        error = true;
      } else {
        // This is a proposal, not proof of admission. Only a sampled
        // physical revision can advance the active policy.
        link.publish(next.policy, basis);
        pending = { ...next, basis, request, span };
        publishedAt = performance.now();
        revision = nextRevision;
        plansPublished++;
        feedback = "";
        inspection = undefined;
        summary = { published: revision, awaiting: "actor admission" };
        log("policy_published", { request, revision, basisTick: basis?.tick, policy: next.policy });
      }
    }
    messages = [
      ...context.messages,
      message,
      {
        role: "toolResult",
        toolCallId: call.id,
        toolName: call.name,
        content: [{ type: "text", text: JSON.stringify(summary) }],
        isError: error,
        timestamp: Date.now(),
      },
    ];
    if (error) {
      log("policy_refused", { request, stale });
      if (!stale && ++invalid >= 3) return fail("provider");
    } else invalid = 0;
    const settled = { ...context, messages };
    compact(session, settled, measureConversation(settled, session));
  }
  async function run(session: Session) {
    let opening = true;
    while (!signal.aborted) {
      const s = link.latest();
      reconcile(s);
      const now = performance.now();
      if (pending && s && now - publishedAt > 5000 && s.tick > (pending.basis?.tick ?? 0) + 100) {
        // Lost or refused revision. Never infer application from a timeout.
        log("policy_unconfirmed", { request: pending.request, revision: pending.policy.revision, tick: s.tick });
        feedback = "The previous policy was not confirmed. Recheck the actor revision and current feasibility.";
        pending = undefined;
      }
      const subscriptions = [
        ...new Set([...(active?.watch ?? []), ...(active?.policy.goals.map((g) => g.subject) ?? [])]),
      ];
      const key = s ? changed(s, subscriptions) : "";
      const moved = s && (!lastDecision || !sameVisit(lastDecision, s));
      const due =
        opening ||
        transportLosses === 1 ||
        (s &&
          (moved ||
            !!feedback ||
            (!!wikiReply && now - basisTime >= 3000) ||
            (key !== activationKey && now - basisTime >= 3000) ||
            now - basisTime >= 30_000 ||
            (s.choices.length === 0 && now - basisTime >= 10_000)));
      if (due && !pending && !complete && now >= retryAt) {
        opening = false;
        lastDecision = s;
        activationKey = key;
        basisTime = now;
        await turn(session, s);
        if (!pending) basisTime = performance.now();
      }
      await sleep(175, undefined, { signal }).catch(() => {});
    }
  }

  function checkpoint() {
    const scene = link.latest();
    const memory = options.worldMemory;
    if (!scene || !memory) return;
    const { life, visit, dimension, tick, x, y, z } = scene;
    if (
      dimension !== "minecraft:overworld" &&
      dimension !== "minecraft:the_nether" &&
      dimension !== "minecraft:the_end"
    )
      return;
    const places: Parameters<WorldMemory["finish"]>[0]["places"] = [];
    for (const { id, cell, age } of scene.landmarks) {
      if (
        id === "end_portal_frame" ||
        id === "end_portal" ||
        id === "nether_portal" ||
        id === "obsidian" ||
        id === "chest" ||
        id === "spawner" ||
        id === "brewing_stand" ||
        id === "enchanting_table"
      )
        places.push({ kind: id, ...cell, tick: Math.max(0, tick - age), dimension });
    }
    const rounded = (n: number) => Math.round(n * 10) / 10;
    const recent = settlements.slice(-4);
    while (Buffer.byteLength(JSON.stringify(recent)) > 11_000) recent.shift();
    memory.finish(
      {
        v: 1,
        places: [...(memory.initial?.places ?? []), ...places].slice(-64),
        passages: memory.initial?.passages ?? [],
      },
      { life, visit, dimension, tick, x: rounded(x), y: rounded(y), z: rounded(z), actorSeq: tick, hostSeq },
      failure === "network"
        ? {
            v: 1,
            notes: active?.remember ?? "",
            recent,
            interrupted: active?.policy.goals.map((g) => ({ kind: g.want, target: g.subject, count: g.count })) ?? [],
          }
        : undefined,
    );
  }

  return {
    declaration,
    prepare: () => (ready ??= prepare()),
    async start() {
      await (ready ??= prepare());
      if (!session || running) throw Error("Invalid strategic session lifecycle");
      signal.throwIfAborted();
      running = run(session).catch(() => fail("evidence"));
    },
    stop: () =>
      (closing ??= (async () => {
        cancel.abort();
        await ready?.catch(() => {});
        try {
          await joinWork();
          reconcile(link.latest());
          await writing;
          checkpoint();
        } finally {
          try {
            await session?.close();
          } finally {
            await manager?.close();
          }
        }
        drain = "closed";
      })()),
    providerTimeline: () => spans.slice(),
    completionReport: () => complete,
    accountScope: () => session?.accountScope,
    outcome: () => ({
      ...declaration,
      admission,
      drain,
      requests,
      plansPublished,
      plansApplied,
      providerErrors,
      outcome:
        admission === "unavailable" ? "provider_unavailable" : plansApplied ? "strategy_applied" : "no_advice_applied",
      failureKind: failure,
      systemOne: options.systemOne?.() ?? { enabled: false, model: null, calls: 0, errors: 0 },
      compaction: { requests: maintenanceRequests, compactions, handoffs },
      wikiRequests: topics.size,
      context: session && conversationLimits(session),
    }),
  };
}
