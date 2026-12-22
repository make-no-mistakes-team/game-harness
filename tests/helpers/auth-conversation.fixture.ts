import assert from "node:assert/strict";
import { mkdir } from "node:fs/promises";
import { join } from "node:path";
import type { Context, Tool } from "@oh-my-pi/pi-ai";
import { AuthStorage } from "@oh-my-pi/pi-ai/auth-storage";
import { requestBodyText } from "@oh-my-pi/pi-ai/utils/request-body";
import { isBunTestRuntime } from "@oh-my-pi/pi-utils";
import { AuthManager } from "../../src/auth/manager.ts";
import { CODEX_WIRE_VERSION } from "../../src/auth/catalog.ts";
import { conversationLimits, inferConversation, measureConversation } from "../../src/auth/conversation.ts";
import { compactConversation, rebaseCompaction, supportsNativeCompaction } from "../../src/auth/compaction.ts";
import { planTool } from "../../src/strategist/outcomes.ts";
import { submission } from "./strategy-fixture.ts";

// Run as a normal Bun process in the test's private directory. The SDK
// suppresses its error dumps under bun:test, masking privacy regressions.
assert.equal(isBunTestRuntime(), false);
const root = process.cwd();
const canary = Bun.env.SYNTHETIC_CANARY!;
assert.ok(canary);
const modelId = "gpt-6.3-astra";
const accountId = "offline-selected";
const fake = "offline." + Buffer.from(JSON.stringify({
  "https://api.openai.com/auth": { chatgpt_account_id: accountId },
})).toString("base64url") + ".offline";
const tools: Tool[] = ["inspect", "submit"].map(name => ({
  name, description: "Synthetic " + name, strict: true,
  parameters: { type: "object", properties: { count: { type: "integer" } }, required: ["count"], additionalProperties: false },
}));
const context: Context = { systemPrompt: ["Offline provider proof"], tools,
  messages: [{ role: "user", content: canary, timestamp: Date.now() }] };
const signal = new AbortController().signal;
const args = '{"count":2}';
const validCall = { type: "function_call", id: "fc_one", call_id: "call_one", name: "inspect",
  arguments: args, status: "completed" };
const reasoning = { type: "reasoning", id: "rs_1", summary: [], encrypted_content: "opaque-" + canary };
const usage = { input_tokens: 120, output_tokens: 39, total_tokens: 159,
  input_tokens_details: { cached_tokens: 50, cache_write_tokens: 20 }, output_tokens_details: { reasoning_tokens: 17 } };
function frames(call = validCall, raw = call.arguments, reported: unknown = usage) {
  const response = { id: "resp_" + call.call_id, status: "completed", output: [reasoning, call], usage: reported };
  const part = { item_id: call.id, output_index: 1 };
  return [
    { type: "response.created", response: { id: response.id, status: "in_progress" } },
    { type: "response.output_item.added", output_index: 0, item: { ...reasoning, encrypted_content: undefined } },
    { type: "response.output_item.done", output_index: 0, item: reasoning },
    { type: "response.output_item.added", output_index: 1, item: { ...call, arguments: "", status: "in_progress" } },
    { type: "response.function_call_arguments.delta", ...part, delta: raw },
    { type: "response.function_call_arguments.done", ...part, arguments: raw, name: call.name },
    { type: "response.output_item.done", output_index: 1, item: call },
    { type: "response.completed", response },
  ];
}
const encode = (values: unknown[]) => values.map(event => "data: " + JSON.stringify(event) + "\n\n").join("");
let next = () => new Response(encode(frames()), { headers: { "content-type": "text/event-stream" } });
let catalog = 0, requests = 0;
const bodies: Record<string, unknown>[] = [];
globalThis.fetch = Object.assign(async (input: RequestInfo | URL, init?: RequestInit) => {
  const url = new URL(input instanceof Request ? input.url : input);
  const headers = new Headers(init?.headers);
  assert.equal(headers.get("chatgpt-account-id"), accountId);
  assert.equal(headers.get("version"), CODEX_WIRE_VERSION);
  if (url.pathname.endsWith("/codex/models")) {
    catalog++;
    return Response.json({ models: [{ slug: modelId, context_window: 500_000, max_context_window: 872_000,
      effective_context_window_percent: 95, default_reasoning_level: "medium", supported_reasoning_levels: ["medium", "max"],
      input_modalities: ["text"], prefer_websockets: true }] });
  }
  assert.ok(url.pathname.endsWith("/codex/responses"));
  requests++;
  assert.equal(init?.redirect, "manual");
  bodies.push(JSON.parse(requestBodyText(init)!));
  return next();
}, { preconnect: globalThis.fetch.preconnect });

