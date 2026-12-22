import { createHash } from "node:crypto";
import { spawnSync } from "node:child_process";
import { constants } from "node:fs";
import { lstat, open, readdir, writeFile, type FileHandle } from "node:fs/promises";
import { openEntry } from "./directory.ts";
import { macOS } from "./platform.ts";
import { basename, join } from "node:path";
import { z } from "zod";
import { REASONING_LEVELS, SURVIVAL_AGENT_GOALS, survivalModelIdentity } from "../shared/goals.ts";
import { strategicReconnect, type StrategicReconnect } from "../strategist/conversation.ts";
import { dimensions, isObservationHistory, type ObservationHistory } from "../strategist/observation-schema.ts";
import type { StrategyOptions } from "./strategy-options.ts";

const FILE = "world-memory.json";
const RECONNECT_FILE = "reconnect.json";
export const MODEL_STOP = "model-stop.json";
const MAX_BYTES = 32_768;
const digest = z.string().regex(/^[0-9a-f]{64}$/);
const position = z.object({
  tick: z.int().positive(), life: z.int().positive(), visit: z.int().positive(), dimension: dimensions,
  x: z.number(), y: z.number(), z: z.number(),
});
const cursor = z.strictObject({
  ...position.shape, actorSeq: z.int().positive(), hostSeq: z.int().positive(),
});
const receipt = z.strictObject({
  v: z.literal(1), perception: z.literal("ordinary"), sharing: z.literal("selected-model-on-opt-in"),
  cursor, save: digest, seal: digest,
});
const cleanExit = z.object({ code: z.literal(0), signal: z.null() });
const closure = z.object({
  startedAt: z.iso.datetime(), finishedAt: z.iso.datetime(), rememberWorld: z.literal(true),
  executionSlot: z.enum(["primary", "parallel"]),
  world: z.object({ type: z.literal("vanilla"), fresh: z.boolean(),
    parentRun: z.string().optional(), crashAutosave: z.never().optional() }),
  claimScope: z.enum(["fresh-attempt", "continuation-chain"]),
  status: z.enum(["interrupted", "won", "unverified"]),
  strategy: z.object({ strategy: z.literal("model"), admission: z.literal("admitted"), drain: z.literal("closed") }),
  exits: z.object({ client: cleanExit, server: cleanExit, recorder: cleanExit }),
  lifecycle: z.object({ evidenceReadable: z.literal(true), savedDeaths: z.object({ agreesWithObserved: z.literal(true) }) }),
  progress: position.extend({ alive: z.literal(true) }),
});

// Reconnect is narrower than a continuation. It belongs to the exact task,
// model, credential and execution slot, even without optional world history.
const selection = z.object({
  strategy: z.literal("model"), model: z.string(), task: z.string().min(1).max(2048).nullable(),
  selection: z.strictObject({ provider: z.string(), modelId: z.string(), reasoning: z.enum(REASONING_LEVELS).optional() }),
  // Keep the original checksum for v1 records that predate wiki access.
  wikiEnabled: z.boolean().optional(),
});
const request = z.object({
  goal: z.enum(SURVIVAL_AGENT_GOALS), executionSlot: closure.shape.executionSlot,
  rememberWorld: z.boolean().default(false), strategy: selection.extend({ wikiEnabled: z.boolean().default(false) }),
});
const networkSaved = z.object({
  v: z.literal(1), kind: z.literal("network"), stage: z.literal("saved"), serverSaved: z.literal(true),
});
const interrupted = closure.extend({
  ...request.shape, strategy: selection.extend({ ...closure.shape.strategy.shape, failureKind: z.literal("network") }),
  modelStop: networkSaved, status: z.literal("interrupted"), finalStage: z.literal("playing"),
  operatorStop: z.never().optional(),
  progress: position.partial({ x: true, y: true, z: true, dimension: true })
    .extend({ alive: z.boolean(), won: z.literal(false), goal: z.enum(SURVIVAL_AGENT_GOALS) }),
});
const reconnectProof = z.strictObject({ v: z.literal(1), save: digest, seal: digest, hasContext: z.boolean() });
const reconnectData = z.strictObject({
  v: z.literal(1), account: digest,
  context: z.strictObject({
    cursor, history: z.custom<ObservationHistory>(isObservationHistory), strategy: strategicReconnect,
  }).optional(),
});
function accountBinding(run: string, scope: string) {
  return createHash("sha256").update(run).update(scope).digest("hex");
}

/** The strategist receives only portable observations. Identity, save data and
 * proof of closure stay in the runner. Call finish after both journals drain. */
export interface WorldMemory {
  initial?: ObservationHistory;
  reconnect?: StrategicReconnect;
  finish(history: ObservationHistory, point: Omit<z.input<typeof cursor>, "dimension"> & { dimension: string },
    strategy?: StrategicReconnect): void;
}

