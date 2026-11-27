import { randomBytes, timingSafeEqual } from "node:crypto";
import { z } from "zod";
import { bedWarsViewCss, bedWarsViewHtml, bedWarsViewJs } from "./view-page.ts";

export interface BedWarsViewModel { id: string; name: string }
export interface BedWarsViewSlot {
  id: string;
  name: string;
  team: string;
  color: string;
  modelId: string | null;
  status: string;
  life?: string;
  usage?: { requests: number; input: number; cacheRead: number; cacheWrite: number; output: number };
  frameAt?: number | null;
}
export interface BedWarsViewSnapshot {
  matchId: string;
  phase: string;
  status: string;
  configurable: boolean;
  slots: BedWarsViewSlot[];
  winner?: string | null;
  totalRequests?: number;
}
export interface BedWarsViewFrame {
  bytes: Uint8Array;
  contentType: "image/png" | "image/jpeg";
  capturedAt: number;
}
export interface BedWarsViewSelection { slotId: string; modelId: string }
export interface BedWarsViewOptions {
  models: readonly BedWarsViewModel[];
  snapshot(): BedWarsViewSnapshot;
  frame(slotId: string): Promise<BedWarsViewFrame | null>;
  start?(selections: BedWarsViewSelection[]): Promise<void>;
  stop(): Promise<void>;
  port?: number;
}

const selectionsSchema = z.object({ selections: z.array(z.object({
  slotId: z.string().min(1).max(128), modelId: z.string().min(1).max(256),
}).strict()).length(4) }).strict();

function equalToken(left: string, right: string): boolean {
  const a = Buffer.from(left), b = Buffer.from(right);
  return a.length === b.length && timingSafeEqual(a, b);
}

