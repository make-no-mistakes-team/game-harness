import { constants } from "node:fs";
import { open, readdir, realpath, type FileHandle } from "node:fs/promises";
import path from "node:path";
import { createInterface } from "node:readline";
import { ordinaryRunBasename } from "../agent/crash-autosave.ts";
import { savedWorld } from "../agent/run.ts";
import { isCustomObjective, isReasoningLevel, SURVIVAL_AGENT_GOALS, type SurvivalAgentGoal, type SurvivalSlot } from "../shared/goals.ts";
import type { SurvivalReplay, SurvivalReplayPoint, SurvivalRun } from "../shared/gui.ts";
import { planRevisionSchema, type PlanRevision } from "../shared/plan.ts";
import { displayThought } from "../strategist/thought-text.ts";
import { ThoughtLog } from "./thoughts.ts";

type RecordValue = Record<string, any>;
const statuses = new Set(["won", "goal_reported", "player_task_completed", "died", "respawn_timeout", "startup_limit", "heartbeat_lost", "stalled", "goal_stalled", "interrupted", "server_exit", "client_exit", "recorder_exit", "unverified", "failed", "wall_limit", "storage_limit", "recording_limit"]);
export class HistoryFault extends Error {
  constructor(readonly status: number, readonly code: string, message: string) { super(message); }
}
const missing = () => new HistoryFault(404, "not_found", "The recorded run is unavailable.");
export const runNameValid = (run: string) => ordinaryRunBasename.test(run);
export function machineResult(outcome: RecordValue | null): string {
  if (!outcome || !statuses.has(outcome.status)) return "unknown";
  if (outcome.status !== "won") return outcome.status;
  if (outcome.claimScope === "local-lan" || outcome.goal === "custom" || outcome.verification?.verified !== true) return "unverified";
  if (outcome.goal === "beat_game") {
    const { verification, progress } = outcome;
    if (outcome.world?.fresh !== true || outcome.claimScope !== "fresh-attempt" || outcome.benchmark?.practice ||
        outcome.assistance || outcome.campaignProof === false || verification.scope !== "fresh-attempt" ||
        verification.endEntered !== true || verification.dragonKilled !== true ||
        !Number.isSafeInteger(verification.dragonKills) || verification.dragonKills <= 0 ||
        progress?.won !== true || progress.end_visited !== true || progress.credits_seen !== true) return "unverified";
  }
  return "won";
}
export function completionReport(outcome: RecordValue | null): string | undefined {
  if (outcome?.goal !== "custom" || outcome.status !== "unverified" || typeof outcome.completionReport !== "string") return;
  return displayThought(outcome.completionReport).slice(0, 400).replace(/[\p{Cc}\p{Cs}\u2028\u2029]/gu, " ").trim() || undefined;
}
export function inventory(value: unknown): Record<string, number> | null {
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  const result: Record<string, number> = {};
  for (const [id, count] of Object.entries(value)) {
    if (!/^minecraft:[a-z0-9_]{1,64}$/.test(id) || typeof count !== "number" || !Number.isSafeInteger(count) || count < 0) return null;
    result[id] = count;
  }
  return result;
}
export function slots(value: unknown, size: 41 | 5 = 41): (SurvivalSlot | null)[] | null {
  if (!Array.isArray(value) || value.length !== size) return null;
  if (value.some(s => s !== null && (!s || typeof s.id !== "string" || !/^minecraft:[a-z0-9_]{1,64}$/.test(s.id) || !Number.isSafeInteger(s.count) || s.count < 1 || s.count > 99))) return null;
  return value.map(s => s === null ? null : { id: s.id, count: s.count });
}
const number = (v: unknown, max = Infinity) => typeof v === "number" && Number.isFinite(v) && v >= 0 && v <= max ? v : null;
const deaths = (v: unknown) => Number.isSafeInteger(v) ? number(v) : null;
function ordinary(declared: RecordValue | null): declared is RecordValue {
  return !!declared && declared.schemaVersion === 1 && SURVIVAL_AGENT_GOALS.includes(declared.goal) &&
    (declared.goal !== "custom" && declared.goal !== "beat_game" || declared.strategy?.strategy === "model") &&
    (declared.goal !== "custom" || isCustomObjective(declared.strategy.task)) &&
    declared.world?.type === "vanilla" && declared.world.mode === "survival" && declared.world.difficulty === "normal" &&
    declared.campaignProof !== false && declared.claimScope !== "ore-assisted-diagnostic" && !declared.assistance &&
    typeof declared.startedAt === "string" && Number.isFinite(Date.parse(declared.startedAt));
}
function replayable(declared: RecordValue | null): declared is RecordValue {
  return !!declared && declared.schemaVersion === 1 && SURVIVAL_AGENT_GOALS.includes(declared.goal) &&
    declared.world?.type === "vanilla-lan" && declared.world.mode === "survival" && declared.claimScope === "local-lan" &&
    declared.campaignProof === false && !declared.assistance && declared.connection?.host === "127.0.0.1" &&
    ["local-lan-guest", "host-verified-official-launcher"].includes(declared.connection.auth) &&
    Number.isInteger(declared.connection.port) && declared.connection.port > 0 && declared.connection.port <= 65535 &&
    (declared.goal !== "custom" && declared.goal !== "beat_game" || declared.strategy?.strategy === "model") &&
    (declared.goal !== "custom" || isCustomObjective(declared.strategy.task)) &&
    typeof declared.startedAt === "string" && Number.isFinite(Date.parse(declared.startedAt)) || ordinary(declared);
}