function aligned(end: z.infer<typeof closure> | z.infer<typeof interrupted>, point: z.infer<typeof cursor>) {
  const p = end.progress;
  return p.alive && p.tick === point.tick && p.life === point.life && p.visit === point.visit && p.dimension === point.dimension &&
    (["x", "y", "z"] as const).every(axis => p[axis] !== undefined && Math.round(p[axis] * 10) / 10 === point[axis]);
}

// Darwin cannot walk /dev/fd/N. List just the names on the pinned
// directory handle, then open each component relative to it in this process.
function listPinned(fd: number): string[] {
  const child = spawnSync("/usr/bin/python3", ["-I", "-S", "-c",
    "import json,os; print(json.dumps(os.listdir(3)))"], {
    stdio: ["ignore", "pipe", "ignore", fd], timeout: 3000,
    env: { PATH: "/usr/bin:/bin" }, encoding: "utf8", maxBuffer: 8 << 20,
  });
  if (child.status !== 0 || child.error) throw new Error("Cannot list saved world.");
  return z.array(z.string()).parse(JSON.parse(child.stdout));
}

// Hash the complete, closed save as opaque bytes, including names and empty
// directories. Never parse the world for observations. Pin each directory
// during traversal and fail closed on a link, mutation or oversized workload.
async function saveIdentity(world: string | number, signal?: AbortSignal) {
  const timeout = AbortSignal.timeout(30_000);
  const hash = createHash("sha256");
  const buffer = Buffer.alloc(256 * 1024);
  async function visit(handle: FileHandle, name: string, device?: number) {
    try {
      timeout.throwIfAborted();
      signal?.throwIfAborted();
      const stat = await handle.stat();
      device ??= stat.dev;
      if (stat.uid !== process.getuid?.() || stat.dev !== device ||
          !(stat.isDirectory() || name && stat.isFile() && stat.nlink === 1)) throw new Error("Unsafe saved world.");
      hash.update(JSON.stringify([name, stat.isDirectory() ? null : stat.size]));
      if (stat.isDirectory()) {
        const names = macOS ? listPinned(handle.fd) : await readdir(`/proc/self/fd/${handle.fd}`);
        for (const child of names.sort()) await visit(await openEntry(handle.fd, child), `${name}/${child}`, device);
      } else {
        let offset = 0;
        while (offset < stat.size) {
          timeout.throwIfAborted();
          signal?.throwIfAborted();
          const { bytesRead } = await handle.read(buffer, 0, Math.min(buffer.length, stat.size - offset), offset);
          if (!bytesRead) throw new Error("Incomplete saved world.");
          hash.update(buffer.subarray(0, bytesRead));
          offset += bytesRead;
        }
      }
      if ((await handle.stat()).ctimeMs !== stat.ctimeMs) throw new Error("Saved world changed.");
    } finally { await handle.close(); }
  }
  if (typeof world === "string") {
    await visit(await open(world, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_DIRECTORY), "");
  } else {
    const server = await openEntry(world, "server", "directory");
    try {
      const stat = await server.stat();
      if (stat.uid !== process.getuid?.()) throw new Error("Unsafe saved run.");
      await visit(await openEntry(server.fd, "world", "directory"), "", stat.dev);
    } finally { await server.close(); }
  }
  return hash.digest("hex");
}

function checksum(run: string, end: object, fields: object, text: string) {
  return createHash("sha256").update(JSON.stringify([run, end, fields])).update(text).digest("hex");
}

export function collectWorldMemory() {
  let final: { text: string; point: z.infer<typeof cursor>; strategy?: StrategicReconnect } | undefined;
  const bridge: WorldMemory = {
    finish(history, point, strategy) {
      const checked = cursor.safeParse(point);
      final = checked.success && isObservationHistory(history) ?
        { text: JSON.stringify(history), point: checked.data, strategy: strategicReconnect.safeParse(strategy).data } : undefined;
    },
  };
  return {
    bridge,
    async prepareReconnect(dir: string, outcome: unknown, playerFile: string, account?: string) {
      const end = interrupted.safeParse(outcome);
      if (!end.success || end.data.goal !== end.data.progress.goal || !account || !digest.safeParse(account).success) return;
      if (!/^[a-f0-9-]{36}\.json$/.test(playerFile)) return;
      const player = await lstat(join(dir, "server/world/playerdata", playerFile.replace(/\.json$/, ".dat")));
      if (!player.isFile() || !player.size || player.nlink !== 1 || player.uid !== process.getuid?.()) return;
      const run = basename(dir);
      const context = final?.strategy && aligned(end.data, final.point) ?
        { cursor: final.point, history: JSON.parse(final.text), strategy: final.strategy } : undefined;
      const text = JSON.stringify({ v: 1, account: accountBinding(run, account), context });
      if (Buffer.byteLength(text) > MAX_BYTES * 2) return;
      const fields = { v: 1, save: await saveIdentity(join(dir, "server/world")), hasContext: !!context } as const;
      // Publishing the closed receipt commits this file. A partial write or
      // interrupted shutdown can never enable Reconnect.
      await writeFile(join(dir, RECONNECT_FILE), text, { mode: 0o600, flag: "wx" });
      return { ...fields, seal: checksum(run, end.data, fields, text) };
    },
    async prepare(dir: string, outcome: unknown, save?: string) {
      const end = closure.safeParse(outcome);
      if (!final || !end.success || !aligned(end.data, final.point)) return;
      const { text } = final;
      if (Buffer.byteLength(text) > MAX_BYTES) return;
      const fields = { v: 1, perception: "ordinary", sharing: "selected-model-on-opt-in",
        cursor: final.point, save: save ?? await saveIdentity(join(dir, "server/world")) } as const;
      return {
        receipt: { ...fields, seal: checksum(basename(dir), end.data, fields, text) },
        publish: () => writeFile(join(dir, FILE), text, { mode: 0o600, flag: "wx" }),
      };
    },
  };
}

