import { dlopen } from "bun:ffi";
import { constants, type BigIntStats } from "node:fs";
import { lstat, open, readFile, readlink, realpath } from "node:fs/promises";
import path from "node:path";
import { takeSessionLock } from "../minecraft/session-lock.ts";

export type WriterLeaseReceipt = { run: string; identity: string };
const fileName = "writers.lock";
const openFlags = constants.O_RDWR | constants.O_NOFOLLOW | constants.O_NONBLOCK;
const identity = (file: BigIntStats) => `${file.dev}:${file.ino}:${file.birthtimeNs}`;
const kernelLock = String.raw`OFDLCK\s+ADVISORY\s+WRITE\s+-1\s+([0-9a-f]+:[0-9a-f]+:\d+)\s+0\s+EOF`;

// Darwin flock follows the open file description across fork/exec. Never
// explicitly unlock it: a surviving recorder may still own the descriptor.
const mac = process.platform === "darwin" ? dlopen("/usr/lib/libSystem.B.dylib", {
  flock: { args: ["i32", "i32"], returns: "i32" },
}).symbols : null;
const macLock = "darwin-flock";

async function kernelContext() {
  const [boot, namespace] = await Promise.all([
    readFile("/proc/sys/kernel/random/boot_id", "utf8"), readlink("/proc/self/ns/pid"),
  ]);
  return { boot: boot.trim(), namespace };
}

/** Pass the fd to all artifact writers. They keep the lock even if the runner exits. */
export async function createWriterLease(directory: string, signal: AbortSignal) {
  const handle = await open(path.join(directory, fileName), openFlags | constants.O_CREAT | constants.O_EXCL, 0o600);
  try {
    const file = await handle.stat({ bigint: true });
    signal.throwIfAborted();
    if (mac) {
      if (mac.flock(handle.fd, 2 | 4) !== 0) throw new Error("Cannot lock the LAN run's artifact writers.");
      const receipt = { run: path.basename(directory), identity: JSON.stringify({ file: identity(file), lock: macLock }) };
      return { fd: handle.fd, receipt, close: () => handle.close() };
    }
    if (!await takeSessionLock(handle.fd, signal))
      throw new Error("Could not protect the run's storage reservation.");
    const fdInfo = await readFile(`/proc/self/fdinfo/${handle.fd}`, "utf8");
    const lock = new RegExp(`^lock:\\s+\\d+:\\s+${kernelLock}$`, "m").exec(fdInfo)?.[1];
    if (!lock) throw new Error("Could not identify the run's writer lock.");
    const recorded = { file: identity(file), lock, ...await kernelContext() };
    const receipt = { run: path.basename(directory), identity: JSON.stringify(recorded) };
    return { fd: handle.fd, receipt, close: () => handle.close() };
  } catch (error) {
    await handle.close();
    throw error;
  }
}

/** Reacquire the exact inode charged in the ledger. A live writer holds a conflicting lock. */
export async function openDrainedWriters(runs: string, receipt: WriterLeaseReceipt, signal: AbortSignal) {
  if (!/^[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}$/.test(receipt.run)) return null;
  const recorded = JSON.parse(receipt.identity) as { file?: string; lock?: string; boot?: string; namespace?: string };
  if (!recorded || typeof recorded.file !== "string" || !/^\d+:\d+:-?\d+$/.test(recorded.file)) return null;
  if (mac ? recorded.lock !== macLock :
      typeof recorded.lock !== "string" || !/^[0-9a-f]+:[0-9a-f]+:\d+$/.test(recorded.lock) ||
      typeof recorded.boot !== "string" || !/^[0-9a-f-]{36}$/.test(recorded.boot) ||
      typeof recorded.namespace !== "string" || !/^pid:\[\d+\]$/.test(recorded.namespace)) return null;
  const directory = path.join(await realpath(runs), receipt.run);
  const uid = BigInt(process.getuid!());
  const file = path.join(directory, fileName);
  const dir = await lstat(directory, { bigint: true });
  if (!dir.isDirectory() || dir.uid !== uid || (dir.mode & 0o077n) || await realpath(directory) !== directory) return null;
  const handle = await open(file, openFlags);
  let acquired = false;
  try {
    const stat = await handle.stat({ bigint: true });
    if (!stat.isFile() || stat.uid !== uid || stat.nlink !== 1n || (stat.mode & 0o077n) ||
        stat.dev !== dir.dev || identity(stat) !== recorded.file) return null;
    signal.throwIfAborted();
    if (mac) {
      if (mac.flock(handle.fd, 2 | 4) !== 0) return null;
    } else {
      const current = await kernelContext();
      if (current.boot === recorded.boot) {
        if (current.namespace !== recorded.namespace) return null;
        // Mount aliases can expose the same file through different kernel inodes.
        // Check the original lock as well as acquiring one through today's path.
        const locks = await readFile("/proc/locks", { encoding: "utf8", signal });
        const held = new RegExp(`^\\d+:\\s+${kernelLock}$`, "gm");
        if (Array.from(locks.matchAll(held)).some(match => match[1] === recorded.lock)) return null;
      }
      if (!await takeSessionLock(handle.fd, signal)) return null;
    }
    const named = await lstat(file, { bigint: true });
    if (identity(named) !== recorded.file) return null;
    acquired = true;
    return handle;
  } finally {
    if (!acquired) await handle.close();
  }
}