export function replayPoint(progress: RecordValue, atMs: number, verified = false): SurvivalReplayPoint {
  // A native claim is provisional until the runner verifies the saved world.
  return { atMs, inventory: inventory(progress.inventory), slots: slots(progress.slots), health: number(progress.health, 20),
    food: number(progress.food, 20), deaths: deaths(progress.deaths), won: typeof progress.won === "boolean" ? verified && progress.won : null };
}
async function regular(directory: FileHandle, name: string) {
  const file = await open(`/proc/self/fd/${directory.fd}/${name}`, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  const info = await file.stat();
  if (!info.isFile() || info.uid !== process.getuid?.() || info.nlink !== 1) { await file.close(); throw missing(); }
  return file;
}
async function record(directory: FileHandle, name: string): Promise<RecordValue | null> {
  let file;
  try {
    file = await regular(directory, name);
    if ((await file.stat()).size > 16 * 1024 * 1024) return null;
    const value = JSON.parse(await file.readFile("utf8"));
    return value && typeof value === "object" && !Array.isArray(value) ? value : null;
  } catch { return null; }
  finally { await file?.close(); }
}
async function rows(directory: FileHandle, name: string, consume: (row: RecordValue) => void) {
  let file;
  try {
    file = await regular(directory, name);
    const lines = createInterface({ input: file.createReadStream({ autoClose: false }), crlfDelay: Infinity });
    try { for await (const line of lines) { try { const row = JSON.parse(line); if (row && typeof row === "object") consume(row); } catch { /* Torn line. */ } } }
    finally { lines.close(); }
  } catch { /* Older runs may not contain this evidence. */ }
  finally { await file?.close(); }
}

const PLAN_BYTES = 32 * 1024 * 1024, PLAN_LINES = 8192, PLAN_LINE_BYTES = 64 * 1024, PLAN_PAGE = 128;
type PlanCursor = {
  dev: number; ino: number; size: number; mtimeMs: number;
  offset: number; seq: number; atMs: number; life: number; exhausted: boolean;
};

// Keep the newest complete snapshots of a long campaign, never a partial
// first line. Only scan the unconsumed suffix on subsequent requests.
async function planStart(file: FileHandle, offset: number, size: number, buffer: Buffer) {
  const floor = Math.max(offset, size - PLAN_BYTES);
  if (size - floor <= PLAN_LINES) return floor;
  let lines = 0, start = floor, end = size;
  while (end > floor) {
    const length = Math.min(end - floor, buffer.length);
    end -= length;
    if ((await file.read(buffer, 0, length, end)).bytesRead !== length) throw missing();
    let before = length;
    while (before > 0) {
      const i = buffer.lastIndexOf(10, before - 1);
      if (i < 0) break;
      before = i;
      start = end + i + 1;
      if (++lines > PLAN_LINES) return start;
    }
  }
  return floor === offset ? offset : lines ? start : size;
}

function planLine(bytes: Buffer): PlanRevision | undefined {
  if (!bytes.length || bytes.length > PLAN_LINE_BYTES) return;
  let row;
  try { row = JSON.parse(bytes.toString("utf8")); } catch { return; }
  if (!Array.isArray(row?.nodes) || row.nodes.length > 96) return;
  const parsed = planRevisionSchema.safeParse(row);
  if (!parsed.success) return;
  for (const n of parsed.data.nodes) {
    if (displayThought(n.id) !== n.id) return;
    n.label = displayThought(n.label);
  }
  return parsed.data;
}

async function planPage(file: FileHandle, cursor: PlanCursor, after: number, sameWindow: boolean) {
  const items: PlanRevision[] = [];
  if (cursor.offset === cursor.size) return items;
  const buffer = Buffer.allocUnsafe(Math.min(cursor.size - cursor.offset, 2 * PLAN_LINE_BYTES));
  let position = sameWindow ? cursor.offset : await planStart(file, cursor.offset, cursor.size, buffer);
  let pending = 0, discarding = false;
  while (position < cursor.size) {
    const length = Math.min(buffer.length - pending, cursor.size - position);
    const { bytesRead } = await file.read(buffer, pending, length, position);
    if (!bytesRead) throw missing();
    position += bytesRead;
    const bytes = buffer.subarray(0, pending + bytesRead);
    let start = 0, end: number;
    while ((end = bytes.indexOf(10, start)) >= 0) {
      const revision = discarding ? undefined : planLine(bytes.subarray(start, end));
      discarding = false;
      start = end + 1;
      cursor.offset = position - bytes.length + start;
      if (!revision || revision.seq <= cursor.seq || revision.atMs < cursor.atMs || revision.life < cursor.life) continue;
      cursor.seq = revision.seq;
      cursor.atMs = revision.atMs;
      cursor.life = revision.life;
      if (revision.seq > after) items.push(revision);
      if (items.length === PLAN_PAGE) return items;
    }
    // Offset commits only through the newline. A later append can finish a torn row.
    pending = bytes.length - start;
    if (pending > PLAN_LINE_BYTES) discarding = true;
    if (discarding) pending = 0;
    else if (pending && start) bytes.copyWithin(0, start);
  }
  return items;
}

/** Byte ranges are inclusive; malformed/multiple/unsatisfiable ranges are rejected. */
export function videoRange(value: string | null, size: number): { start: number; end: number } | null | false {
  if (value === null) return null;
  const match = /^bytes=(\d*)-(\d*)$/.exec(value);
  if (!match || (!match[1] && !match[2]) || size <= 0) return false;
  if (!match[1]) {
    const count = Number(match[2]);
    return Number.isSafeInteger(count) && count > 0 ? { start: Math.max(0, size - count), end: size - 1 } : false;
  }
  const start = Number(match[1]), end = match[2] ? Number(match[2]) : size - 1;
  return Number.isSafeInteger(start) && Number.isSafeInteger(end) && start < size && end >= start ? { start, end: Math.min(size - 1, end) } : false;
}

export class RunHistory {
  readonly runs: string;
  private readonly planCursors = new Map<string, PlanCursor>();
  constructor(root: string) { this.runs = path.join(root, "local/survival-agent/runs"); }
  private async directory(run: string) {
    if (!runNameValid(run)) throw new HistoryFault(400, "invalid_run", "The run identifier is invalid.");
    // Reject links in every ancestor, then pin both directory inodes for all child reads.
    if (await realpath(this.runs).catch(() => null) !== path.resolve(this.runs)) throw missing();
    let root: FileHandle | undefined;
    try {
      root = await open(this.runs, constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW);
      if ((await root.stat()).uid !== process.getuid?.()) throw missing();
      const dir = await open(`/proc/self/fd/${root.fd}/${run}`, constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW);
      if ((await dir.stat()).uid !== process.getuid?.()) { await dir.close(); throw missing(); }
      return dir;
    } catch { throw missing(); }
    finally { await root?.close(); }
  }
  private async project(run: string, dir: FileHandle, declared: RecordValue | null, outcome: RecordValue | null): Promise<SurvivalRun | null> {
    if (!replayable(declared)) return null;
    const finalized = outcome?.schemaVersion === 1 && outcome.goal === declared.goal && outcome.startedAt === declared.startedAt ? outcome : null;
    const result = declared.goal === "beat_game" && declared.world.fresh !== true && finalized?.status === "won"
      ? "unverified" : machineResult(finalized);
    const report = completionReport(finalized);
    let hasVideo = false;
    try { const video = await regular(dir, "screen.mp4"); try { hasVideo = (await video.stat()).size > 0; } finally { await video.close(); } } catch { /* No recording. */ }
    // Before the model lane existed, ordinary declarations omitted strategy.
    // Earlier model adapters (e.g. terra) still recorded their real model identity.
    const model = typeof declared.strategy?.model === "string" && declared.strategy.model.trim() ? declared.strategy.model : null;
    const reasoning = declared.strategy?.selection?.reasoning;
    const finishedAt = typeof finalized?.finishedAt === "string" ? Date.parse(finalized.finishedAt) : NaN;
    return { run, goal: declared.goal, strategy: declared.strategy?.strategy === "model" || model !== null ? "model" : "deterministic", model,
      ...(declared.goal === "custom" ? { objective: declared.strategy.task } : {}),
      ...(report ? { completionReport: report } : {}),
      ...(model && isReasoningLevel(reasoning) ? { reasoning } : {}),
      startedAt: declared.startedAt, durationMs: number(finalized?.durationMs) ?? number(finishedAt - Date.parse(declared.startedAt)),
      deaths: deaths(finalized?.lifecycle?.deaths ?? finalized?.progress?.deaths),
      result, won: result === "unknown" ? null : result === "won", continuedFrom: runNameValid(declared.world.parentRun ?? "") ? declared.world.parentRun : null,
      canContinue: finalized !== null && await this.canContinue(run), hasVideo };
  }
  async canContinue(run: string, goal?: SurvivalAgentGoal): Promise<boolean> {
    if (!runNameValid(run)) return false;
    const dir = await this.directory(run).catch(() => null);
    if (!dir) return false;
    try {
      const declaration = await record(dir, "declaration.json");
      if (!ordinary(declaration)) return false;
      if (goal === undefined) {
        // Probe a permissible destination, not a prescribed next stage. A portal retry
        // uses the original save even if a separate practice checkpoint is damaged.
        const retryPortal = declaration.goal === "nether_portal" && machineResult(await record(dir, "outcome.json")) !== "won";
        goal = retryPortal ? "nether_portal" : "custom";
      }
      await savedWorld(run, goal, new AbortController().signal, [this.runs]);
      return true;
    } catch { return false; }
    finally { await dir.close(); }
  }
  async list(goal: string | null, before: string | null): Promise<{ items: SurvivalRun[]; next: string | null }> {
    if (goal !== null && !SURVIVAL_AGENT_GOALS.includes(goal as SurvivalAgentGoal) || before !== null && !runNameValid(before))
      throw new HistoryFault(400, "invalid_request", "The history filter or cursor is invalid.");
    const names = (await readdir(this.runs).catch(() => [])).filter(runNameValid).sort().reverse();
    const items: SurvivalRun[] = [];
    for (const name of names) {
      if (before && name >= before) continue;
      let dir;
      try {
        dir = await this.directory(name);
        const declaration = await record(dir, "declaration.json");
        if (goal && declaration?.goal !== goal) continue;
        const item = await this.project(name, dir, declaration, await record(dir, "outcome.json"));
        if (item) items.push(item);
      }
      catch { /* Invalid directories are not recorded ordinary runs. */ }
      finally { await dir?.close(); }
      if (items.length === 51) break;
    }
    return { items: items.slice(0, 50), next: items.length > 50 ? items[49]!.run : null };
  }
  async replay(run: string): Promise<SurvivalReplay> {
    const dir = await this.directory(run);
    try {
      const declaration = await record(dir, "declaration.json");
      const candidate = await record(dir, "outcome.json");
      const item = await this.project(run, dir, declaration, candidate);
      if (!item) throw missing();
      const start = Date.parse(item.startedAt), timeline: SurvivalReplayPoint[] = [];
      let videoOffsetMs: number | null = null, finalProgressAt: number | null = null;
      const outcome = item.result === "unknown" ? null : candidate;
      await rows(dir, "history.jsonl", row => {
        const at = number(row.elapsedMs) ?? (typeof row.at === "string" ? number(Date.parse(row.at) - start) : null);
        if (at === null) return;
        if (row.event === "recorder_started" && videoOffsetMs === null) videoOffsetMs = at;
        if (outcome?.progress?.tick === row.tick) finalProgressAt = at;
        if (row.progress && typeof row.progress === "object") timeline.push(replayPoint(row.progress, at, item.won === true));
      });
      await rows(dir, "gui-timeline.jsonl", row => {
        if (number(row.atMs) !== null) timeline.push(replayPoint(row, row.atMs, item.won === true));
      });
      if (outcome?.progress && number(outcome.durationMs) !== null)
        timeline.push(replayPoint(outcome.progress, finalProgressAt ?? outcome.durationMs, item.won === true));
      timeline.sort((a, b) => a.atMs - b.atMs);
      // The strategist directory must itself be a real child, not a link to private data.
      let strategist;
      let thoughts: SurvivalReplay["thoughts"] = [];
      try {
        strategist = await open(`/proc/self/fd/${dir.fd}/strategist`, constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW);
        if ((await strategist.stat()).uid === process.getuid?.()) {
          const log = new ThoughtLog("", start, `/proc/self/fd/${strategist.fd}`);
          await log.poll(); thoughts = log.items;
        }
      } catch { /* Model-free and older runs have no published thoughts. */ }
      finally { await strategist?.close(); }
      return { run: item, thoughts, timeline, videoOffsetMs };
    } finally { await dir.close(); }
  }
  async plan(run: string, after: number): Promise<{ items: PlanRevision[] }> {
    const dir = await this.directory(run);
    let file: FileHandle | undefined;
    try {
      if (!replayable(await record(dir, "declaration.json"))) throw missing();
      file = await regular(dir, "plan-events.jsonl").catch((error: NodeJS.ErrnoException) => {
        if (error.code !== "ENOENT") throw missing();
        return undefined;
      });
      if (!file) return { items: [] };
      const { dev, ino, size, mtimeMs, mode } = await file.stat();
      if (mode & 0o077) throw missing();
      const last = this.planCursors.get(run);
      const resume = last && last.dev === dev && last.ino === ino && last.seq === after &&
        (size > last.size || size === last.size && mtimeMs === last.mtimeMs);
      if (resume && size === last.size && last.exhausted) return { items: [] };
      const cursor = { dev, ino, size, mtimeMs, offset: resume ? last.offset : 0, seq: resume ? last.seq : 0,
        atMs: resume ? last.atMs : 0, life: resume ? last.life : 0, exhausted: false };
      const items = await planPage(file, cursor, after, !!resume && size === last.size);
      cursor.exhausted = items.length < PLAN_PAGE;
      this.planCursors.delete(run);
      if (this.planCursors.size >= 4) this.planCursors.delete(this.planCursors.keys().next().value!);
      this.planCursors.set(run, cursor);
      return { items };
    } finally { await file?.close(); await dir.close(); }
  }
  async video(run: string, request: Request, headers: Record<string, string>): Promise<Response> {
    const dir = await this.directory(run);
    let file: FileHandle | undefined;
    try {
      if (!replayable(await record(dir, "declaration.json"))) throw missing();
      file = await regular(dir, "screen.mp4").catch(() => { throw missing(); });
      const size = (await file.stat()).size;
      if (!size) throw missing();
      const range = videoRange(request.headers.get("range"), size);
      const mediaHeaders = { ...headers, "Content-Type": "video/mp4", "Accept-Ranges": "bytes" };
      if (range === false) return new Response(null, { status: 416, headers: { ...mediaHeaders, "Content-Range": `bytes */${size}` } });
      const start = range ? range.start : 0, end = range ? range.end : size - 1;
      const responseHeaders = { ...mediaHeaders, "Content-Length": String(Math.max(0, end - start + 1)), ...(range ? { "Content-Range": `bytes ${start}-${end}/${size}` } : {}) };
      if (request.method === "HEAD" || size === 0) return new Response(null, { status: range ? 206 : 200, headers: responseHeaders });
      const pinned = file;
      let position = start, closed = false;
      const close = async () => { if (!closed) { closed = true; await pinned.close(); } };
      const stream = new ReadableStream<Uint8Array>({
        async pull(controller) {
          try {
            if (request.signal.aborted || position > end) { await close(); controller.close(); return; }
            const bytes = Buffer.allocUnsafe(Math.min(64 * 1024, end - position + 1));
            const { bytesRead } = await pinned.read(bytes, 0, bytes.length, position);
            if (!bytesRead) { await close(); controller.close(); return; }
            position += bytesRead; controller.enqueue(bytes.subarray(0, bytesRead));
            if (position > end) { await close(); controller.close(); }
          } catch (error) { await close(); controller.error(error); }
        }, cancel: close,
      });
      file = undefined;
      return new Response(stream, { status: range ? 206 : 200, headers: responseHeaders });
    } finally { await file?.close(); await dir.close(); }
  }
}
