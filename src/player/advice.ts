import { closeSync, constants, fstatSync, openSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { isIP } from "node:net";
import type { Observation, Position } from "./link.ts";

type Status = "sent" | "recommended" | "abstained" | "expired" | "stale" | "cancelled" | "error";
export interface AdvisoryEvent {
  request: number;
  basisTick: number;
  candidates: string[];
  defaultId: string;
  status: Status;
  latencyMs: number;
  selectedId?: string;
  confidence?: number;
}
interface Options {
  authDirectory?: string;
  report?: (event: AdvisoryEvent) => void;
  env?: NodeJS.ProcessEnv;
  request?: (url: string, init: RequestInit & { proxy?: string }) => Promise<Response>;
  now?: () => number;
}

// Read only once at host construction. A missing or unreadable optional key
// cannot put the player on the network path.
function keyFromFile(dir: string): string | undefined {
  let fd;
  try {
    fd = openSync(
      join(dir, "typesafe-api-key.txt"),
      constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
    );
    const stat = fstatSync(fd);
    if (
      !stat.isFile() ||
      stat.uid !== process.getuid?.() ||
      stat.nlink !== 1 ||
      stat.mode & 0o077 ||
      stat.size > 4096
    )
      return;
    const line = readFileSync(fd, "utf8")
      .split(/\r?\n/)
      .map((s) => s.trim())
      .find((s) => s && !s.startsWith("#"));
    return line?.replace(/^TYPESAFE_API_KEY\s*=\s*/, "").replace(/^["']|["']$/g, "");
  } catch {
    return;
  } finally {
    if (fd !== undefined) closeSync(fd);
  }
}

export function resolveSystemOneConfig(authDirectory: string) {
  const config = configuration({authDirectory});
  return config ? {apiKey:config.key} : null;
}

function configuration(options: Options) {
  const env = options.env ?? process.env;
  const dir = options.authDirectory ?? env.GAMEHARNESS_DATA_DIR ?? join(import.meta.dir, "../../local/runtime");
  const key = env.TYPESAFE_API_KEY?.trim() || keyFromFile(dir);
  const model = env.TYPESAFE_JEV_MODEL?.trim() || "jev-latest";
  if (
    !key ||
    !/^[!-~]{1,4096}$/.test(key) ||
    !/^[a-zA-Z0-9._/-]{1,96}$/.test(model) ||
    (key.length >= 8 && model.includes(key))
  )
    return;
  const url = URL.parse(env.TYPESAFE_API_URL?.trim() || "https://api.typesafe.ai/v1/systemone");
  if (!url || url.username || url.password || !["http:", "https:"].includes(url.protocol)) return;
  const local =
    ["localhost", "[::1]"].includes(url.hostname) ||
    (isIP(url.hostname) === 4 && /^(127|10|192\.168|172\.(1[6-9]|2\d|3[01]))\./.test(url.hostname));
  const proxy = local
    ? undefined
    : env.HTTPS_PROXY || env.https_proxy || env.HTTP_PROXY || env.http_proxy || undefined;
  return { key, model, url: url.href, proxy };
}

// No passthrough of objective text, option IDs, rejection reasons, world
// coordinates or custom names. Extend the vocabulary alongside new skills.
const verbs = new Set(
  "recover inspect mine attack hunt craft approach explore travel collect retreat eat use equip place smelt trade defend enter".split(
    " ",
  ),
);
const subjects = new Set(
  (
    "logs stone cobblestone deepslate cobbled_deepslate blackstone gravel flint stick dirt sand netherrack " +
    "coal raw_iron iron_ingot diamond gold_ingot raw_gold apple baked_potato chest spawner chicken string feather " +
    "crafting_table furnace torch shield bow arrow bread cooked_beef cooked_porkchop cooked_mutton " +
    "blaze blaze_rod blaze_powder enderman ender_pearl ender_eye piglin skeleton zombie creeper spider " +
    "lava water soul_sand soul_fire fire obsidian nether_bricks stone_bricks end_portal_frame end_portal nether_portal"
  ).split(" "),
);
for (const mineral of ["coal", "diamond", "iron", "gold"])
  for (const prefix of ["", "deepslate_"]) subjects.add(prefix + mineral + "_ore");
for (const wood of ["oak", "dark_oak", "birch", "spruce", "acacia", "cherry", "mangrove", "pale_oak", "jungle"])
  for (const part of ["log", "planks", "wood"]) subjects.add(wood + "_" + part);
for (const material of ["wooden", "stone", "iron", "diamond", "netherite", "golden"])
  for (const tool of ["sword", "axe", "pickaxe", "shovel"]) subjects.add(material + "_" + tool);

function subject(value?: string | null) {
  return value && subjects.has(value) ? value : undefined;
}

function relative(origin: Position, at: Position) {
  const offsets = [at.x - origin.x, at.y - origin.y, at.z - origin.z];
  if (!offsets.every(Number.isFinite)) return;
  return offsets.map((n) => Math.max(-64, Math.min(64, Math.round(n))));
}

function ballot(s: Observation) {
  if (
    ![s.health, s.food, s.x, s.y, s.z].every(Number.isFinite) ||
    s.health <= 0 ||
    ![s.tick, s.life, s.visit, s.revision].every(Number.isSafeInteger) ||
    s.choices.length < 2
  )
    return;
  const offered = s.choices.slice(0, 8);
  if (new Set(offered.map((c) => c.id)).size !== offered.length) return;
  const criteria: Record<string, string> = {};
  const ids = new Map<string, string>();
  for (const c of offered) {
    if (typeof c.id !== "string" || !c.id || !c.verb || !verbs.has(c.verb) || !Number.isFinite(c.score)) return;
    const alias = "option" + (ids.size + 1);
    const offset = c.at && relative(s, c.at);
    criteria[alias] = [c.verb, subject(c.subject), offset && "relative XYZ " + offset.join(" ")]
      .filter(Boolean)
      .join(" ");
    ids.set(alias, c.id);
  }
  if (new Set(Object.values(criteria)).size === 1) return;
  const highest = offered.reduce((a, b) => (a.score >= b.score ? a : b));
  const state = {
    health: s.health,
    food: s.food,
    preferred: [...ids.entries()].find(([, id]) => id === highest.id)?.[0],
    dimension: ["minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"].includes(s.dimension)
      ? s.dimension
      : undefined,
    inventory: Object.fromEntries(
      Object.entries(s.inventory)
        .filter(([id, n]) => subject(id) && Number.isSafeInteger(n) && n > 0)
        .slice(0, 36),
    ),
    contacts: s.contacts.slice(0, 10).map((c) => ({
      kind: subject(c.kind),
      offset: relative(s, c.position),
      hostile: c.hostile === true,
      attacking: c.attacking === true,
      drop: subject(c.drop),
    })),
    terrain: s.landmarks
      .filter((site) => subject(site.id) && Number.isSafeInteger(site.age) && site.age >= 0)
      .slice(0, 8)
      .map((site) => ({ kind: site.id, offset: relative(s, site.cell), age: site.age })),
  };
  const question = {
    type: "choice",
    instructions:
      "Recommend the best immediate Survival action. Prefer a safe gain, timely pickup or useful new approach. " +
      "Avoid exposed attacks and hazards. The preferred option is the local player’s current best judgment. " +
      "Change it only for a tactical benefit. The player independently verifies the action.",
    criteria,
  };
  const scope = JSON.stringify([
    s.life,
    s.visit,
    s.dimension,
    s.revision,
    s.health,
    s.food,
    offered.map((c) => [c.id, c.verb, c.subject, c.at]).sort(),
    Object.entries(s.inventory).sort(),
    s.contacts.map((c) => [c.id, c.kind, c.attacking, c.hostile, c.drop]).sort(),
  ]);
  return { state, question, ids, scope, defaultId: highest.id };
}
type Ballot = NonNullable<ReturnType<typeof ballot>>;

// Enforce a limit even if the response is chunked or compressed. A
// speculative ranking should never occupy the host parsing large data.
async function boundedResponse(response: Response): Promise<unknown> {
  const reader = response.body?.getReader();
  if (!reader) throw new Error("Missing advisory response");
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let text = "",
    bytes = 0;
  try {
    for (;;) {
      const part = await reader.read();
      if (part.done) break;
      bytes += part.value.byteLength;
      if (bytes > 16_384) throw new Error("Oversized advisory response");
      text += decoder.decode(part.value, { stream: true });
    }
    return JSON.parse(text + decoder.decode());
  } finally {
    await reader.cancel().catch(() => {});
  }
}

export class Advice {
  readonly #config;
  readonly #now;
  readonly #request;
  readonly #stop = new AbortController();
  readonly #signal;
  #pending?: Promise<void>;
  #active?: AbortController;
  #scope?: string;
  #origin?: Position;
  #lastTick = -1;
  #lastAt = -Infinity;
  #calls = 0;
  #errors = 0;
  #nextAt = -Infinity;

  constructor(
    signal: AbortSignal,
    private readonly options: Options = {},
  ) {
    this.#config = configuration(options);
    this.#signal = AbortSignal.any([signal, this.#stop.signal]);
    this.#now = options.now ?? (() => performance.now());
    this.#request = options.request ?? fetch;
  }

  stats() {
    return {
      enabled: !!this.#config,
      model: this.#config?.model ?? null,
      calls: this.#calls,
      errors: this.#errors,
    };
  }

  observe(st: Observation, accept: (id: string, confidence: number) => void): void {
    if (!this.#config || this.#signal.aborted) return;
    let next;
    try {
      next = ballot(st);
    } catch {
      this.#active?.abort();
      return;
    }
    const now = this.#now();
    const p = this.#origin;
    const displaced = p && Math.hypot(p.x - st.x, p.y - st.y, p.z - st.z) > 4;
    if (
      this.#active &&
      (!next ||
        displaced ||
        next.scope !== this.#scope ||
        st.tick < this.#lastTick ||
        st.tick - this.#lastTick > 24 ||
        now - this.#lastAt >= 1200)
    )
      this.#active.abort();
    if (
      !next ||
      this.#pending ||
      now < this.#nextAt ||
      (next.scope === this.#scope && !displaced && now - this.#lastAt < 3000)
    )
      return;
    this.#active = new AbortController();
    this.#lastAt = now;
    this.#lastTick = st.tick;
    this.#origin = { x: st.x, y: st.y, z: st.z };
    this.#nextAt = now + 600;
    this.#scope = next.scope;
    const signal = AbortSignal.any([this.#signal, this.#active.signal, AbortSignal.timeout(1200)]);
    this.#pending = this.#ask(next, signal, accept).finally(() => {
      this.#pending = undefined;
      this.#active = undefined;
    });
  }

  async #ask(b: Ballot, signal: AbortSignal, accept: (id: string, confidence: number) => void) {
    const { key, model, url, proxy } = this.#config!;
    const body = JSON.stringify({ model, state: b.state, questions: { tactic: b.question } });
    if (key.length >= 8 && body.includes(key)) return;
    const request = ++this.#calls;
    const report = (status: Status, selectedId?: string, confidence?: number) => {
      try {
        this.options.report?.({
          request,
          status,
          basisTick: this.#lastTick,
          candidates: [...b.ids.values()],
          defaultId: b.defaultId,
          latencyMs: Math.round(this.#now() - this.#lastAt),
          selectedId,
          confidence,
        });
      } catch {
        // A failed optional observer must not cause another dispatch.
      }
    };
    try {
      report("sent");
      const response = await this.#request(url, {
        method: "POST",
        body,
        redirect: "error",
        signal,
        headers: { "Content-Type": "application/json", Authorization: "Bearer " + key },
        ...(proxy ? { proxy } : {}),
      });
      if (!response.ok) {
        await response.body?.cancel();
        throw new Error("Optional advisory service declined");
      }
      const result = (await boundedResponse(response)) as {
        answers?: {
          tactic?: { type?: string; choice?: string; confidence?: number; probabilities?: Record<string, number> };
        };
      };
      signal.throwIfAborted();
      if (this.#now() - this.#lastAt >= 1200) return report("expired");
      const answer = result?.answers?.tactic;
      const alias = answer?.choice;
      const id = alias && b.ids.get(alias);
      const confidence =
        answer?.confidence === undefined && alias ? answer?.probabilities?.[alias] : answer?.confidence;
      if (
        !id ||
        !answer ||
        (answer.type !== undefined && answer.type !== "choice") ||
        typeof confidence !== "number" ||
        !Number.isFinite(confidence) ||
        confidence < 0.5 ||
        confidence > 1
      )
        return report("abstained");
      accept(id, confidence);
      report("recommended", id, confidence);
    } catch {
      if (this.#signal.aborted) return report("cancelled");
      if (signal.aborted) return report(signal.reason?.name === "TimeoutError" ? "expired" : "stale");
      this.#errors++;
      this.#nextAt = this.#now() + 3000;
      report("error");
    }
  }

  async close() {
    this.#stop.abort();
    await this.#pending;
  }
}