if (Bun.env.EXPECT_DEBUG === "1") {
  assert.equal(Bun.env.PI_REQ_DEBUG, "1");
  for (const singleInferenceDispatch of [true, false]) {
    await assert.rejects(AuthManager.create(root, () => {}, { singleInferenceDispatch }), /PI_REQ_DEBUG/);
  }
  assert.equal(requests + catalog, 0);
} else {
  await mkdir(join(root, "auth"), { mode: 0o700 });
  const store = await AuthStorage.create(join(root, "auth/gameharness.sqlite"));
  try {
    await store.credentials.set("openai-codex", { type: "oauth", access: fake, refresh: "offline",
      expires: Date.now() + 3_600_000, accountId });
  } finally { store.close(); }
  const auth = await AuthManager.create(root, () => {}, { singleInferenceDispatch: true, reasoning: "max" });
  try {
    await auth.refreshModels();
    const option = auth.snapshot().models[0];
    assert.ok(option?.context_limits);
    const consumer = { revoke() {}, async drain() {} };
    const session = auth.createInferenceSession({ modelId, consumer });
    const limits = conversationLimits(session);
    assert.deepEqual(option.context_limits, limits);
    assert.equal(limits.extendedContext, true);
    assert.equal(limits.accountStandard, 500_000);
    assert.equal(limits.accountMaximum, 872_000);
    assert.equal(limits.inputCeiling, 684_400);
    assert.equal(limits.descriptor, session.model.contextWindow);
    assert.equal(option.context_window, limits.descriptor);
    assert.equal(limits.descriptor, 922_000);
    assert.equal(limits.conflict, true);
    assert.throws(() => session.getApiKey({ ...session.model, contextWindow: 500_000 }));
    assert.throws(() => session.streamFn!(session.model, context, {
      apiKey: fake, reasoning: session.thinkingLevel,
    }), /account resolver/);
    const wrongAccount = "offline." + Buffer.from(JSON.stringify({
      "https://api.openai.com/auth": { chatgpt_account_id: "offline-other" },
    })).toString("base64url") + ".offline";
    const refusedIdentity = await inferConversation({
      ...session, getApiKey: () => async () => ({ apiKey: wrongAccount, credentialId: 99 }),
    }, context, { signal });
    assert.equal(refusedIdentity.refusal, "provider");
    assert.equal(refusedIdentity.accessFailure, "authorization");
    assert.equal(refusedIdentity.dispatched, false);
    assert.equal(requests, 0);
    let capturedWindow: number | null = null;
    const streamFn = session.streamFn!;
    const wrapped = { ...session, streamFn: ((model, ctx, options) => streamFn(model, ctx, { ...options,
      onPayload: (_body, captured) => { capturedWindow = captured?.contextWindow ?? null; },
    })) satisfies typeof streamFn };
    let first = 0;
    const inspect = await inferConversation(wrapped, context, { signal, onFirstEvent: () => { first++; } });
    assert.equal(requests, 1);
    assert.equal(first, 1);
    assert.equal(inspect.refusal, undefined);
    assert.equal(capturedWindow, limits.descriptor);
    assert.equal(inspect.call.id, "call_one|fc_one");
    assert.equal(inspect.call.name, "inspect");
    assert.deepEqual(inspect.call.arguments, { count: 2 });
    assert.equal(inspect.usage.input, 120);
    assert.equal(inspect.usage.uncachedInput, 50);
    assert.equal(inspect.usage.reasoning, 17);
    assert.equal(inspect.usage.total, 159);
    assert.equal(inspect.usage.inconsistent, false);
    const past = JSON.stringify(inspect.message);
    const replay: Context = { ...context, tools: [tools[1]!], messages: [...context.messages, inspect.message,
      { role: "toolResult", toolCallId: inspect.call.id, toolName: inspect.call.name, isError: false, timestamp: Date.now(),
        content: [{ type: "text", text: "observed-" + canary }] },
      { role: "user", content: "follow-up", timestamp: Date.now() },
    ] };
    assert.ok(measureConversation(replay, session) > measureConversation(context, session));
    next = () => new Response(encode(frames({ ...validCall, name: "submit", id: "fc_two", call_id: "call_two" },
      ' { "count" : 20e-1 } ', null)), { headers: { "content-type": "text/event-stream" } });
    const submit = await inferConversation(wrapped, replay, { signal });
    assert.equal(submit.refusal, undefined);
    assert.equal(submit.call.name, "submit");
    assert.equal(submit.usage.input, undefined);
    assert.equal(requests, 2);
    assert.equal(JSON.stringify(inspect.message), past);
    for (const body of bodies) {
      assert.equal(body.model, modelId);
      assert.equal((body.reasoning as { effort: string }).effort, "max");
      assert.equal(body.store, false);
      assert.ok(!("context_window" in body || "max_output_tokens" in body || "prompt_cache_key" in body));
    }
    const input = bodies[1]?.input as Record<string, unknown>[];
    assert.equal(input.length, 6);
    assert.equal(input[0]?.role, "developer");
    assert.equal(input[2]?.encrypted_content, reasoning.encrypted_content);
    assert.equal(input[3]?.call_id, validCall.call_id);
    assert.equal(input[3]?.arguments, args);
    assert.equal(input[4]?.call_id, validCall.call_id);
    assert.equal(input[4]?.output, "observed-" + canary);
    assert.equal(input[5]?.role, "user");
    assert.ok(!JSON.stringify(auth.snapshot()).includes(canary));

    for (const status of [400, 413, 401, 429]) {
      const before: number = requests;
      next = () => Response.json({ error: {
        code: status === 429 ? "usage_limit_reached" : "invalid_request", message: "private-error-" + canary,
      } }, { status });
      const failed = await inferConversation(wrapped, replay, { signal });
      assert.equal(requests, before + 1);
      assert.equal(failed.refusal, "provider");
      assert.equal(failed.call, undefined);
      assert.equal(failed.message.errorStatus, status);
      assert.equal(failed.accessFailure, status === 401 ? "authorization" : status === 429 ? "quota" : undefined);
      const { message, ...safe } = failed;
      assert.ok(!JSON.stringify(safe).includes(canary));
    }
    const before = requests;
    const other = auth.createInferenceSession({ modelId, consumer });
    assert.equal((await inferConversation(other, replay, { signal })).refusal, "invalid_history");
    await other.close();
    for (const messages of [
      [...context.messages, inspect.message],
      [replay.messages[2]!],
      [...replay.messages, replay.messages[2]!],
      [context.messages[0]!, structuredClone(inspect.message), ...replay.messages.slice(2)],
    ]) assert.equal((await inferConversation(wrapped, { ...replay, messages }, { signal })).refusal, "invalid_history");
    assert.equal((await inferConversation({ ...session, contextLimits: { ...limits, inputCeiling: 1 } }, context, { signal })).refusal, "capacity");
    assert.equal(requests, before);

    // Each mutation changes one provider representation. The SDK alone
    // accepts several of these as executable, including repaired arguments.
    const failed = { type: "response.failed", response: { status: "failed",
      error: { code: "invalid_request", message: "private-error-" + canary } } };
    const incomplete = { type: "response.incomplete", response: { id: "resp_call_one",
      status: "incomplete", incomplete_details: { reason: "max_output_tokens" }, usage } };
    const bad = [
      frames({ ...validCall, arguments: '{"count":2,}' }),
      frames({ ...validCall, arguments: '{"count":7,"\\u0063ount":2}' }),
      frames({ ...validCall, arguments: '{"count":1e309}' }),
      frames({ ...validCall, arguments: '{"count":2.0000000000000001}' }),
      frames({ ...validCall, arguments: '{"count":"2"}' }),
      frames({ ...validCall, arguments: '{"count":2,"unexpected":true}' }),
      frames({ ...validCall, arguments: '{"count":2' }),
      frames({ ...validCall, status: "incomplete" }),
      frames({ ...validCall, call_id: "call|lossy" }),
      frames({ ...validCall, name: "unoffered" }),
      frames(validCall, '{"count":9}'),
      frames().map(f => f.type === "response.function_call_arguments.done" ? { ...f, arguments: '{"count":1}' } : f),
      frames().map(f => f.type === "response.output_item.done" && f.output_index === 1 ?
        { ...f, item: { ...validCall, name: "submit" } } : f),
      frames().map(f => f.type === "response.output_item.done" && f.output_index === 1 ?
        { ...f, item: { ...validCall, call_id: "wrong" } } : f),
      frames().map(f => f.type === "response.completed" ?
        { ...f, response: { ...f.response, output: [reasoning, { ...validCall, name: "submit" }] } } : f),
      frames().map(f => f.type === "response.completed" ?
        { ...f, response: { ...f.response, output: [reasoning, validCall, validCall] } } : f),
      frames().map(f => f.type === "response.completed" ? { ...f, response: { ...f.response, status: "incomplete" } } : f),
      frames().filter(f => f.type !== "response.output_item.done"),
      [...frames().slice(0, -1), ...frames().slice(3)],
      [...frames().slice(0, -1), incomplete],
      [...frames().slice(0, -1), failed],
      [...frames(), failed],
      frames().slice(0, -1),
    ];
    for (const [i, sequence] of bad.entries()) {
      const before: number = requests;
      next = () => new Response(encode(sequence), { headers: { "content-type": "text/event-stream" } });
      const result = await inferConversation(session, context, { signal });
      assert.equal(requests, before + 1);
      assert.ok(!result.call && result.refusal, "Mutation " + i + " authorized");
    }

    // A verified, syntactically complete exchange with a bad argument can
    // safely report the field defined in our schema. Never echo the value.
    for (const [bad, expected] of [
      [{count:canary}, "Invalid count (expected number)."],
      [{count:2,[canary]:true}, "Invalid arguments (remove unlisted fields)."],
    ] as const) {
      next = () => new Response(encode(frames({ ...validCall, arguments: JSON.stringify(bad) })),
        { headers:{ "content-type":"text/event-stream" } });
      const result = await inferConversation(session, context, {signal});
      assert.equal(result.refusal, "invalid_tool");
      assert.equal(result.correction, expected);
      assert(!result.correction.includes(canary));
    }

    // The native gate must enforce the same short survey purpose as the
    // host parser and report only the schema path and its declared bound.
    {
      const plan = submission({tasks: [
        {kind:"hunt_entity", target:"blaze", count:1},
        {kind:"explore", target:"seek:" + canary.repeat(2), count:24},
      ]});
      const bad = { ...validCall, name: planTool.name, arguments: JSON.stringify(plan) };
      next = () => new Response(encode(frames(bad)), { headers: { "content-type": "text/event-stream" } });
      const rejected = await inferConversation(session, { ...context, tools: [planTool] }, { signal });
      assert.equal(rejected.refusal, "invalid_tool");
      assert.equal(rejected.call, undefined);
      assert.equal(rejected.correction, "Invalid tasks.1.result.purpose (maximum 68 characters).");
    }

    // Same call_id with a different item ID would collide on the next POST.
    next = () => new Response(encode(frames({ ...validCall, name: "submit", id: "fc_later" })));
    assert.equal((await inferConversation(wrapped, replay, { signal })).refusal, "invalid_tool");

    assert.ok(supportsNativeCompaction(session));
    assert.ok(!supportsNativeCompaction(wrapped));
    assert.equal((await compactConversation(wrapped, replay, { signal })).refusal, "unsupported");
    assert.equal((await compactConversation(session, context, { signal })).refusal, "invalid_history");
    const sse = (values: unknown[]) => new Response(encode(values), { headers: { "content-type": "text/event-stream" } });
    const opaque = { type: "compaction", id: "cmp_1", encrypted_content: "private-" + canary };
    const compaction = [
      { type: "response.created", response: { id: "resp_compact", status: "in_progress" } },
      { type: "response.output_item.added", output_index: 0, item: { type: "compaction", id: opaque.id } },
      { type: "response.output_item.done", output_index: 0, item: opaque },
      { type: "response.completed", response: { id: "resp_compact", status: "completed", output: [opaque], usage } },
    ];
    const progress = { type: "response.compaction.compacting", output_index: 0 };
    const streamed = [
      { type: "response.created", response: { id: "resp_compact", status: "in_progress", model: modelId,
        reasoning: { effort: "max" } } },
      { type: "response.in_progress", response: { id: "resp_compact", status: "in_progress" } },
      { type: "response.output_item.added", output_index: 0, item: { ...opaque, encrypted_content: "" } },
      progress, { type: "response.metadata", headers: {} }, compaction[2]!,
      { type: "response.completed", response: { id: "resp_compact", status: "completed", model: modelId,
        reasoning: { effort: "max" }, output: [opaque], usage } },
    ];
    const exchange = async (input: Context, id: string): Promise<Context> => {
      next = () => sse(frames({ ...validCall, id: "fc_" + id, call_id: "call_" + id }));
      const step = await inferConversation(session, input, { signal });
      assert.equal(step.refusal, undefined);
      return { ...input, messages: [...input.messages, step.message, {
        role: "toolResult", toolCallId: step.call.id, toolName: step.call.name,
        content: [{ type: "text", text: "result " + id }], isError: false, timestamp: Date.now(),
      }] };
    };
    const observe = (input: Context): Context => ({ ...input, messages: [...input.messages, {
      role: "user", timestamp: Date.now(), content: "new evidence",
    }] });
    const snapshot = await exchange(context, "snapshot");
    const gate = Promise.withResolvers<ReadableStreamDefaultController<Uint8Array>>();
    next = () => new Response(new ReadableStream({ start(c) { gate.resolve(c); } }));
    const compacting = compactConversation(session, snapshot, { signal });
    const opened = await Promise.race([gate.promise, compacting.then(r => { throw new Error("Early refusal " + r.refusal); })]);
    const request = bodies.at(-1)!;
    assert.equal(request.model, modelId);
    assert.equal(request.store, false);
    assert.equal(request.stream, true);
    assert.equal((request.reasoning as { effort: string }).effort, "max");
    const old = request.input as Record<string, unknown>[];
    assert.equal(old.at(-2)?.call_id, "call_snapshot");
    assert.equal(old.at(-2)?.output, "result snapshot");
    assert.deepEqual(old.at(-1), { type: "compaction_trigger" });

    // Nothing in the model path waits for the optional stream.
    const current = await exchange(observe(snapshot), "suffix");
    const typed = streamed.map(event => "event: " + event.type + "\n" + encode([event])).join("");
    opened.enqueue(new TextEncoder().encode(typed + "data: [DONE]\n\n"));
    opened.close();
    const compact = await compacting;
    assert.equal(compact.refusal, undefined);
    assert.equal(compact.dispatched, true);
    assert.equal(compact.usage.total, 159);
    assert.ok(!JSON.stringify(compact).includes(canary));
    assert.ok(compact.prefixEstimate && compact.prefixEstimate > opaque.encrypted_content.length);
    assert.equal(rebaseCompaction(session, { ...compact }, current), undefined);
    assert.equal(rebaseCompaction(session, compact, { ...current, systemPrompt: ["changed"] }), undefined);
    assert.equal(rebaseCompaction(session, compact, observe(current)), undefined);
    const rebased = rebaseCompaction(session, compact, current);
    assert.ok(rebased);
    assert.equal(rebaseCompaction(session, compact, current), undefined);
    assert.equal(rebased.length, 4);
    assert.strictEqual(rebased[2], current.messages.at(-2));
    assert.ok(!JSON.stringify(rebased[0]).includes(canary));
    const after = await exchange(observe({ ...current, messages: rebased }), "after");
    const replayInput = bodies.at(-1)?.input as Record<string, unknown>[];
    assert.deepEqual(replayInput[1], { type: "compaction", encrypted_content: opaque.encrypted_content });
    assert.equal(replayInput.some(item => item.call_id === "call_snapshot"), false);
    assert.equal(replayInput[4]?.call_id, "call_suffix");
    assert.equal(replayInput[5]?.output, "result suffix");
    next = () => sse(compaction);
    const again = await compactConversation(session, after, { signal });
    assert.equal(again.refusal, undefined);
    assert.equal(rebaseCompaction(session, again, after)?.length, 1);
    assert.equal((await inferConversation(session, observe({ ...current, messages: rebased.slice(1) }), { signal })).refusal, "invalid_history");

    for (const sequence of [
      streamed.map(f => f === progress ? { ...progress, output_index: 1 } : f),
      [progress, ...compaction], [...compaction, progress], streamed.slice(0, -1),
      compaction.slice(0, -1), [...compaction, failed], [...compaction.slice(0, 3), incomplete],
      [...compaction.slice(0, 3), ...compaction.slice(2)], [...compaction.slice(0, 2), ...frames().slice(3)],
      compaction.map(f => f.type === "response.completed" ? { ...f, response: { ...f.response, status: "failed" } } : f),
      compaction.map(f => f.type === "response.completed" ? { ...f, response: { ...f.response, model: "different" } } : f),
      compaction.map(f => f.type === "response.completed" ? { ...f, response: { ...f.response, reasoning: { effort: "low" } } } : f),
      compaction.map(f => f.type === "response.completed" ? { ...f, response: { ...f.response, output: [validCall] } } : f),
      compaction.map(f => f.type === "response.output_item.done" ? { ...f, item: { ...opaque, encrypted_content: "" } } : f),
    ]) {
      const before: number = requests;
      next = () => sse(sequence);
      const refusal = await compactConversation(session, snapshot, { signal });
      assert.equal(requests, before + 1);
      assert.ok(refusal.refusal);
      assert.equal(rebaseCompaction(session, refusal, current), undefined);
      assert.ok(!JSON.stringify(refusal).includes(canary));
    }

    for (const status of [307, 400, 413, 401, 429, 503]) {
      const before: number = requests;
      next = () => Response.json({ error: {
        code: status === 429 ? "usage_limit_reached" : "invalid_request", message: "private-error-" + canary,
      } }, { status });
      const refusal = await compactConversation(session, snapshot, { signal });
      assert.equal(requests, before + 1);
      assert.equal(refusal.httpStatus, status);
      assert.equal(refusal.refusal, "provider");
      assert.equal(refusal.accessFailure, status === 401 ? "authorization" : status === 429 ? "quota" : undefined);
      assert.ok(!JSON.stringify(refusal).includes(canary));
    }

    const withheld = requests;
    Bun.env.PI_REQ_DEBUG = "1";
    try { assert.equal((await compactConversation(session, snapshot, { signal })).dispatched, false); }
    finally { delete Bun.env.PI_REQ_DEBUG; }
    assert.equal(requests, withheld);

    const late = new AbortController();
    const seen = Promise.withResolvers<void>();
    let closed = false;
    next = () => new Response(new ReadableStream({
      start(controller) { controller.enqueue(new TextEncoder().encode(encode(compaction.slice(0, -1)))); },
      cancel() { closed = true; },
    }));
    const waiting = compactConversation(session, snapshot, { signal: late.signal, onFirstEvent: () => seen.resolve() });
    await seen.promise;
    late.abort();
    assert.equal((await waiting).refusal, "aborted");
    assert.equal(closed, true);

    // A snapshot can change while a response is in flight. A stale proof
    // cannot become an authority to discard the original evidence.
    const change = await exchange(context, "change");
    const delayed = Promise.withResolvers<ReadableStreamDefaultController<Uint8Array>>();
    next = () => new Response(new ReadableStream({ start(c) { delayed.resolve(c); } }));
    const stale = compactConversation(session, change, { signal });
    const body = await delayed.promise;
    const last = change.messages.at(-1)!;
    assert.ok(last.role === "toolResult");
    last.content = [{ type: "text", text: "changed result" }];
    body.enqueue(new TextEncoder().encode(encode(compaction)));
    body.close();
    assert.equal((await stale).refusal, "invalid_history");

    const started = Promise.withResolvers<void>();
    let drained = false;
    next = () => new Response(new ReadableStream({
      start(controller) { controller.enqueue(new TextEncoder().encode(encode(compaction.slice(0, -1)))); },
      cancel() { drained = true; },
    }));
    const refreshing = compactConversation(session, snapshot, { signal, onFirstEvent: () => started.resolve() });
    await started.promise;
    await auth.refreshModels();
    assert.equal(drained, true);
    assert.equal((await refreshing).refusal, "aborted");
    assert.equal(supportsNativeCompaction(session), false);
    assert.equal(rebaseCompaction(session, compact, current), undefined);

    // Revocation drains a running provider and its independent SSE reader.
    for (const phase of ["headers", "stream"]) {
      const opened = Promise.withResolvers<void>();
      let cancelled = false;
      next = () => new Response(new ReadableStream({
        start(controller) {
          controller.enqueue(new TextEncoder().encode(encode(frames().slice(0, -1))));
          if (phase === "headers") opened.resolve();
        },
        cancel() { cancelled = true; },
      }));
      let pending: ReturnType<typeof inferConversation>;
      const revoked = auth.createInferenceSession({ modelId, consumer: {
        revoke() {}, async drain() { await pending; },
      } });
      pending = inferConversation(revoked, context, { signal, onFirstEvent: () => opened.resolve() });
      await opened.promise;
      await auth.refreshModels();
      assert.equal((await pending).refusal, "aborted");
      assert.equal(cancelled, true);
    }
  } finally { await auth.close(); }
}
console.log("ok");