/** A match-owned local operator surface. Only its host receives gameplay commands. */
export function startBedWarsView(options: BedWarsViewOptions) {
  const token = randomBytes(32).toString("hex");
  const cookieName = `gh_bw_${randomBytes(6).toString("hex")}`;
  const sessions = new Map<string, { csrf: string; expires: number }>();
  const models = options.models.map(model => ({ ...model }));
  const frameReads = new Set<string>();
  const commands = new Set<Promise<void>>();
  let starting = false, stopping: Promise<void> | null = null, closed = false;
  let origin = "";
  const headers = {
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Cross-Origin-Resource-Policy": "same-origin",
    "X-Frame-Options": "DENY",
    "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' blob:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
  };
  const json = (value: unknown, status = 200) => Response.json(value, { status, headers });
  const error = (status: number, message: string) => json({ error: message }, status);
  const text = (body: string, contentType: string) => new Response(body, {
    headers: { ...headers, "Content-Type": contentType },
  });
  function session(request: Request) {
    const prefix = `${cookieName}=`;
    const id = request.headers.get("cookie")?.split(";").map(part => part.trim())
      .find(part => part.startsWith(prefix))?.slice(prefix.length);
    const value = id && sessions.get(id);
    return value && value.expires > Date.now() ? { id, ...value } : null;
  }
  function track(work: Promise<void>) {
    commands.add(work);
    void work.finally(() => commands.delete(work)).catch(() => {});
    return work;
  }
  const server = Bun.serve({
    hostname: "127.0.0.1", port: options.port ?? 0, maxRequestBodySize: 16 * 1024,
    async fetch(request) {
      try {
        const url = new URL(request.url);
        const requestOrigin = request.headers.get("origin");
        if (closed) return error(503, "Viewer closed");
        if (url.origin !== origin || request.headers.get("host") !== new URL(origin).host ||
          requestOrigin !== null && requestOrigin !== origin || request.headers.get("sec-fetch-site") === "cross-site")
          return error(403, "This viewer accepts only its local origin");
        if (request.method === "GET") {
          if (url.pathname === "/") return text(bedWarsViewHtml, "text/html; charset=utf-8");
          if (url.pathname === "/view.js") return text(bedWarsViewJs, "text/javascript; charset=utf-8");
          if (url.pathname === "/view.css") return text(bedWarsViewCss, "text/css; charset=utf-8");
        }
        let current = session(request);
        if (request.method === "POST" && url.pathname === "/api/session") {
          if (!current) {
            if (!equalToken(request.headers.get("authorization") ?? "", `Bearer ${token}`))
              return error(401, "Open the private viewer link from the match runner");
            for (const [id, entry] of sessions) if (entry.expires <= Date.now()) sessions.delete(id);
            if (sessions.size >= 8) return error(429, "Viewer session limit reached");
            current = { id: randomBytes(32).toString("hex"), csrf: randomBytes(32).toString("hex"),
              expires: Date.now() + 8 * 60 * 60 * 1000 };
            sessions.set(current.id, current);
          }
          const response = json({ csrf: current.csrf, models });
          response.headers.set("Set-Cookie", `${cookieName}=${current.id}; HttpOnly; SameSite=Strict; Path=/; Max-Age=28800`);
          return response;
        }
        if (!current) return error(401, "Viewer session required");
        if (request.method === "GET" && url.pathname === "/api/state") return json(options.snapshot());
        const frameMatch = /^\/api\/frame\/([^/]+)$/.exec(url.pathname);
        if (request.method === "GET" && frameMatch) {
          const slotId = decodeURIComponent(frameMatch[1]!);
          if (!options.snapshot().slots.some(slot => slot.id === slotId)) return error(404, "Player slot unavailable");
          if (frameReads.has(slotId)) return error(429, "Player frame request already pending");
          frameReads.add(slotId);
          try {
            const frame = await options.frame(slotId);
            if (!frame) return new Response(null, { status: 204, headers });
            if (frame.bytes.length > 9 * 1024 * 1024 || !Number.isFinite(frame.capturedAt) || frame.capturedAt <= 0 ||
              !["image/png", "image/jpeg"].includes(frame.contentType)) return error(503, "Player frame unavailable");
            return new Response(Buffer.from(frame.bytes), { headers: { ...headers, "Content-Type": frame.contentType,
              "X-Frame-At": String(frame.capturedAt) } });
          } finally { frameReads.delete(slotId); }
        }
        if (request.method !== "POST") return error(404, "Route unavailable");
        if (!equalToken(request.headers.get("x-csrf-token") ?? "", current.csrf))
          return error(403, "Viewer command token required");
        if (url.pathname === "/api/start") {
          const input = selectionsSchema.safeParse(await request.json());
          if (!input.success) return error(400, "Choose a model for each of the four slots");
          const snapshot = options.snapshot();
          if (!options.start || starting || !snapshot.configurable) return error(409, "Match configuration is closed");
          const slots = new Set(snapshot.slots.map(slot => slot.id));
          if (slots.size !== 4 || new Set(input.data.selections.map(selection => selection.slotId)).size !== 4 ||
            input.data.selections.some(selection => !slots.has(selection.slotId) || !models.some(model => model.id === selection.modelId)))
            return error(400, "The selected slot or model is unavailable");
          starting = true;
          try { await track(options.start(input.data.selections)); }
          finally { starting = false; }
          return json({ accepted: true });
        }
        if (url.pathname === "/api/stop") {
          const input = z.object({}).strict().safeParse(await request.json());
          if (!input.success) return error(400, "Stop takes an empty request");
          stopping ??= track(options.stop()).finally(() => { stopping = null; });
          await stopping;
          return json({ accepted: true });
        }
        return error(404, "Route unavailable");
      } catch {
        return error(503, "Match operation failed. Inspect the runner status before retrying.");
      }
    },
  });
  origin = `http://127.0.0.1:${server.port}`;
  return {
    url: `${origin}/#token=${token}`,
    origin,
    async close() {
      if (closed) return;
      closed = true;
      sessions.clear();
      await server.stop(true);
      await Promise.allSettled([...commands]);
    },
  };
}
