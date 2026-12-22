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

    // Same call_id with a different item ID would collide on the next POST.
    next = () => new Response(encode(frames({ ...validCall, name: "submit", id: "fc_later" })));
    assert.equal((await inferConversation(wrapped, replay, { signal })).refusal, "invalid_tool");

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
