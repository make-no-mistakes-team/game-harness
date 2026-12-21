import { expect, spyOn, test } from "bun:test";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { SurvivalAgent } from "../src/server/survival-agent.ts";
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
    expect((await fetch(`${origin}/v1/survival-agent/host-choice`, { method: "POST", headers,
      body: JSON.stringify({ id: crypto.randomUUID(), choice: "continue", remember: true }) })).status).toBe(409);
    expect((await fetch(`${origin}/v1/survival-agent/close-world`, { method: "POST", headers, body: '{"port":25565}' })).status).toBe(409);
    expect((await fetch(`${origin}/v1/survival-agent/goal`, { method: "POST", headers, body: "{}" })).status).toBe(404);
    const start = (world: { lanPort?: number | string; continueFrom?: string; worldPath?: string; lanGuest?: boolean; lanHandoff?: { folder: string } }) => fetch(`${origin}/v1/survival-agent/start`, {
      method: "POST", headers, body: JSON.stringify({ goal: "diamond", strategy: "deterministic", ...world }),
    });
    for (const world of [{ lanGuest: true }, { lanGuest: true, lanHandoff: { folder: "/world" } }, { lanPort: 25565, continueFrom: "2026-12-01T10-00-00.000Z-diamond-ABC123" }, { lanPort: "25565" }, { lanPort: 0 }, { lanPort: 25565, worldPath: "/tmp/save" }]) {
      expect((await start(world)).status).toBe(400);
    }
    expect((await start({ lanPort: 25565 })).status).toBe(409); // No player mod in this empty project.
    const probes = spyOn(Readiness.prototype, "snapshot").mockResolvedValue({
      checks: [{ id: "eula", label: "Server consent", ready: false }], laneBusy: false,
    });
    try {
      const inputs: unknown[] = [];
      const startProbe = spyOn(SurvivalAgent.prototype, "start").mockImplementation(input => {
        inputs.push(input);
        return new SurvivalAgent(directory, directory).snapshot();
      });
      probes.mockResolvedValue({ checks: [], laneBusy: false });
      try {
        for (const folder of ["/saves/World", "/saves/World "]) {
          const payload = { goal: "diamond", strategy: "deterministic", worldPath: folder };
          expect((await fetch(origin + "/v1/survival-agent/start", { method: "POST", headers, body: JSON.stringify(payload) })).status).toBe(400);
          const lanPayload = { goal: "diamond", strategy: "deterministic", lanPort: 25565, lanHandoff: { folder } };
          expect((await fetch(origin + "/v1/survival-agent/start", { method: "POST", headers, body: JSON.stringify(lanPayload) })).status).toBe(202);
          expect(inputs.at(-1)).toEqual(lanPayload);
          const guest = { ...lanPayload, lanGuest: true };
          expect((await start({ lanPort: 25565, lanGuest: true, lanHandoff: { folder } })).status).toBe(202);
          expect(inputs.at(-1)).toEqual(guest);
        }
      } finally { startProbe.mockRestore(); }
      const lan = await start({ lanPort: 25565 });
      expect(lan.status).toBe(202);
      expect(await lan.json()).toMatchObject({ lan: true, goal: "diamond" });
    } finally { probes.mockRestore(); }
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
    const start = async (reasoning: unknown, strategy = "model") => {
      const response = await fetch(`${origin}/v1/survival-agent/start`, { method: "POST", headers,
        body: JSON.stringify({ goal: "diamond", strategy, model: { provider, modelId: "first", reasoning } }) });
      return (await response.json() as { error: { code: string } }).error.code;
    };
    for (const invalid of ["auto", "persistent", null, 1]) expect(await start(invalid)).toBe("invalid_request");
    expect(await start("high", "deterministic")).toBe("invalid_request");
    expect(await start("low")).toBe("unsupported_reasoning");
    expect(await start("high")).toBe("not_ready");
    expect(await start(undefined)).toBe("not_ready");
    const together = (extra: object) => fetch(origin + "/v1/survival-agent/start", { method: "POST", headers,
      body: JSON.stringify({ goal: "diamond", strategy: "model", model: { provider, modelId: "first" }, together: true, ...extra }) });
    for (const invalid of [{ lanGuest: true }, { lanGuest: false }, { lanPort: 25565 }, { lanHandoff: { folder: "save" } },
        { strategy: "deterministic", model: undefined }, { profile: "guest" }])
      expect((await together(invalid)).status).toBe(400);
    const probe = spyOn(SurvivalAgent.prototype, "start").mockImplementation(() => new SurvivalAgent(directory, directory).snapshot());
    try {
      expect((await together({})).status).toBe(202);
      expect(probe.mock.calls).toEqual([[{ goal: "diamond", strategy: "model", model: { provider, modelId: "first" }, together: true }]]);
    } finally { probe.mockRestore(); }
    const launch = async (goal: string, objective?: unknown, useModel = true) => {
      const response = await fetch(`${origin}/v1/survival-agent/start`, { method: "POST", headers,
        body: JSON.stringify({ goal, objective, strategy: useModel ? "model" : "deterministic",
          model: useModel ? { provider, modelId: "first" } : undefined }) });
      return (await response.json() as { error: { code: string } }).error.code;
    };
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
      save: (model: string, reasoning: Record<string, string>, csrf = csrf_token) =>
        fetch(`${origin}/v1/model-preferences`, { method: "POST", headers: { cookie, "x-csrf-token": csrf },
          body: JSON.stringify({ model, reasoning }) }),
    };
  }
  let ui = await openLauncher();
  try {
    expect((await ui.save(first, {}, "wrong")).status).toBe(403);
    expect((await ui.save(first, { [first]: "high", [second]: "low" })).status).toBe(204);
    await ui.close();
    ui = await openLauncher();
    expect(await ui.state()).toMatchObject({ modelPreferences: { model: first, reasoning: { [first]: "high", [second]: "low" } } });
    expect((await ui.save(second, { [first]: "high" })).status).toBe(204);
    expect((await ui.save(second, { [second]: "persistent" })).status).toBe(400);
    await ui.close();
    ui = await openLauncher();
    const state = await ui.state() as { modelPreferences: unknown };
    expect(state.modelPreferences).toEqual({ model: second, reasoning: { [first]: "high" } });
  } finally { await ui.close(); await rm(directory, { recursive: true, force: true }); }
});
