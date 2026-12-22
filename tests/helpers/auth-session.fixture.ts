import assert from "node:assert/strict";
import { spyOn } from "bun:test";
import { mkdtemp, mkdir, rename, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { AuthStorage } from "@oh-my-pi/pi-ai/auth-storage";
import type { ApiKeyResolution, ApiKeyResolveContext, ResolvedApiKey } from "@oh-my-pi/pi-ai/auth-retry";
import { Agent } from "@oh-my-pi/pi-agent-core/agent";
import { Effort } from "@oh-my-pi/pi-catalog/effort";
import { AuthManager } from "../../src/auth/manager.ts";
import type { InferenceSessionConsumer } from "../../src/auth/session.ts";

const provider = "openai-codex";
const modelId = "gpt-6.1-sol";
const scenario = process.argv[2];
const failedLogin = scenario === "login-home" || scenario === "login-spawn";
const automatic = scenario === "catalog" || failedLogin;
const root = await mkdtemp(join(tmpdir(), "gameharness-auth-session-"));
const database = join(root, "auth/gameharness.sqlite");
const token = (revision: number, accountId = "owned-account") =>
  `offline.${Buffer.from(JSON.stringify({
    "https://api.openai.com/auth": { chatgpt_account_id: accountId }, revision,
  })).toString("base64url")}.not-a-signature`;
const initial: ApiKeyResolveContext = { lastChance: false, error: undefined };
const inertConsumer: InferenceSessionConsumer = { revoke() {}, async drain() {} };
const turns = async () => { for (let i = 0; i < 12; i++) await Promise.resolve(); };
const tokenEntered = Promise.withResolvers<void>();
const tokenReleased = Promise.withResolvers<void>();
let refreshCalls = 0;
const originalFetch = globalThis.fetch;
const originalTimeout = globalThis.setTimeout;
let nextRefresh: { fire(): void; delay: number } | undefined;
let changed = Promise.withResolvers<void>();
let catalogRequests = 0;
const catalogEntered = Promise.withResolvers<void>();
const catalogReleased = Promise.withResolvers<void>();
const novelId = "future-family/bright.7:delta";
const originalCreate = AuthStorage.create.bind(AuthStorage);
let storage: AuthStorage | undefined;
let manager: AuthManager | undefined;

try {
  await mkdir(join(root, "auth"), { mode: 0o700 });
  const seed = await originalCreate(database);
  try {
    await seed.credentials.upsert(provider, {
      type: "oauth", access: token(0, "sibling-account"), refresh: "offline-sibling-refresh",
      expires: Date.now() + 3_600_000, accountId: "sibling-account", authorizedAt: 1,
    });
    await seed.credentials.upsert(provider, {
      type: "oauth", access: token(1), refresh: "offline-owned-refresh",
      expires: Date.now() + 3_600_000, accountId: "owned-account", authorizedAt: 2,
    });
  } finally { seed.close(); }
  AuthStorage.create = async (...args) => {
    storage = await originalCreate(...args);
    return storage;
  };
  globalThis.fetch = Object.assign(async (input: RequestInfo | URL, init?: RequestInit) => {
    const request = new Request(input, init);
    if (failedLogin && ++catalogRequests === 2) {
      catalogEntered.resolve();
      await catalogReleased.promise;
    }
    if (scenario === "catalog") {
      catalogRequests++;
      const url = new URL(request.url);
      if (request.method !== "GET" || url.origin !== "https://chatgpt.com" ||
          url.pathname !== "/backend-api/codex/models" || init?.redirect !== "manual" ||
          request.headers.get("authorization") !== `Bearer ${token(1)}` ||
          request.headers.get("chatgpt-account-id") !== "owned-account")
        throw new Error("Unexpected catalog route or credential");
      if (catalogRequests === 2) return new Response("private upstream body", { status: 503 });
      if (catalogRequests === 3) return Response.json({ error: "private upstream body" });
      if (catalogRequests === 4) return Response.json({ data: [
        { id: novelId, input_modalities: ["text"], supported_in_api: false,
          supported_reasoning_levels: ["low", "medium"], priority: 1 },
        { slug: "gpt-6.1-sol-wm", priority: 2, input_modalities: ["text", "image"] },
        { slug: "gpt-6.1-sol", visibility: "hide" },
        { slug: "gpt-6.3-astra", priority: 3, default_reasoning_level: "medium",
          supported_reasoning_levels: ["persistent", { effort: "max" }, "medium", "medium", "none"] },
        { slug: "empty-levels", priority: 4, default_reasoning_level: "low", supported_reasoning_levels: [] },
        { slug: "unusable", supports_tools: false },
        { slug: "image-only", input_modalities: ["image"] },
        { slug: "audio-only", input_modalities: ["audio"] },
        { slug: "bad\nheader" }, { slug: " a-trimmed-id " }, { slug: "a".repeat(193) },
        { slug: novelId, priority: 3 }, null,
      ] });
      if (catalogRequests === 5) return Response.json({ models: [
        { slug: novelId, supported_reasoning_levels: [{ effort: "medium" }] },
      ] });
      if (catalogRequests === 6) return new Response("private upstream body", { status: 403 });
      if (catalogRequests === 7) {
        catalogEntered.resolve();
        await catalogReleased.promise;
      }
    }
    if (request.method === "GET" && new URL(request.url).pathname.endsWith("/models"))
      return Response.json({ models: [{
        slug: modelId, display_name: "Offline auth descriptor", context_window: 500_000,
        default_reasoning_level: "medium",
        supported_reasoning_levels: [{ effort: "low" }, { effort: "medium" }],
        input_modalities: ["text", "image"], prefer_websockets: false,
      }] });
    if (scenario === "refresh" && request.method === "POST" &&
        request.url === "https://auth.openai.com/oauth/token") {
      refreshCalls++;
      tokenEntered.resolve();
      await tokenReleased.promise;
      return Response.json({
        access_token: token(2), refresh_token: "offline-owned-refresh-rotated",
        expires_in: 3600,
      });
    }
    throw new Error("Offline auth fixture refuses this network operation");
  }, { preconnect: originalFetch.preconnect });
  if (automatic) {
    // Capture only the long catalog wakeups in this isolated child. Drive
    // them explicitly, never sleep or accelerate OAuth/transport deadlines.
    globalThis.setTimeout = ((callback: () => void, delay: number, ...args: unknown[]) => {
      if (delay === 300_000 || delay === 60_000) {
        const timer = originalTimeout(callback, delay);
        nextRefresh = { delay, fire() { clearTimeout(timer); nextRefresh = undefined; callback(); } };
        return timer;
      }
      return originalTimeout(callback, delay, ...args);
    }) as typeof setTimeout;
  }
  manager = await AuthManager.create(root, () => {
    if (manager && manager.snapshot().status !== "discovering") changed.resolve();
  }, {
    singleInferenceDispatch: true, reasoning: "low", autoRefreshModels: automatic,
  });
  if (!automatic) await manager.refreshModels();
  else if (manager.snapshot().status === "discovering") await changed.promise;
  assert.equal(manager.snapshot().status, "ready");
  assert.ok(storage);
  const selected = storage.credentials.list(provider).find(row =>
    row.credential.type === "oauth" && row.credential.accountId === "owned-account");
  assert.ok(selected);
  const keys = storage.keys;
  // A configured runtime bearer must never escape the selected-account grant.
  keys.setRuntime(provider, "offline-ambient-sentinel");
  const actualResolver = keys.resolver.bind(keys);

  if (failedLogin) {
    keys.removeRuntime(provider);
    const refresh = manager.refreshModels();
    await catalogEntered.promise;
    assert.equal(manager.snapshot().status, "discovering");
    if (scenario === "login-home") {
      await rename(join(root, "auth"), join(root, "moved"));
      try { await assert.rejects(manager.startLogin("browser")); }
      finally { await rename(join(root, "moved"), join(root, "auth")); }
    } else {
      const spawn = spyOn(Bun, "spawn").mockImplementation(() => { throw new Error("test"); });
      try { await assert.rejects(manager.startLogin("device")); }
      finally { spawn.mockRestore(); }
    }
    catalogReleased.resolve();
    await refresh;
    assert.equal(manager.snapshot().status, "ready");
    assert.equal(manager.snapshot().authenticated, true);
    assert.equal(manager.snapshot().login, null);
    assert.equal(manager.snapshot().models[0]?.id, modelId);
    assert.equal(nextRefresh?.delay, 300_000);
    changed = Promise.withResolvers<void>();
    nextRefresh!.fire();
    await changed.promise;
    assert.equal(catalogRequests, 3);
    assert.equal(manager.snapshot().status, "ready");
  } else if (scenario === "catalog") {
    keys.removeRuntime(provider);
    const active = manager.createInferenceSession({ modelId, consumer: inertConsumer });
    const refresh = async () => {
      assert.ok(nextRefresh);
      changed = Promise.withResolvers<void>();
      nextRefresh.fire();
      await changed.promise;
    };
    for (const ordinal of [2, 3]) {
      await refresh();
      assert.equal(catalogRequests, ordinal);
      const state = manager.snapshot();
      assert.equal(state.status, "ready");
      assert.equal(state.models[0]?.id, modelId);
      assert.ok(state.error);
      assert.ok(!JSON.stringify(state).includes("private upstream body"));
      assert.equal(nextRefresh?.delay, 60_000);
    }
    await refresh();
    const state = manager.snapshot();
    assert.deepEqual(state.models.map(model => [model.id, model.reasoning_levels]), [
      [novelId, ["low", "medium"]], ["gpt-6.1-sol-wm", []],
      ["gpt-6.3-astra", ["medium", "max"]], ["empty-levels", []],
    ]);
    assert.equal(state.error, null);
    assert.ok(!JSON.stringify(state).includes("owned-account"));
    assert.ok(!JSON.stringify(state).includes(token(1)));
    assert.throws(() => manager!.createInferenceSession({ modelId, consumer: inertConsumer }));
    for (const id of ["gpt-6.1-sol-wm", "gpt-6.3-astra", "empty-levels"])
      assert.throws(() => manager!.createInferenceSession({ modelId: id, consumer: inertConsumer }), /reasoning level/);
    const novel = manager.createInferenceSession({ modelId: novelId, consumer: inertConsumer });
    assert.equal(novel.thinkingLevel, Effort.Low);
    assert.equal(novel.model.id, novelId);
    await refresh();
    assert.deepEqual(manager.snapshot().models[0]?.reasoning_levels, ["medium"]);
    assert.throws(() => manager!.createInferenceSession({ modelId: novelId, consumer: inertConsumer }), /reasoning level/);
    assert.equal(novel.thinkingLevel, Effort.Low);
    assert.equal((await novel.getApiKey(novel.model)(initial)).credentialId, selected.id);
    await novel.close();
    assert.equal(active.signal.aborted, false);
    assert.equal((await active.getApiKey(active.model)(initial)).credentialId, selected.id);
    await refresh();
    assert.equal(manager.snapshot().authenticated, true);
    assert.equal(manager.snapshot().status, "unavailable");
    assert.deepEqual(manager.snapshot().models, []);
    assert.equal(active.signal.aborted, false);
    assert.ok(nextRefresh);
    nextRefresh.fire();
    await catalogEntered.promise;
    const logout = manager.logout();
    assert.equal(active.signal.aborted, true);
    catalogReleased.resolve();
    await logout;
    assert.equal(manager.snapshot().status, "signed_out");
    assert.equal(nextRefresh, undefined);
  } else if (scenario === "provenance") {
    const session = manager.createInferenceSession({ modelId, consumer: inertConsumer });
    assert.equal(session.thinkingLevel, Effort.Low);
    assert.equal(session.singleInferenceDispatch, true);
    assert.equal(typeof session.streamFn, "function");
    assert.throws(() => session.streamFn!(session.model, { messages: [] }, {
      reasoning: Effort.Medium,
    }), /reasoning level/);
    const actual = await session.getApiKey(session.model)(initial);
    assert.equal(actual.credentialId, selected.id);
    assert.equal(actual.apiKey, token(1));
    const provenance: ResolvedApiKey = {
      ...actual, afterSiblingWait: true,
      oauthIdentity: { accountId: "owned-account" },
    };
    let observedContext: ApiKeyResolveContext | undefined;
    keys.resolver = () => context => { observedContext = context; return provenance; };
    const context: ApiKeyResolveContext = {
      lastChance: true, error: new Error("Offline retry"), previousKey: actual.apiKey,
    };
    assert.strictEqual(await session.getApiKey(session.model)(context), provenance);
    assert.equal(observedContext?.lastChance, true);
    assert.strictEqual(observedContext?.error, context.error);
    assert.equal(observedContext?.previousKey, actual.apiKey);
    assert.equal(observedContext?.signal, undefined);
    for (const field of ["provider", "id", "api", "baseUrl"] as const)
      assert.throws(() => session.getApiKey({ ...session.model, [field]: "wrong-scope" }));
    for (const invalid of [
      undefined, "offline-ambient-bearer",
      { apiKey: "offline-wrong-row", credentialId: selected.id + 100 },
      { apiKey: "", credentialId: selected.id },
    ] satisfies ApiKeyResolution[]) {
      keys.resolver = () => () => invalid;
      await assert.rejects(session.getApiKey(session.model)(initial));
    }
    const late = Promise.withResolvers<ResolvedApiKey>();
    keys.resolver = () => () => late.promise;
    const requested = { ...session.model };
    const pending = session.getApiKey(requested)(initial);
    requested.baseUrl = "https://invalid.example";
    late.resolve(provenance);
    await assert.rejects(pending);
    // A captured resolver must not revive a closed grant or consult the cascade.
    const retained = session.getApiKey(session.model);
    session.cancel();
    assert.equal(session.signal.aborted, true);
    assert.throws(() => session.getApiKey(session.model));
    await assert.rejects(retained(initial));
    await session.close();
    let consulted = false;
    keys.resolver = () => () => { consulted = true; return provenance; };
    await assert.rejects(retained(initial));
    assert.equal(consulted, false);
    assert.throws(() => session.getApiKey(session.model));
    await session.close();
  } else if (scenario === "close" || scenario === "logout" || scenario === "models") {
    const lateAllocation = Promise.withResolvers<void>();
    const cleanup = Promise.withResolvers<void>();
    const resolving = Promise.withResolvers<ResolvedApiKey>();
    let revoked = false, drained = false, resolved = false, released = false;
    let drainCalls = 0;
    const consumer: InferenceSessionConsumer = {
      revoke() { revoked = true; },
      async drain() {
        drainCalls++;
        await lateAllocation.promise;
        // A remote child/transport can finish allocating after revocation.
        assert.equal(revoked, true);
        await cleanup.promise;
        drained = true;
      },
    };
    keys.resolver = () => async () => {
      const key = await resolving.promise;
      resolved = true;
      return key;
    };
    const session = manager.createInferenceSession({ modelId, consumer });
    const resolver = session.getApiKey(session.model);
    const caller = new AbortController();
    const pending = resolver({ ...initial, signal: caller.signal });
    caller.abort();
    await assert.rejects(pending);
    const unrestrict = storage.sessions.unrestrict.bind(storage.sessions);
    storage.sessions.unrestrict = (...args) => {
      assert.equal(resolved, true);
      assert.equal(drained, true);
      released = true;
      return unrestrict(...args);
    };
    let closed = false, reentrantClose: Promise<void> | undefined;
    if (scenario === "close")
      session.signal.addEventListener("abort", () => {
        reentrantClose = manager!.close();
      }, { once: true });
    // Direct OAuth discovery deliberately refuses any runtime bearer override.
    // Keep that separate from the session's selected-account fallback checks.
    if (scenario === "models") keys.removeRuntime(provider);
    const stopping = scenario === "close" ? manager.close() :
      scenario === "logout" ? manager.logout() : manager.refreshModels();
    const closing = stopping.then(() => { closed = true; });
    if (scenario === "close") assert.strictEqual(reentrantClose, stopping);
    assert.equal(session.signal.aborted, true);
    assert.equal(revoked, true);
    assert.throws(() => session.getApiKey(session.model));
    await assert.rejects(resolver(initial));
    await turns();
    assert.equal(closed, false);
    assert.equal(released, false);
    resolving.resolve({ apiKey: token(1), credentialId: selected.id });
    await turns();
    assert.equal(closed, false);
    lateAllocation.resolve();
    await turns();
    assert.equal(closed, false);
    cleanup.resolve();
    await closing;
    assert.equal(released, true);
    assert.equal(drainCalls, 1);
    await session.close();
    if (scenario === "logout") assert.equal(manager.snapshot().authenticated, false);
    if (scenario === "models") {
      assert.equal(manager.snapshot().status, "ready");
      const next = manager.createInferenceSession({ modelId, consumer: inertConsumer });
      await next.close();
    }
  } else if (scenario === "refresh") {
    const session = manager.createInferenceSession({ modelId, consumer: inertConsumer });
    const resolver = session.getApiKey(session.model);
    const first = await resolver(initial);
    const caller = new AbortController();
    const refreshing = resolver({
      lastChance: false, error: Object.assign(new Error("Offline 401"), { status: 401 }),
      previousKey: first.apiKey, signal: caller.signal,
    });
    await tokenEntered.promise;
    caller.abort();
    await assert.rejects(refreshing);
    let closed = false, unrestricted = false;
    const unrestrict = storage.sessions.unrestrict.bind(storage.sessions);
    storage.sessions.unrestrict = (...args) => {
      const row = storage!.credentials.list(provider).find(row => row.id === selected.id);
      assert.ok(row?.credential.type === "oauth");
      assert.equal(row.credential.refresh, "offline-owned-refresh-rotated");
      unrestricted = true;
      return unrestrict(...args);
    };
    const closing = manager.close().then(() => { closed = true; });
    await turns();
    assert.equal(closed, false);
    assert.equal(unrestricted, false);
    tokenReleased.resolve();
    await closing;
    assert.equal(refreshCalls, 1);
    assert.equal(unrestricted, true);
    await assert.rejects(resolver(initial));
    const persisted = await originalCreate(database);
    try {
      await persisted.credentials.reload();
      const rows = persisted.credentials.list(provider);
      const owned = rows.find(row => row.id === selected.id);
      assert.ok(owned?.credential.type === "oauth");
      assert.equal(owned.credential.refresh, "offline-owned-refresh-rotated");
      const sibling = rows.find(row => row.id !== selected.id);
      assert.ok(sibling?.credential.type === "oauth");
      assert.equal(sibling.credential.refresh, "offline-sibling-refresh");
    } finally { persisted.close(); }
  } else if (scenario === "row") {
    const session = manager.createInferenceSession({ modelId, consumer: inertConsumer });
    const resolver = session.getApiKey(session.model);
    const pendingKey = Promise.withResolvers<ResolvedApiKey>();
    keys.resolver = () => () => pendingKey.promise;
    const pending = session.getApiKey(session.model)(initial);
    assert.ok(selected.credential.type === "oauth");
    const replacement = {
      ...selected.credential,
      accountId: "replacement-account", access: token(9, "replacement-account"),
    };
    // Simulate a same-row identity replacement at the credential-store seam.
    // No private AuthManager state or guessed SQLite schema is involved.
    const list = storage.credentials.list.bind(storage.credentials);
    storage.credentials.list = requestedProvider => list(requestedProvider).map(row =>
      row.id === selected.id ? {
        ...row,
        credential: replacement,
      } : row);
    pendingKey.resolve({ apiKey: token(1), credentialId: selected.id });
    await assert.rejects(pending);
    await assert.rejects(resolver(initial));
    await session.close();
  } else if (scenario === "agent") {
    const creating = manager.createAgent({ modelId, systemPrompt: [], tools: [] });
    const closing = manager.close();
    const agent = await creating;
    assert.ok(agent instanceof Agent);
    await closing;
    const model = agent.state.model;
    assert.ok(model);
    assert.throws(() => agent.getApiKey?.(model));
    await manager.releaseAgent(agent);
    await manager.releaseAgent(agent);
  } else throw new Error("Unknown auth fixture scenario");
  keys.resolver = actualResolver;
  await manager.close();
  console.log("ok");
} finally {
  tokenReleased.resolve();
  catalogReleased.resolve();
  globalThis.setTimeout = originalTimeout;
  await manager?.close();
  AuthStorage.create = originalCreate;
  globalThis.fetch = originalFetch;
  await rm(root, { recursive: true, force: true });
}
