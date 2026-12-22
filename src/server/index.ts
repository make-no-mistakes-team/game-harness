import { randomBytes, timingSafeEqual } from "node:crypto";
import { constants } from "node:fs";
import { mkdir, open, rename, rm } from "node:fs/promises";
import path from "node:path";
import { z } from "zod";
import { lockMacDesktop } from "./desktop-lock.ts";
import { AuthManager } from "../auth/manager.ts";
import { APP_PORT, DATA_DIR, PROJECT_ROOT } from "../agent/paths.ts";
import { privateJson } from "../minecraft/client.ts";
import { prepareAgentServerArtifact } from "../minecraft/server-artifact.ts";
import { REASONING_LEVELS, SURVIVAL_AGENT_GOALS } from "../shared/goals.ts";
import { modelPreferences } from "../shared/model-preferences.ts";
import { resolveSystemOneConfig } from "../strategist/system-one.ts";
import { GameArt } from "./game-art.ts";
import { AgentRequestFault, SurvivalAgent, validateStart } from "./survival-agent.ts";
import { HistoryFault, RunHistory, runNameValid } from "./history.ts";
import { reconnectLaunch, type DesktopLaunch } from "./reconnect.ts";
import { eulaAccepted, Readiness } from "./readiness.ts";

const headers = {
  "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff", "Referrer-Policy": "no-referrer",
  "X-Frame-Options": "DENY",
  "Content-Security-Policy": "default-src 'self'; script-src 'self'; style-src 'self'; font-src 'self'; img-src 'self' blob:; media-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'",
};
const empty = z.strictObject({});
const reconnectBody = z.strictObject({ run: z.string().refine(runNameValid), hasContext: z.boolean(), wikiEnabled: z.boolean().optional() });
const startBody = z.strictObject({ goal: z.enum(SURVIVAL_AGENT_GOALS), strategy: z.literal("model"),
  objective: z.string().optional(),
  continueFrom: z.string().refine(runNameValid).optional(),
  rememberWorld: z.boolean().optional(),
  wiki: z.boolean().optional(),
  model: z.strictObject({ provider: z.string().regex(/^[a-z0-9][a-z0-9._-]{0,63}$/),
    modelId: z.string().regex(/^[A-Za-z0-9][A-Za-z0-9._:/-]{0,191}$/),
    reasoning: z.enum(REASONING_LEVELS).optional() }) });
class HttpError extends Error {
  constructor(readonly status: number, readonly code: string, message: string) { super(message); }
}
async function body<T>(request: Request, schema: z.ZodType<T>): Promise<T> {
  const parsed = schema.safeParse(await request.json().catch(() => null));
  if (!parsed.success) throw new HttpError(400, "invalid_request", "Request fields are invalid.");
  return parsed.data;
}
const json = (value: unknown, status = 200) => Response.json(value, { status, headers });
function sameSecret(a: string, b: string) {
  const left = Buffer.from(a), right = Buffer.from(b);
  return left.length === right.length && timingSafeEqual(left, right);
}

async function loadModelPreferences(file: string) {
  const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK)
    .catch((error: NodeJS.ErrnoException) => {
      if (error.code !== "ENOENT" && error.code !== "ELOOP") throw error;
    });
  if (!handle) return null;
  try {
    const stat = await handle.stat();
    if (!stat.isFile() || stat.nlink !== 1 || stat.size > 64 * 1024 || stat.uid !== process.getuid?.()) return null;
    const parsed = modelPreferences.safeParse(await handle.readFile("utf8").then(JSON.parse).catch(() => null));
    return parsed.success ? parsed.data : null;
  } finally { await handle.close(); }
}

