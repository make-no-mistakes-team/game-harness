import { playerSaveFailed } from "./save-log.ts";
import { requireWorldPath } from "./world-path.ts";
import { constants } from "node:fs";
import { lstat, open, readdir, readFile, readlink, realpath, stat, type FileHandle } from "node:fs/promises";
import { homedir } from "node:os";
import path from "node:path";
import { openExistingWorld } from "./existing-world.ts";

const readOnly = constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK;
const noEntry = (error: unknown) => (error as NodeJS.ErrnoException).code === "ENOENT";

async function listeners(port: number) {
  const tables = await Promise.all(["tcp", "tcp6"].map(table => readFile(`/proc/net/${table}`, "utf8")
    .catch(error => { if (table === "tcp6" && noEntry(error)) return ""; throw error; })));
  return new Set(tables.join("\n").split("\n").flatMap(line => {
    const fields = line.trim().split(/\s+/);
    return fields[3] === "0A" && parseInt(fields[1]?.split(":")[1] ?? "", 16) === port && /^\d+$/.test(fields[9] ?? "")
      ? [fields[9]!] : [];
  }));
}

async function processStart(pid: string) {
  const raw = await readFile(`/proc/${pid}/stat`, "utf8");
  return raw.slice(raw.lastIndexOf(")") + 2).split(" ")[19];
}

/** Observe the ordered vanilla shutdown sequence from the pinned server log. */
export class LanSaveLog {
  private partial = "";
  private phase = 0;
  private restarted = false;
  private saveFailed = false;
  get stopping() { return this.phase > 0; }
  get saved() { return this.phase === 4 && !this.saveFailed; }
  get replaced() { return this.restarted; }

  append(text: string) {
    const lines = (this.partial + text).split("\n");
    this.partial = (lines.pop() ?? "").slice(-2048);
    for (const line of lines) {
      this.saveFailed ||= playerSaveFailed(line);
      const message = /^\[\d{2}:\d{2}:\d{2}\] \[Server thread\/INFO\]: (.*)$/.exec(line.trimEnd())?.[1];
      if (message?.startsWith("Starting integrated minecraft server version ")) this.restarted = true;
      if (message === "Stopping server") this.phase = 1;
      if (this.phase === 1 && message === "Saving players") this.phase = 2;
      if (this.phase === 2 && message === "Saving worlds") this.phase = 3;
      if (this.phase === 3 && message === "ThreadedAnvilChunkStorage: All dimensions are saved") this.phase = 4;
    }
  }
}

/** Only the in-process connection belongs to the singleplayer host. Ignore remote joins and chat. */
export async function integratedHostName(log: FileHandle, end: number, port: number, signal: AbortSignal) {
  const block = Buffer.alloc(64 * 1024);
  let name: string | undefined;
  let integrated = false;
  let serving = false;
  let pending = "";
  for (let offset = 0; offset < end;) {
    signal.throwIfAborted();
    const { bytesRead } = await log.read(block, 0, Math.min(block.length, end - offset), offset);
    if (!bytesRead) return;
    offset += bytesRead;
    const lines = (pending + block.toString("utf8", 0, bytesRead)).split("\n");
    pending = lines.pop() ?? "";
    if (pending.length > block.length) return;
    for (const raw of lines) {
      const line = raw.trimEnd();
      const message = /^\[\d{2}:\d{2}:\d{2}\] \[Server thread\/INFO\]: (.*)$/.exec(line)?.[1];
      if (message?.startsWith("Starting integrated minecraft server version ") || message === "Stopping server") {
        integrated = message === "Starting integrated minecraft server version 1.21.4";
        name = undefined;
        serving = false;
      }
      const local = /^(\w{1,16})\[local:[^\]]+\] logged in with entity id -?\d+ at \(/.exec(message ?? "");
      if (integrated && local) name = local[1];
      const published = /^\[\d{2}:\d{2}:\d{2}\] \[Render thread\/INFO\]: Started serving on (\d+)$/.exec(line);
      if (published) serving = Number(published[1]) === port;
    }
  }
  return serving ? name : undefined;
}

