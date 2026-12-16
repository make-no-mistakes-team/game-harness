import { expect, spyOn, test } from "bun:test";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { SurvivalAgent } from "../src/server/survival-agent.ts";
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
    for (const [command, status] of [
      [{ run: "ended-run", goal: "diamond", revision: 0 }, 409],
      [{ run: "ended-run", goal: "unknown", revision: 0 }, 400],
      [{ run: "ended-run", goal: "diamond", revision: -1 }, 400],
    ] as const) {
      expect((await fetch(`${origin}/v1/survival-agent/goal`, { method: "POST", headers, body: JSON.stringify(command) })).status).toBe(status);
    }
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
      const startProbe = spyOn(SurvivalAgent.prototype, "start").mockImplementation(async input => {
        inputs.push(input);
        return new SurvivalAgent(directory, directory).snapshot();
      });
      probes.mockResolvedValue({ checks: [], laneBusy: false });
      try {
        for (const folder of ["/saves/World", "/saves/World "]) {
          const payload = { goal: "diamond", strategy: "deterministic", worldPath: folder };
          expect((await fetch(origin + "/v1/survival-agent/start", { method: "POST", headers, body: JSON.stringify(payload) })).status).toBe(202);
          expect(inputs.at(-1)).toEqual(payload);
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