export async function createApplication({ projectRoot = PROJECT_ROOT, directory = DATA_DIR, port = APP_PORT,
    nonce = process.env.GAMEHARNESS_READY_NONCE ?? null } = {}) {
  await mkdir(directory, { recursive: true, mode: 0o700 });
  // Electron uses a new loopback origin on each launch. Model preferences
  // belong to the application data directory rather than that temporary port.
  const preferencesFile = path.join(directory, "model-preferences.json");
  let preferences = await loadModelPreferences(preferencesFile);
  let savingPreferences = Promise.resolve();
  const auth = await AuthManager.create(directory, () => {}, { autoRefreshModels: true });
  const agent = new SurvivalAgent(projectRoot, directory);
  const history = new RunHistory(projectRoot);
  const readiness = new Readiness(projectRoot, directory);
  const art = new GameArt();
  const sessions = new Map<string, { csrf: string; expires: number }>();
  const controller = new AbortController();
  let closing = false, preparing: Promise<void> | undefined, preparationError: string | null = null;
  let closeTask: Promise<void> | undefined;
  if (process.env.GAMEHARNESS_DESKTOP === "1" && (!nonce || !/^[a-f0-9]{32,64}$/.test(nonce))) {
    await auth.close();
    throw new Error("The desktop backend requires its launcher instance nonce.");
  }
  async function consent() {
    return eulaAccepted(projectRoot, directory);
  }
  const jevFile = path.join(directory, "typesafe-api-key.txt");
  async function jevStatus() {
    if (process.env.TYPESAFE_API_KEY?.trim()) return { connected: true, source: "environment" as const };
    return await resolveSystemOneConfig(directory) ? { connected: true, source: "file" as const } : { connected: false, source: null };
  }
  function session(request: Request) {
    const key = /(?:^|;\s*)gh_session=([a-f0-9]{64})(?:;|$)/.exec(request.headers.get("cookie") ?? "")?.[1];
    const value = key && sessions.get(key);
    if (value && value.expires > Date.now()) return value;
    if (key) sessions.delete(key);
  }
  function requireIdle() {
    if (agent.busy()) throw new HttpError(409, "busy", "Stop the current agent run before changing setup or authorization.");
  }
  let server: ReturnType<typeof Bun.serve>;
  try {
    server = Bun.serve({ hostname: "127.0.0.1", port, maxRequestBodySize: 64 * 1024, idleTimeout: 120,
      async fetch(request, httpServer) {
        try {
          const url = new URL(request.url), host = request.headers.get("host"), origin = request.headers.get("origin");
          if (![ `127.0.0.1:${httpServer.port}`, `localhost:${httpServer.port}` ].includes(host ?? "") ||
              origin && origin !== `http://${host}` || request.headers.get("sec-fetch-site") === "cross-site")
            throw new HttpError(403, "forbidden", "Only same-origin local requests are allowed.");
          if (request.method === "GET" && url.pathname === "/v1/ready") return json({ ready: !closing, instance: nonce });
          if (closing) throw new HttpError(503, "unavailable", "GameHarness is shutting down.");
          if (request.method === "GET" && url.pathname === "/v1/session") {
            let value = session(request), key: string | undefined;
            if (!value) {
              for (const [id, candidate] of sessions) if (candidate.expires <= Date.now()) sessions.delete(id);
              if (sessions.size >= 32) throw new HttpError(429, "busy", "Too many local browser sessions.");
              key = randomBytes(32).toString("hex");
              value = { csrf: randomBytes(32).toString("hex"), expires: Date.now() + 8 * 60 * 60_000 };
              sessions.set(key, value);
            }
            const response = json({ csrf_token: value.csrf });
            if (key) response.headers.set("Set-Cookie", `gh_session=${key}; HttpOnly; SameSite=Strict; Path=/; Max-Age=28800`);
            return response;
          }
          if (url.pathname.startsWith("/v1/")) {
            const owner = session(request);
            if (!owner) throw new HttpError(401, "unauthorized", "Open GameHarness to establish a local session.");
            if (!["GET", "HEAD"].includes(request.method) && !sameSecret(request.headers.get("x-csrf-token") ?? "", owner.csrf))
              throw new HttpError(403, "forbidden", "The local request token is missing or expired.");
            const route = `${request.method} ${url.pathname}`;
            switch (route) {
              case "GET /v1/state": return json({ auth: auth.snapshot(), eulaAccepted: await consent(),
                preparing: !!preparing, preparationError, modelPreferences: preferences });
              case "POST /v1/model-preferences": {
                const next = await body(request, modelPreferences);
                if (closing) throw new HttpError(503, "unavailable", "GameHarness is shutting down.");
                const saved = savingPreferences.then(async () => {
                  await privateJson(preferencesFile, next);
                  preferences = next;
                });
                savingPreferences = saved.catch(() => {});
                await saved;
                return new Response(null, { status: 204, headers });
              }
              case "GET /v1/survival-agent": return json(agent.snapshot());
              case "GET /v1/readiness": return json(await readiness.snapshot(agent.busy()));
              case "GET /v1/history": return json(await history.list(url.searchParams.get("goal"), url.searchParams.get("before")));
              case "GET /v1/survival-agent/thoughts": {
                const after = Number(url.searchParams.get("after") ?? 0);
                return json(agent.thoughts(url.searchParams.get("run"), Number.isSafeInteger(after) && after >= 0 ? after : 0));
              }
              case "GET /v1/jev": return json(await jevStatus());
              case "POST /v1/jev": {
                requireIdle();
                if (process.env.TYPESAFE_API_KEY?.trim()) throw new HttpError(409, "environment_key", "Jev is configured by the environment.");
                const input = await body(request, z.strictObject({ key: z.string().trim().regex(/^[\x21-\x7e]{8,512}$/) }));
                const tmp = `${jevFile}.${randomBytes(12).toString("hex")}.tmp`;
                try {
                  const file = await open(tmp, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600);
                  try { await file.writeFile(`TYPESAFE_API_KEY=${input.key}\n`); }
                  finally { await file.close(); }
                  await rename(tmp, jevFile);
                } finally { await rm(tmp, { force: true }); }
                return json(await jevStatus());
              }
              case "POST /v1/jev/remove": {
                requireIdle(); await body(request, empty);
                if (process.env.TYPESAFE_API_KEY?.trim()) throw new HttpError(409, "environment_key", "Jev is configured by the environment.");
                await rm(jevFile, { force: true });
                return json(await jevStatus());
              }
              case "GET /v1/art": {
                const png = art.png(url.searchParams.get("k") ?? "");
                if (!png) throw new HttpError(404, "not_found", "Game art is unavailable.");
                return new Response(new Uint8Array(png), { headers: { ...headers, "Content-Type": "image/png", "Cache-Control": "private, max-age=86400" } });
              }
              case "POST /v1/survival-agent/reconnect":
              case "POST /v1/survival-agent/start": {
                if (preparing) throw new HttpError(409, "busy", "Wait for Minecraft server preparation to finish.");
                requireIdle();
                const input: DesktopLaunch | null = route.endsWith("/reconnect")
                  ? await reconnectLaunch(history.runs, await body(request, reconnectBody))
                  : await body(request, startBody);
                if (!input) throw new HttpError(400, "ineligible_reconnect",
                  "Could not verify the saved world and context. Reopen History to check recovery options.");
                validateStart(input);
                if (input.continueFrom && !await history.canContinue(input.continueFrom, input.goal))
                  throw new HttpError(400, "ineligible_continuation", "This world cannot continue with the selected goal.");
                const { provider, modelId, reasoning } = input.model;
                let catalog = auth.snapshot();
                if (input.reconnect && catalog.authenticated && catalog.status === "unavailable") {
                  await auth.refreshModels();
                  catalog = auth.snapshot();
                }
                const selected = catalog.models.find(model => model.provider === provider && model.id === modelId);
                if (catalog.status !== "ready" || !catalog.authenticated || catalog.provider !== provider || !selected)
                  throw new HttpError(400, "model_unavailable", input.reconnect
                    ? "The original model is unavailable. Check your connection and account in Settings, then retry."
                    : "Choose a model from the connected account's catalog.");
                if (selected.context_limits?.inputCeiling === 0)
                  throw new HttpError(400, "unsupported_context", input.reconnect
                    ? "The original model has no usable context window. Refresh models in Settings, then retry."
                    : "This model has no usable context window. Choose another model.");
                if (reasoning && !selected.reasoning_levels.includes(reasoning))
                  throw new HttpError(400, "unsupported_reasoning", input.reconnect
                    ? "The original reasoning level is unavailable. Refresh models in Settings, then retry."
                    : "Choose a reasoning level supported by the selected model.");
                const ready = await readiness.snapshot(agent.busy());
                if (ready.laneBusy) throw new HttpError(409, "busy", "A command-line run is using Minecraft.");
                const memory = ready.checks.find(check => check.id === "memory");
                if (memory && !memory.ready) throw new HttpError(409, "memory", memory.label);
                if (ready.checks.some(check => !check.ready)) throw new HttpError(409, "not_ready", "Complete Minecraft setup before starting a run.");
                if (closing || preparing || request.signal.aborted) throw new HttpError(409, "busy", "Launch cancelled. Try again when setup is ready.");
                return json(agent.start(input), 202);
              }
              case "POST /v1/survival-agent/stop": await body(request, empty); return json(agent.stop(), 202);
              case "GET /v1/survival-agent/video": {
                if ([...url.searchParams.keys()].some(key => key !== "run") || url.searchParams.getAll("run").length > 1)
                  throw new HttpError(400, "invalid_request", "Video accepts one run identifier.");
                const response = agent.video(request, owner.expires, url.searchParams.get("run"), headers);
                httpServer.timeout(request, 0);
                return response;
              }
              case "POST /v1/server/prepare": {
                requireIdle();
                const input = await body(request, z.strictObject({ accept_eula: z.literal(true) }));
                if (preparing) throw new HttpError(409, "busy", "Minecraft server preparation is already running.");
                await privateJson(path.join(directory, "provisioning-consent.json"), {
                  eulaAccepted: input.accept_eula, minecraftVersion: "1.21.4", eulaUrl: "https://www.minecraft.net/en-us/eula",
                });
                preparationError = null;
                preparing = prepareAgentServerArtifact(projectRoot, controller.signal).then(() => {}, () => {
                  preparationError = "Could not prepare the Minecraft server. Check download access and retry.";
                }).finally(() => { preparing = undefined; });
                return json({ preparing: true }, 202);
              }
              case "POST /v1/auth/login": {
                requireIdle();
                const input = await body(request, z.strictObject({ mode: z.enum(["browser", "device"]) }));
                return json(await auth.startLogin(input.mode), 202);
              }
              case "POST /v1/auth/input": {
                const input = await body(request, z.strictObject({ login_id: z.string().min(1).max(100), value: z.string().max(8192) }));
                auth.submitInput(input.login_id, input.value); return json(auth.snapshot());
              }
              case "POST /v1/auth/cancel": {
                const input = await body(request, z.strictObject({ login_id: z.string().min(1).max(100) }));
                await auth.cancelLogin(input.login_id); return json(auth.snapshot());
              }
              case "POST /v1/auth/logout": requireIdle(); await body(request, empty); await auth.logout(); return json(auth.snapshot());
              case "POST /v1/auth/refresh": requireIdle(); await body(request, empty); await auth.refreshModels(); return json(auth.snapshot());
            }
            const replay = /^\/v1\/history\/([^/]+)(\/video|\/plan)?$/.exec(url.pathname);
            if (replay && (request.method === "GET" || request.method === "HEAD" && replay[2] === "/video")) {
              let run: string;
              try { run = decodeURIComponent(replay[1]!); }
              catch { throw new HttpError(400, "invalid_run", "The run identifier is invalid."); }
              if (replay[2] === "/plan") {
                const after = url.searchParams.get("after") ?? "0";
                if (url.searchParams.size > 1 || (url.searchParams.size && !url.searchParams.has("after")) ||
                    !/^\d{1,16}$/.test(after) || !Number.isSafeInteger(Number(after)))
                  throw new HttpError(400, "invalid_request", "Use one nonnegative plan sequence number.");
                return json(await history.plan(run, Number(after)));
              }
              return replay[2] ? await history.video(run, request, headers) : json(await history.replay(run));
            }
            throw new HttpError(404, "not_found", "API route not found.");
          }
          // Never serve arbitrary checkout paths, source, credentials or evidence.
          if (request.method !== "GET" || !(/^\/assets\/[A-Za-z0-9_.-]+$/.test(url.pathname) ||
              /^\/licenses\/[A-Za-z0-9_.-]+$/.test(url.pathname) || url.pathname === "/"))
            throw new HttpError(404, "not_found", "File not found.");
          const file = Bun.file(path.join(projectRoot, "dist/web", url.pathname === "/" ? "index.html" : url.pathname.slice(1)));
          if (!await file.exists()) throw new HttpError(404, "not_found", "Build the GameHarness UI first.");
          return new Response(file, { headers });
        } catch (error) {
          if (error instanceof HttpError || error instanceof AgentRequestFault || error instanceof HistoryFault)
            return json({ error: { code: error.code, message: error.message } }, error.status);
          return json({ error: { code: "service_failure", message: "The local operation failed. Check setup and try again." } }, 500);
        }
      },
    });
  } catch (error) { await auth.close(); throw error; }
  return { server, close() {
    if (closeTask) return closeTask;
    closing = true; controller.abort();
    closeTask = (async () => {
      await Promise.all([agent.close(), preparing, savingPreferences]);
      await auth.close();
      await server.stop(true);
      sessions.clear();
    })().catch(error => { closeTask = undefined; throw error; });
    return closeTask;
  } };
}

if (import.meta.main) {
  if (process.platform === "darwin" && process.env.GAMEHARNESS_DESKTOP === "1") lockMacDesktop(DATA_DIR);
  else if (process.env.GAMEHARNESS_LOCK_HELD !== "1") throw new Error("Start with bun run start or bun run dev so the data lock is held.");
  const app = await createApplication();
  const close = () => { void app.close().then(() => process.exit(0), () => console.error("GameHarness cleanup is unconfirmed; retry closing.")); };
  process.on("SIGINT", close); process.on("SIGTERM", close);
  if (process.env.GAMEHARNESS_DESKTOP === "1") { process.stdin.once("end", close); process.stdin.once("error", close); process.stdin.resume(); }
  const origin = `http://127.0.0.1:${app.server.port}`;
  console.log(`GameHarness listening at ${origin}`);
  if (process.env.GAMEHARNESS_READY_NONCE) console.log(`GAMEHARNESS_READY ${JSON.stringify({ nonce: process.env.GAMEHARNESS_READY_NONCE, origin })}`);
}