type ReadPrivateFile = (name: string, maxBytes: number, privateMode: boolean) => Promise<string | null | undefined>;

/** Call only on the exact closed run. A checkpoint never carries this file. */
export function closedReconnect(run: string, declaration: unknown, outcome: unknown, proof: unknown) {
  const end = interrupted.safeParse(outcome), parsed = reconnectProof.safeParse(proof);
  const declared = request.safeParse(declaration), recorded = request.safeParse(outcome);
  if (!parsed.success || !end.success || !declared.success || !recorded.success ||
      JSON.stringify(declared.data) !== JSON.stringify(recorded.data)) return;
  const binding = end.data, { seal, ...fields } = parsed.data;
  const marker = networkSaved.extend({ reconnectable: z.literal(true), hasContext: z.literal(fields.hasContext) });
  if (!z.object({ modelStop: marker }).safeParse(outcome).success || binding.progress.goal !== binding.goal) return;
  const { goal, strategy, rememberWorld, executionSlot } = declared.data;
  try { if (survivalModelIdentity(strategy.selection) !== strategy.model) return; } catch { return; }
  const task = strategy.task ?? undefined;
  async function read(reader: ReadPrivateFile) {
    const stop = await reader(MODEL_STOP, 1024, true);
    if (!stop || !marker.safeParse(JSON.parse(stop)).success) return;
    const text = await reader(RECONNECT_FILE, MAX_BYTES * 2, true);
    if (!text || checksum(run, binding, fields, text) !== seal) return;
    const data = reconnectData.safeParse(JSON.parse(text));
    if (!data.success || !!data.data.context !== fields.hasContext ||
        data.data.context && !aligned(binding, data.data.context.cursor)) return;
    return data.data;
  }
  return {
    request: { goal, model: strategy.selection, task, rememberWorld, wikiEnabled: strategy.wikiEnabled, hasContext: fields.hasContext },
    matches(slot: string, options: StrategyOptions, remember: boolean, wikiEnabled = false) {
      return slot === executionSlot && options.task === task && remember === rememberWorld && wikiEnabled === strategy.wikiEnabled &&
        survivalModelIdentity(options.model) === strategy.model && options.model.reasoning === strategy.selection.reasoning;
    },
    async available(reader: ReadPrivateFile, world: string | number | undefined, signal: AbortSignal) {
      return executionSlot === "primary" && !!await read(reader) && (world === undefined || await saveIdentity(world, signal) === fields.save);
    },
    async scope(reader: ReadPrivateFile) {
      const expected = (await read(reader))?.account;
      if (expected) return (candidate?: string) =>
        !!candidate && digest.safeParse(candidate).success && accountBinding(run, candidate) === expected;
    },
    async restore(reader: ReadPrivateFile, copy: string, signal: AbortSignal, account?: string) {
      if (!account || !digest.safeParse(account).success) return;
      const data = await read(reader);
      if (!data || accountBinding(run, account) !== data.account || await saveIdentity(copy, signal) !== fields.save) return;
      return { initial: data.context?.history, reconnect: data.context?.strategy };
    },
  };
}

/** Called only after regular continuation admission and a confirmed save.
 * The final close receipt binds one optional file to one branch and lane. */
export function closedWorldMemory(run: string, outcome: unknown, proof: unknown) {
  const end = closure.safeParse(outcome), parsed = receipt.safeParse(proof);
  if (!parsed.success || !end.success || !aligned(end.data, parsed.data.cursor)) return;
  const binding = end.data;
  const { seal, ...fields } = parsed.data;
  async function read(reader: ReadPrivateFile) {
    const text = await reader(FILE, MAX_BYTES, true);
    if (!text || checksum(run, binding, fields, text) !== seal) return;
    const history: unknown = JSON.parse(text);
    return isObservationHistory(history) ? history : undefined;
  }
  return {
    async restore(reader: ReadPrivateFile, copy: string, slot: string, signal: AbortSignal) {
      if (binding.executionSlot !== slot) return;
      const history = await read(reader);
      if (history && await saveIdentity(copy, signal) === fields.save) return history;
    },
    async preserve(reader: ReadPrivateFile, staging: string) {
      const history = await read(reader);
      if (history) await writeFile(join(staging, FILE), JSON.stringify(history), { mode: 0o600, flag: "wx" });
    },
  };
}
