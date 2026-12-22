import { expect, spyOn, test } from "bun:test";
import { chmod, mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import * as runner from "../src/agent/run.ts";
import { MODEL_STOP } from "../src/agent/world-memory.ts";
import { AuthManager } from "../src/auth/manager.ts";
import { createApplication } from "../src/server/index.ts";
import { Readiness } from "../src/server/readiness.ts";
import { closedModelStop, reconnectLaunch } from "../src/server/reconnect.ts";
import { SurvivalAgent, survivalArguments } from "../src/server/survival-agent.ts";
import { AgentVideo } from "../src/server/video.ts";

const run = "2026-12-01T10-00-00.000Z-diamond-Ab1Cd2";
const source = { goal: "diamond", model: { provider: "openai-codex", modelId: "fixture", reasoning: "high" },
  rememberWorld: true, wikiEnabled: true, task: "Mine a diamond.", hasContext: true } as const;
const request = { run, hasContext: true, wikiEnabled: true };
const marker = { v: 1, kind: "network", stage: "saved", serverSaved: true, reconnectable: true, hasContext: true };

test("the live marker explains shutdown but never authorizes recovery or exposes private details", async () => {
  const root = await mkdtemp(join(tmpdir(), "reconnect-monitor-"));
  const agent = new SurvivalAgent(root, root);
  const runs = join(root, "local/survival-agent/runs"), dir = join(runs, run);
  const attempt: Parameters<SurvivalAgent["pollProgress"]>[0] = {
    goal: source.goal, strategy: "model", model: source.model, began: performance.now(), stop: new AbortController(),
    done: Promise.resolve(), display: null, video: new AgentVideo(), thoughts: null,
    view: { ...agent.snapshot(), run, goal: source.goal, phase: "playing", strategy: "model", model: "openai-codex/fixture" },
    timeline: null, timelineStart: null, timelineLast: null, timelineFailed: false,
  };
  try {
    await mkdir(dir, { recursive: true, mode: 0o700 });
    await writeFile(join(dir, "progress.json"), JSON.stringify({ tick: 20, goal: source.goal, health: 19, status: "Walking" }));
    await writeFile(join(dir, MODEL_STOP), JSON.stringify({ ...marker, reason: "private detail" }));
    await chmod(join(dir, MODEL_STOP), 0o644);
    await agent["pollProgress"](attempt);
    expect(attempt.view).toMatchObject({ phase: "playing", status: "Walking" });
    await chmod(join(dir, MODEL_STOP), 0o600);
    await agent["pollProgress"](attempt);
    await agent["pollProgress"](attempt);
    expect(attempt.view).toMatchObject({ phase: "stopping", status: expect.stringContaining("Saving"),
      modelStop: { kind: "network", stage: "saving", reconnectable: false, hasContext: false, serverSaved: false } });
    expect(JSON.stringify(attempt.view)).not.toContain("private detail");
    expect(await closedModelStop(runs, run, marker)).toMatchObject({ reconnectable: false, hasContext: false });
    expect(await closedModelStop(runs, run, { ...marker, serverSaved: false })).toMatchObject({ stage: "failed", reconnectable: false });
    expect(await closedModelStop(runs, run, { ...marker, kind: "unknown" })).toBeUndefined();
  } finally { await agent.close(); await rm(root, { recursive: true, force: true }); }
});

test("only an explicit reconnect request can restore the original settings and prepare a retry", async () => {
  const root = await mkdtemp(join(tmpdir(), "reconnect-server-"));
  const app = await createApplication({ directory: root, projectRoot: root, port: 0, nonce: null });
  const origin = `http://127.0.0.1:${app.server.port}`;
  const verify = spyOn(runner, "reconnectSource").mockResolvedValue(null);
  const catalog = spyOn(AuthManager.prototype, "snapshot");
  const ready = spyOn(Readiness.prototype, "snapshot").mockResolvedValue({ checks: [], laneBusy: false });
  const idle = new SurvivalAgent(root, root).snapshot();
  const start = spyOn(SurvivalAgent.prototype, "start").mockReturnValue({ ...idle, phase: "starting" });
  try {
    const session = await fetch(`${origin}/v1/session`);
    const cookie = session.headers.get("set-cookie")!.split(";")[0]!;
    const { csrf_token } = await session.json() as { csrf_token: string };
    const post = (body: object, csrf = csrf_token, route = "reconnect") =>
      fetch(`${origin}/v1/survival-agent/${route}`, { method: "POST",
        headers: { cookie, "x-csrf-token": csrf, "content-type": "application/json" }, body: JSON.stringify(body) });
    expect((await post(request, "wrong")).status).toBe(403);
    for (const invalid of [{ run }, { ...request, hasContext: "true" }, { ...request, run: "../world" },
      { ...request, model: source.model }, { ...request, goal: source.goal }, { ...request, rememberWorld: true },
      { ...request, wikiEnabled: "true" }, { ...request, wiki: true }])
      expect((await post(invalid)).status).toBe(400);
    expect((await post({ ...source, strategy: "model", reconnect: request }, csrf_token, "start")).status).toBe(400);
    expect(verify).not.toHaveBeenCalled();
    expect((await post(request)).status).toBe(400);
    verify.mockResolvedValue(source);
    expect((await post({ ...request, hasContext: false })).status).toBe(400);
    expect((await post({ ...request, wikiEnabled: false })).status).toBe(400);
    expect((await post({ run, hasContext: true })).status).toBe(400);
    expect(catalog).not.toHaveBeenCalled();
    expect((await post(request)).status).toBe(400);
    const provider = source.model.provider;
    const auth = { status: "ready", authenticated: true, account_label: null, provider, error: null, login: null } as const;
    const entry = { id: source.model.modelId, provider, name: "Fixture", context_window: null };
    catalog.mockReturnValue({ ...auth, models: [{ ...entry, reasoning_levels: ["low"] }] });
    expect((await post(request)).status).toBe(400);
    expect(ready).not.toHaveBeenCalled();
    expect(start).not.toHaveBeenCalled();
    catalog.mockReturnValue({ ...auth, models: [{ ...entry, reasoning_levels: ["high"] }] });
    expect((await post(request)).status).toBe(202);
    expect(start).toHaveBeenCalledTimes(1);
    expect(survivalArguments(start.mock.calls[0]![0])).toEqual(["--strategy", "model", "--model", "openai-codex/fixture",
      "--reasoning", "high", "--task", source.task, source.goal, "--reconnect-from", run, "--remember-world", "--wiki"]);
  } finally {
    start.mockRestore(); ready.mockRestore(); catalog.mockRestore(); verify.mockRestore();
    await app.close(); await rm(root, { recursive: true, force: true });
  }
});

test("a failed desktop launch before joining still offers the original parent, without starting Minecraft", async () => {
  const root = await mkdtemp(join(tmpdir(), "reconnect-retry-"));
  const verify = spyOn(runner, "reconnectSource").mockResolvedValue(source);
  const agent = new SurvivalAgent(root, root);
  try {
    const input = (await reconnectLaunch(join(root, "local/survival-agent/runs"), request))!;
    // The empty fixture lacks EULA consent. Startup must stop before any actual launch.
    expect(agent.start(input)).toMatchObject({ phase: "starting", reconnectFrom: run, reconnectContext: true, wikiEnabled: true });
    await agent["active"]!.done;
    expect(agent.snapshot()).toMatchObject({ phase: "ended", result: "failed", run: null, retryReconnect: request });
    expect(agent.busy()).toBe(false);
    verify.mockResolvedValue({ ...source, hasContext: false });
    agent.start(input);
    await agent["active"]!.done;
    expect(agent.snapshot().retryReconnect).toBeUndefined();
  } finally { verify.mockRestore(); await agent.close(); await rm(root, { recursive: true, force: true }); }
});
