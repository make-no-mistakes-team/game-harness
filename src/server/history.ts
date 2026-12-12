import { constants } from "node:fs";
import { open, readdir, realpath, type FileHandle } from "node:fs/promises";
import path from "node:path";
import { createInterface } from "node:readline";
import { ordinaryRunBasename } from "../agent/crash-autosave.ts";
import { savedWorld } from "../agent/run.ts";
import { acknowledgedGoal } from "../shared/active-goal.ts";
import { SURVIVAL_AGENT_GOALS, type SurvivalAgentGoal, type SurvivalSlot } from "../shared/goals.ts";
import type { SurvivalReplay, SurvivalReplayPoint, SurvivalRun } from "../shared/gui.ts";
import { ThoughtLog } from "./thoughts.ts";

type RecordValue = Record<string, any>;
const statuses = new Set(["won", "goal_reported", "player_task_completed", "died", "respawn_timeout", "startup_limit", "heartbeat_lost", "stalled", "goal_stalled", "interrupted", "server_exit", "client_exit", "recorder_exit", "unverified", "failed", "wall_limit", "storage_limit", "recording_limit"]);
export class HistoryFault extends Error {
  constructor(readonly status: number, readonly code: string, message: string) { super(message); }
}
const missing = () => new HistoryFault(404, "not_found", "The recorded run is unavailable.");
export const runNameValid = (run: string) => ordinaryRunBasename.test(run);
export function machineResult(outcome: RecordValue | null): string {
  return outcome && statuses.has(outcome.status) ? outcome.status === "won" && outcome.verification?.verified !== true ? "unverified" : outcome.status : "unknown";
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
    declared.world?.mode === "survival" && !declared.assistance &&
    (declared.world.type === "vanilla-lan" && declared.claimScope === "local-lan" && declared.campaignProof === false ||
      declared.world.type === "vanilla" && ["peaceful", "easy", "normal", "hard"].includes(declared.world.difficulty) &&
      declared.campaignProof !== false && declared.claimScope !== "ore-assisted-diagnostic") &&
    typeof declared.startedAt === "string" && Number.isFinite(Date.parse(declared.startedAt));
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
  private async goalHistory(run: string, dir: FileHandle, declared: RecordValue) {
    const initial = declared.goal as SurvivalAgentGoal;
    const committed = [{ atMs: 0, goal: initial }];
    const ack = await record(dir, "active-goal.json");
    if (ack?.run !== run || !SURVIVAL_AGENT_GOALS.includes(ack.goal) ||
        !Number.isSafeInteger(ack.revision) || ack.revision < 1) return committed;
    const start = Date.parse(declared.startedAt);
    let goal = initial, revision = 0;
    let valid = true, sawChange = false;
    await rows(dir, "history.jsonl", row => {
      if (row.event !== "goal_changed") return;
      sawChange = true;
      if (!valid || revision >= ack.revision) return;
      const at = number(row.elapsedMs) ?? (typeof row.at === "string" ? number(Date.parse(row.at) - start) : null);
      if (at === null || at < committed[committed.length - 1]!.atMs || row.from !== goal ||
          row.revision !== revision + 1 || !SURVIVAL_AGENT_GOALS.includes(row.goal)) { valid = false; return; }
      goal = row.goal;
      revision++;
      committed.push({ atMs: at, goal });
    });
    if (valid && revision === ack.revision && goal === ack.goal) return committed;
    // Earlier recordings may lack goal events. A matching snapshot still proves the current goal.
    if (!sawChange) {
      const outcome = await record(dir, "outcome.json");
      const final = outcome?.schemaVersion === 1 && outcome.startedAt === declared.startedAt &&
        outcome.initialGoal === initial ? outcome : null;
      const current = acknowledgedGoal(run, initial, await record(dir, "progress.json"), ack) ??
        acknowledgedGoal(run, initial, final, ack);
      if (current) return [{ atMs: 0, goal: current }];
    }
    return [{ atMs: 0, goal: initial }];
  }

  private async project(run: string, dir: FileHandle, declared: RecordValue | null, outcome: RecordValue | null,
      goals?: { atMs: number; goal: SurvivalAgentGoal }[]): Promise<SurvivalRun | null> {
    if (!ordinary(declared)) return null;
    const ack = await record(dir, "active-goal.json");
    const committed = goals ?? await this.goalHistory(run, dir, declared);
    const liveGoal = committed[committed.length - 1]!.goal;
    let finalized = outcome?.schemaVersion === 1 && outcome.startedAt === declared.startedAt ? outcome : null;
    if (finalized && (finalized.goalRevision !== undefined || finalized.goal !== declared.goal) &&
        (finalized.initialGoal !== declared.goal || finalized.goal !== liveGoal ||
          !acknowledgedGoal(run, declared.goal, finalized, ack))) finalized = null;
    const result = machineResult(finalized);
    let hasVideo = false;
    try { const video = await regular(dir, "screen.mp4"); try { hasVideo = (await video.stat()).size > 0; } finally { await video.close(); } } catch { /* No recording. */ }
    // Before the model lane existed, ordinary declarations omitted strategy.
    // Earlier model adapters (e.g. terra) still recorded their real model identity.
    const model = typeof declared.strategy?.model === "string" && declared.strategy.model.trim() ? declared.strategy.model : null;
    const finishedAt = typeof finalized?.finishedAt === "string" ? Date.parse(finalized.finishedAt) : NaN;
    return { run, goal: finalized?.goal ?? liveGoal, strategy: declared.strategy?.strategy === "model" || model !== null ? "model" : "deterministic", model,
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
      if (declaration?.world?.type !== "vanilla" || declaration.assistance || declaration.campaignProof === false) return false;
      if (goal === undefined) {
        const outcome = await record(dir, "outcome.json");
        const portalWin = outcome?.goal === "nether_portal" && machineResult(outcome) === "won";
        goal = portalWin ? SURVIVAL_AGENT_GOALS[0] : "nether_portal";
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
        const item = await this.project(name, dir, declaration, await record(dir, "outcome.json"));
        if (item && (!goal || item.goal === goal)) items.push(item);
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
      if (!ordinary(declaration)) throw missing();
      const goalChanges = await this.goalHistory(run, dir, declaration);
      const item = await this.project(run, dir, declaration, candidate, goalChanges);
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
      let goalIndex = 0;
      for (const point of timeline) {
        while (goalIndex + 1 < goalChanges.length && goalChanges[goalIndex + 1]!.atMs <= point.atMs) goalIndex++;
        point.goal = goalChanges[goalIndex]!.goal;
      }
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
      return { run: item, initialGoal: declaration!.goal, goals: goalChanges, thoughts, timeline, videoOffsetMs };
    } finally { await dir.close(); }
  }
  async video(run: string, request: Request, headers: Record<string, string>): Promise<Response> {
    const dir = await this.directory(run);
    let file: FileHandle | undefined;
    try {
      if (!ordinary(await record(dir, "declaration.json"))) throw missing();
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
