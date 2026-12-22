import { expect, spyOn, test } from "bun:test";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { AuthManager } from "../src/auth/manager.ts";
import { Readiness } from "../src/server/readiness.ts";
import { createApplication } from "../src/server/index.ts";

test("minimal v2 host requires local session, CSRF and matching origin while refusing removed APIs", async () => {
  const directory = await mkdtemp(join(tmpdir(), "gameharness-server-"));
  const app = await createApplication({ directory, projectRoot: directory, port: 0, nonce: null });
  const origin = `http://127.0.0.1:${app.server.port}`;
  try {
    expect((await fetch(`${origin}/v1/state`)).status).toBe(401);
    const session = await fetch(`${origin}/v1/session`);
    const cookie = session.headers.get("set-cookie")!.split(";")[0]!;
    const { csrf_token } = await session.json() as { csrf_token: string };
    const headers = { cookie, "x-csrf-token": csrf_token, "content-type": "application/json" };
    const state = await (await fetch(`${origin}/v1/state`, { headers })).json();
    expect(state).toMatchObject({ auth: { authenticated: false }, eulaAccepted: false, preparing: false });
    expect((await fetch(`${origin}/v1/survival-agent`, { headers })).status).toBe(200);
    expect((await fetch(`${origin}/v1/survival-agent/start`, { method: "POST", headers: { cookie }, body: "{}" })).status).toBe(403);
    expect((await fetch(`${origin}/v1/auth/logout`, { method: "POST", headers: { ...headers, origin: "https://example.test" }, body: "{}" })).status).toBe(403);
    expect((await fetch(`${origin}/v1/server/prepare`, { method: "POST", headers, body: '{"accept_eula":false}' })).status).toBe(400);
    expect((await fetch(`${origin}/v1/survival-agent/start`, { method: "POST", headers,
      body: JSON.stringify({ goal: "diamond_pickaxe", strategy: "model", model: { provider: "fixture", modelId: "unavailable" } }) })).status).toBe(400);
    for (const route of ["/v1/runs", "/v1/game/start", "/v1/programs", "/local/runtime/auth/gameharness.sqlite", "/src/agent/run.ts"])
      expect((await fetch(`${origin}${route}`, { headers })).status).toBe(404);
    expect((await fetch(`${origin}/v1/survival-agent/stop`, { method: "POST", headers, body: "{}" })).status).toBe(202);
  } finally { await app.close(); await rm(directory, { recursive: true, force: true }); }
});