/** Bind a selected save and port to one local Java process, without taking the world's write lock. */
export async function bindLanHost(selected: string, port: number, signal: AbortSignal) {
  requireWorldPath(selected);
  const folder = await realpath(selected.startsWith("~/") ? path.resolve(homedir(), selected.slice(2)) : path.resolve(selected));
  const uid = BigInt(process.getuid!());
  const root = await lstat(folder, { bigint: true });
  const marker = await lstat(path.join(folder, "session.lock"), { bigint: true });
  const invalid = () => new Error("Could not verify that the LAN host owns the selected save.");
  if (!root.isDirectory() || root.uid !== uid || !marker.isFile() || marker.uid !== uid || marker.nlink !== 1n) throw invalid();
  const sockets = await listeners(port);
  if (sockets.size !== 1) throw invalid();
  // Java FileChannel uses a POSIX write lock. Verify the descriptor below too,
  // because inode numbers can recur on different filesystems.
  const locks = await readFile("/proc/locks", { encoding: "utf8", signal });
  const pids = new Set([...locks.matchAll(/^\d+: POSIX\s+ADVISORY\s+WRITE\s+([1-9]\d*)\s+[0-9a-f]+:[0-9a-f]+:(\d+)\s+0\s+EOF$/gm)]
    .filter(match => match[2] === String(marker.ino)).map(match => match[1]!));
  for (const pid of pids) {
    signal.throwIfAborted();
    try {
      const proc = `/proc/${pid}`;
      if ((await lstat(proc, { bigint: true })).uid !== uid || path.basename(await readlink(`${proc}/exe`)) !== "java") continue;
      const started = await processStart(pid);
      if (!started) continue;
      const fds = await readdir(`${proc}/fd`);
      let ownsSocket = false, ownsWorld = false, logFd: string | undefined;
      for (const fd of fds) {
        signal.throwIfAborted();
        const file = `${proc}/fd/${fd}`;
        const name = await readlink(file).catch(error => { if (noEntry(error)) return ""; throw error; });
        const socket = /^socket:\[(\d+)\]$/.exec(name)?.[1];
        if (socket && sockets.has(socket)) ownsSocket = true;
        if (name.endsWith("/session.lock")) {
          const entry = await stat(file, { bigint: true });
          ownsWorld ||= entry.dev === marker.dev && entry.ino === marker.ino;
        }
        if (name.endsWith("/logs/latest.log")) logFd = file;
      }
      if (!ownsSocket || !ownsWorld || !logFd || await processStart(pid) !== started) continue;
      // The /proc descriptor pins this particular session's log across rotation.
      const log = await open(logFd, constants.O_RDONLY | constants.O_NONBLOCK);
      let kept = false;
      try {
        const info = await log.stat();
        if (!info.isFile() || info.uid !== Number(uid) || await processStart(pid) !== started) continue;
        const latest = await listeners(port);
        if (latest.size !== 1 || [...sockets].some(socket => !latest.has(socket))) continue;
        let offset = info.size;
        const save = new LanSaveLog();
        async function observe() {
          const size = (await log.stat()).size;
          if (size < offset || size - offset > 512_000) throw invalid();
          if (size > offset) {
            const bytes = Buffer.alloc(size - offset);
            const read = await log.read(bytes, 0, bytes.length, offset);
            offset += read.bytesRead;
            save.append(bytes.subarray(0, read.bytesRead).toString("utf8"));
          }
          if (save.replaced) throw invalid();
          const current = await listeners(port);
          if ([...current].some(socket => !sockets.has(socket))) throw invalid();
          const listening = current.size > 0;
          if (save.saved && !listening) return "saved" as const;
          return save.stopping || !listening ? "leaving" as const : "open" as const;
        }
        kept = true;
        return {
          folder, identity: JSON.stringify({ root: String(root.ino), device: String(root.dev), started, pid, sockets: [...sockets] }), observe,
          hostName: () => integratedHostName(log, info.size, port, signal),
          async acquire(activeSignal: AbortSignal) {
            if (await observe() !== "saved") throw invalid();
            const world = await openExistingWorld(folder, activeSignal);
            try {
              if (world.source.dev !== root.dev || world.source.ino !== root.ino) throw invalid();
              const current = await lstat(path.join(folder, "session.lock"), { bigint: true });
              if (current.dev !== marker.dev || current.ino !== marker.ino || await observe() !== "saved") throw invalid();
              return world;
            } catch (error) { await world.close(); throw error; }
          },
          close: () => log.close(),
        };
      } finally { if (!kept) await log.close(); }
    } catch (error) {
      signal.throwIfAborted();
      if (!noEntry(error) && (error as NodeJS.ErrnoException).code !== "EACCES") throw error;
    }
  }
  throw invalid();
}
