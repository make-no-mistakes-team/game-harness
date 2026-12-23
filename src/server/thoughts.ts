import { openEntry } from "../agent/directory.ts";
import path from "node:path";
import { StringDecoder } from "node:string_decoder";
import type { SurvivalThought } from "../shared/goals.ts";
import { displayThought } from "../strategist/thought-text.ts";

// Keep summaries as text. A provider may wrap a streamed heading in
// emphasis marks before it emits the rest of the line.
function caption(value: string) {
  const plain = value.replace(/(^|\s)\*\*([^*\n]+)\*\*/g, "$1$2")
    .replace(/^\*\*([^*\n]*)\*?$/, "$1");
  return displayThought(plain);
}

/** Wall-clock start encoded in a run directory name such as 2026-12-07T03-22-42.241Z-goal-abc123. */
export function runStartMs(run: string): number | null {
  const match = /^(\d{4}-\d{2}-\d{2})T(\d{2})-(\d{2})-(\d{2})\.(\d{3})Z-/.exec(run);
  if (!match) return null;
  const value = Date.parse(`${match[1]}T${match[2]}:${match[3]}:${match[4]}.${match[5]}Z`);
  return Number.isFinite(value) ? value : null;
}

/**
 * Incrementally projects the strategist's own published reasoning into display lines: the model's reasoning
 * summary when it supplied one, otherwise its rationale sentence. Failed or invalid calls produce nothing.
 */
export class ThoughtLog {
  readonly items: SurvivalThought[] = [];
  live: string | null = null;
  private offset = 0;
  private pending = "";
  private decoder = new StringDecoder("utf8");
  private identity = "";
  private checkpoint: Buffer = Buffer.alloc(0);
  private discarding = false;
  private readonly accepted = new Set<string>();
  private polling: Promise<void> | null = null;
  private readonly dir: string | number;
  constructor(runDir: string, private readonly startMs: number, eventDirectory?: string | number) {
    this.dir = eventDirectory ?? path.join(runDir, "strategist");
  }

  poll(): Promise<void> {
    return this.polling ??= Promise.all([this.readEvents(), this.readLive()]).then(() => {}).finally(() => { this.polling = null; });
  }

  private async readEvents() {
    const file = "events.jsonl";
    let handle;
    try {
      handle = await openEntry(this.dir, file);
      const info = await handle.stat();
      if (!info.isFile() || info.uid !== process.getuid?.() || info.nlink !== 1) return;
      const identity = `${info.dev}:${info.ino}`;
      let replaced = identity !== this.identity || info.size < this.offset;
      if (!replaced && this.checkpoint.length) {
        const tail = Buffer.allocUnsafe(this.checkpoint.length);
        const { bytesRead } = await handle.read(tail, 0, tail.length, this.offset - tail.length);
        replaced = bytesRead !== tail.length || !tail.equals(this.checkpoint);
      }
      if (replaced) {
        this.identity = identity;
        this.offset = 0;
        this.pending = "";
        this.decoder = new StringDecoder("utf8");
        this.discarding = false;
        this.checkpoint = Buffer.alloc(0);
      }
      const size = info.size;
      while (this.offset < size) {
        const length = Math.min(size - this.offset, 512 * 1024);
        const buffer = Buffer.alloc(length);
        const { bytesRead } = await handle.read(buffer, 0, length, this.offset);
        if (bytesRead <= 0) break;
        this.offset += bytesRead;
        const bytes = buffer.subarray(0, bytesRead);
        this.checkpoint = bytesRead >= 64 ? Buffer.from(bytes.subarray(bytesRead - 64)) :
          Buffer.concat([this.checkpoint, bytes]).subarray(-64);
        this.pending += this.decoder.write(bytes);
        let newline: number;
        while ((newline = this.pending.indexOf("\n")) >= 0) {
          if (!this.discarding && newline <= 256 * 1024) this.accept(this.pending.slice(0, newline));
          this.discarding = false;
          this.pending = this.pending.slice(newline + 1);
        }
        if (this.pending.length > 256 * 1024) { this.pending = ""; this.discarding = true; }
      }
    } catch { /* The strategist may not have started yet. */ }
    finally { await handle?.close().catch(() => {}); }
  }

  private accept(line: string) {
    if (!line.includes('"plan_published"')) return;
    try {
      const value = JSON.parse(line) as { event?: unknown; at?: unknown; elapsedMs?: unknown; summary?: unknown; rationale?: unknown };
      if (value.event !== "plan_published" || typeof value.at !== "string") return;
      const summary = typeof value.summary === "string" ? value.summary.trim() : "";
      const rationale = typeof value.rationale === "string" ? value.rationale.trim() : "";
      const text = caption(summary || rationale);
      const at = Date.parse(value.at);
      if (!text || !Number.isFinite(at)) return;
      const atMs = typeof value.elapsedMs === "number" && Number.isSafeInteger(value.elapsedMs) && value.elapsedMs >= 0
        ? value.elapsedMs : Math.max(0, at - this.startMs);
      const key = `${value.at}\0${atMs}\0${text}`;
      if (this.accepted.has(key)) return;
      this.accepted.add(key);
      this.items.push({ n: this.items.length, atMs, text, source: summary ? "summary" : "rationale" });
    } catch { /* Ignore a torn or foreign line. */ }
  }

  private async readLive() {
    const file = "thinking.json";
    let handle;
    try {
      handle = await openEntry(this.dir, file);
      const info = await handle.stat();
      if (!info.isFile() || info.size > 8192 || info.uid !== process.getuid?.() || info.nlink !== 1) { this.live = null; return; }
      const value = JSON.parse(await handle.readFile("utf8")) as { text?: unknown; done?: unknown };
      this.live = value.done === false && typeof value.text === "string" ? caption(value.text) || null : null;
    } catch { this.live = null; }
    finally { await handle?.close().catch(() => {}); }
  }
}