test("desktop start checks reasoning against the selected account model before launch", async () => {
  const directory = await mkdtemp(join(tmpdir(), "gameharness-selection-"));
  const app = await createApplication({ directory, projectRoot: directory, port: 0, nonce: null });
  const origin = `http://127.0.0.1:${app.server.port}`;
  const provider = "openai-codex";
  const catalog = spyOn(AuthManager.prototype, "snapshot").mockReturnValue({
    status: "ready", authenticated: true, provider, account_label: null, login: null, error: null,
    models: [
      { provider, id: "first", name: "First", context_window: null, reasoning_levels: ["high"] },
      { provider, id: "second", name: "Second", context_window: null, reasoning_levels: ["low"] },
      { provider, id: "unsupported", name: "Unsupported", context_window: null, reasoning_levels: [],
        context_limits: { extendedContext: true, source: "unknown", conflict: false, interpretation: "combined",
          descriptor: 8192, sdkStandard: 8192, outputReserve: 8192, overheadReserve: 16000, inputCeiling: 0 } },
    ],
  });
  const readiness = spyOn(Readiness.prototype, "snapshot").mockResolvedValue({
    checks: [{ id: "eula", label: "Minecraft EULA consent", ready: false }], laneBusy: false,
  });
  try {
    const session = await fetch(`${origin}/v1/session`);
    const cookie = session.headers.get("set-cookie")!.split(";")[0]!;
    const { csrf_token } = await session.json() as { csrf_token: string };
    const headers = { cookie, "x-csrf-token": csrf_token, "content-type": "application/json" };
    const request = async (input: object) => {
      const response = await fetch(`${origin}/v1/survival-agent/start`, { method: "POST", headers,
        body: JSON.stringify(input) });
      return (await response.json() as { error: { code: string } }).error.code;
    };
    const explicit = { goal: "diamond", strategy: "model", model: { provider, modelId: "first" } };
    for (const invalid of [{ goal: "diamond" }, { goal: "diamond", strategy: "deterministic" },
      { ...explicit, strategy: "deterministic" }, { ...explicit, strategy: undefined }, { ...explicit, model: undefined },
      { ...explicit, rememberWorld: "true" }, { ...explicit, rememberWorld: 1 }, { ...explicit, wiki: "true" },
      { ...explicit, wiki: 1 }, { ...explicit, wikiEnabled: true }, { ...explicit, diagnosticOrder: "cast_portal:shore:1" }])
      expect(await request(invalid)).toBe("invalid_request");
    expect(catalog).not.toHaveBeenCalled();
    expect(readiness).not.toHaveBeenCalled();
    expect(await request({ ...explicit, model: { provider, modelId: "unsupported" } })).toBe("unsupported_context");
    expect(await request({ ...explicit, rememberWorld: true })).toBe("not_ready");
    expect(await request({ ...explicit, wiki: true })).toBe("not_ready");
    const start = (reasoning: unknown) => request({ ...explicit, model: { ...explicit.model, reasoning } });
    for (const invalid of ["auto", "persistent", null, 1]) expect(await start(invalid)).toBe("invalid_request");
    expect(await start("low")).toBe("unsupported_reasoning");
    expect(await start("high")).toBe("not_ready");
    expect(await start(undefined)).toBe("not_ready");
    const launch = (goal: string, objective?: unknown, useModel = true) => request({
      goal, objective, strategy: useModel ? "model" : "deterministic", model: useModel ? explicit.model : undefined,
    });
    for (const invalid of [undefined, null, 2, " ", "two\nlines", "a\u0000b", "x".repeat(501)])
      expect(await launch("custom", invalid)).toBe("invalid_request");
    expect(await launch("custom", "Find a dungeon", false)).toBe("invalid_request");
    expect(await launch("beat_game", undefined, false)).toBe("invalid_request");
    expect(await launch("beat_game", "Find a dungeon")).toBe("invalid_request");
    expect(await launch("diamond", "Mine a diamond")).toBe("invalid_request");
    expect(await launch("custom", "x".repeat(500))).toBe("not_ready");
    expect(await launch("beat_game")).toBe("not_ready");
  } finally {
    readiness.mockRestore(); catalog.mockRestore();
    await app.close(); await rm(directory, { recursive: true, force: true });
  }
});

test("per-model reasoning survives a different desktop port, including returning a model to Auto", async () => {
  const directory = await mkdtemp(join(tmpdir(), "gameharness-preferences-"));
  const first = "openai-codex/first", second = "openai-codex/second";
  async function openLauncher() {
    const app = await createApplication({ directory, projectRoot: directory, port: 0, nonce: null });
    const origin = `http://127.0.0.1:${app.server.port}`;
    const session = await fetch(`${origin}/v1/session`);
    const cookie = session.headers.get("set-cookie")!.split(";")[0]!;
    const { csrf_token } = await session.json() as { csrf_token: string };
    return {
      close: app.close,
      state: async () => (await fetch(`${origin}/v1/state`, { headers: { cookie } })).json(),
      save: (model: string, reasoning: Record<string, string>, options: { csrf?: string; selectedForPlay?: true } = {}) =>
        fetch(`${origin}/v1/model-preferences`, { method: "POST", headers: { cookie, "x-csrf-token": options.csrf ?? csrf_token },
          body: JSON.stringify({ model, reasoning, selectedForPlay: options.selectedForPlay }) }),
    };
  }
  let ui = await openLauncher();
  try {
    expect((await ui.save(first, {}, { csrf: "wrong" })).status).toBe(403);
    expect((await ui.save(first, { [first]: "high", [second]: "low" })).status).toBe(204);
    await ui.close();
    ui = await openLauncher();
    expect(await ui.state()).toMatchObject({ modelPreferences: { model: first, reasoning: { [first]: "high", [second]: "low" } } });
    expect((await ui.save(second, { [first]: "high" }, { selectedForPlay: true })).status).toBe(204);
    expect((await ui.save(second, { [second]: "persistent" })).status).toBe(400);
    await ui.close();
    ui = await openLauncher();
    const state = await ui.state() as { modelPreferences: unknown };
    expect(state.modelPreferences).toEqual({ model: second, reasoning: { [first]: "high" }, selectedForPlay: true });
  } finally { await ui.close(); await rm(directory, { recursive: true, force: true }); }
});
