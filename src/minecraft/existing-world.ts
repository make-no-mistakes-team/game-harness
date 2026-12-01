import { constants, type BigIntStats } from "node:fs";
import { copyFile, lstat, mkdir, mkdtemp, open, readdir, realpath, rename, rm, statfs, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import path from "node:path";
import { gzipSync } from "node:zlib";
import { holdsSessionLock, takeSessionLock } from "./session-lock.ts";
import { nbtInt, readGzipNbt, WORLD_DATA_VERSION } from "./world-nbt.ts";

const playerFiles = ["playerdata", "stats", "advancements"] as const;
const restoreFiles = [...playerFiles, "level.dat_old", "session.lock"] as const;
const agentFiles = [
  ["playerdata", ".dat"], ["playerdata", ".dat_old"], ["stats", ".json"], ["advancements", ".json"],
] as const;
const absent = (error: unknown) => (error as NodeJS.ErrnoException).code === "ENOENT";
const identity = (entry: BigIntStats) => `${entry.dev}:${entry.ino}`;
const stamp = (entry: BigIntStats) => `${identity(entry)}:${entry.mode}:${entry.nlink}:${entry.size}:${entry.mtimeNs}:${entry.ctimeNs}`;
export type WorldCopier = (source: string, target: string, signal: AbortSignal, inheritedFd?: number) => Promise<void>;

async function exists(file: string) {
  try { await lstat(file); }
  catch (error) {
    if (absent(error)) return false;
    throw error;
  }
  return true;
}

async function levelData(directory: string) {
  const level = await readGzipNbt(path.join(directory, "level.dat"));
  const data = level.root.fields?.get("Data");
  if (data?.type !== 10 || nbtInt(data, "DataVersion") !== WORLD_DATA_VERSION)
    throw new Error("The selected world must be a Minecraft Java 1.21.4 save.");
  return { ...level, data };
}

async function setLocalPlayer(directory: string, original?: Awaited<ReturnType<typeof levelData>>) {
  const { bytes, data } = await levelData(directory);
  const current = data.fields?.get("Player");
  const player = original?.data.fields?.get("Player");
  if (!current && !player) return;
  const offset = current?.start ?? data.end - 1;
  const parts = [bytes.subarray(0, offset)];
  if (original && player) parts.push(original.bytes.subarray(player.start, player.end));
  parts.push(bytes.subarray(current?.end ?? offset));
  const next = path.join(directory, ".gameharness-level.dat");
  await writeFile(next, gzipSync(Buffer.concat(parts)), { mode: 0o600, flag: "wx" });
  await rename(next, path.join(directory, "level.dat"));
}

function agentSaveDirectory(directory: string, player: string) {
  if (!/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(player))
    throw new Error("Invalid saved world player identity.");
  return path.join(directory, ".gameharness", "players", player);
}

/** Restore the agent's vanilla files before the client connects. */
export async function restoreWorldAgent(directory: string, player: string, signal: AbortSignal) {
  const saved = agentSaveDirectory(directory, player);
  for (const [folder, extension] of agentFiles) {
    signal.throwIfAborted();
    const file = `${player}${extension}`;
    const from = path.join(saved, folder, file);
    if (!await exists(from)) continue;
    await mkdir(path.join(directory, folder), { recursive: true, mode: 0o700 });
    await copyFile(from, path.join(directory, folder, file), constants.COPYFILE_EXCL);
  }
}

async function saveWorldAgent(directory: string, player: string, signal: AbortSignal) {
  const saved = agentSaveDirectory(directory, player);
  for (const [folder, extension] of agentFiles) {
    signal.throwIfAborted();
    const file = `${player}${extension}`;
    const from = path.join(directory, folder, file);
    const target = path.join(saved, folder, file);
    if (!await exists(from)) {
      if (extension === ".dat") throw new Error("The server did not save the agent's player data.");
      await rm(target, { force: true });
      continue;
    }
    await mkdir(path.dirname(target), { recursive: true, mode: 0o700 });
    await rename(from, target);
  }
}

async function lockWorld(directory: string, signal: AbortSignal) {
  const file = path.join(directory, "session.lock");
  const handle = await open(file, constants.O_RDWR | constants.O_CREAT | constants.O_NOFOLLOW | constants.O_NONBLOCK, 0o600);
  try {
    const entry = await handle.stat({ bigint: true });
    if (!entry.isFile() || entry.nlink !== 1n || entry.uid !== BigInt(process.getuid!()) ||
        !await takeSessionLock(handle.fd, signal) || !holdsSessionLock(handle.fd, entry))
      throw new Error("Close the selected Minecraft world before running the agent.");
    if (entry.size === 0n) await handle.writeFile("\u2603");
    return {
      async assertHeld() {
        if (identity(await lstat(file, { bigint: true })) !== identity(entry) || !holdsSessionLock(handle.fd, entry))
          throw new Error("The selected world's session lock changed.");
      },
      close: () => handle.close(),
    };
  } catch (error) {
    await handle.close();
    throw error;
  }
}

async function snapshot(directory: string, device: bigint, signal: AbortSignal, expected?: Map<string, string>) {
  const entries = new Map<string, string>();
  const uid = BigInt(process.getuid!());
  let bytes = 0;
  async function visit(relative: string) {
    signal.throwIfAborted();
    const target = relative === "." ? directory : path.join(directory, relative);
    const entry = await lstat(target, { bigint: true });
    if (entry.dev !== device || entry.uid !== uid || !(entry.isDirectory() || entry.isFile() && entry.nlink === 1n) || entries.size >= 100_000)
      throw new Error("The selected world must contain owned directories and files on one filesystem.");
    // Vanilla can write the lock marker before noticing that the world is busy.
    const value = relative === "session.lock" ? identity(entry) : stamp(entry);
    if (expected && expected.get(relative) !== value) throw new Error("The selected world changed during the run.");
    entries.set(relative, value);
    bytes += Math.max(Number(entry.blocks) * 512, Number(entry.size));
    if (entry.isDirectory()) for (const child of await readdir(target)) await visit(path.join(relative, child));
  }
  await visit(".");
  if (expected && expected.size !== entries.size) throw new Error("The selected world changed during the run.");
  return { entries, bytes };
}

export async function openExistingWorld(selected: string, signal: AbortSignal) {
  if (process.platform !== "linux") throw new Error("Existing-world runs use the Linux Survival launcher.");
  const location = await realpath(selected.startsWith("~/") ? path.resolve(homedir(), selected.slice(2)) : path.resolve(selected))
    .catch(() => { throw new Error("Could not find the selected Minecraft world."); });
  const handle = await open(location, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_DIRECTORY);
  let lock: Awaited<ReturnType<typeof lockWorld>> | undefined;
  try {
    const source = await handle.stat({ bigint: true });
    if (source.uid !== BigInt(process.getuid!())) throw new Error("Select a Minecraft world you own.");
    const pinned = `/proc/self/fd/${handle.fd}/.`;
    await levelData(pinned);
    lock = await lockWorld(pinned, signal);
    const held = lock;
    await levelData(pinned);
    const initial = await snapshot(pinned, source.dev, signal);
    async function assertUnchanged(activeSignal: AbortSignal) {
      if (identity(await lstat(location, { bigint: true })) !== identity(source))
        throw new Error("The selected world directory changed during the run.");
      await held.assertHeld();
      await snapshot(pinned, source.dev, activeSignal, initial.entries);
    }
    return {
      location, source, fd: handle.fd, bytes: initial.bytes,
      assertUnchanged,
      async close() { try { await held.close(); } finally { await handle.close(); } },
    };
  } catch (error) {
    try { await lock?.close(); } finally { await handle.close(); }
    throw error;
  }
}

export type ExistingWorld = Awaited<ReturnType<typeof openExistingWorld>>;

export async function stageExistingWorld(world: ExistingWorld, target: string, copy: WorldCopier, signal: AbortSignal) {
  await world.assertUnchanged(signal);
  await copy("/proc/self/fd/3/.", target, signal, world.fd);
  await world.assertUnchanged(signal);
  for (const name of restoreFiles)
    await rm(path.join(target, name), { recursive: true, force: true });
  await setLocalPlayer(target);
}

const exchange = `
import ctypes
import os
import sys

old, new, olddev, oldino, newdev, newino = sys.argv[1:]
def identity(name):
    st = os.stat(name, follow_symlinks=False)
    return st.st_dev, st.st_ino
before = (int(olddev), int(oldino))
after = (int(newdev), int(newino))
if identity(old) != before or identity(new) != after:
    raise OSError("world identity changed before publication")
libc = ctypes.CDLL(None, use_errno=True)
if libc.renameat2(-100, os.fsencode(old), -100, os.fsencode(new), 2) != 0:
    number = ctypes.get_errno()
    raise OSError(number, os.strerror(number))
for parent in {os.path.dirname(old), os.path.dirname(new)}:
    fd = os.open(parent, os.O_DIRECTORY | os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
if identity(old) != after or identity(new) != before:
    raise OSError("world identity changed after publication")
`;

/** Publish a clean server checkpoint and retain the original save as a backup. */
export async function publishExistingWorld(world: ExistingWorld, checkpoint: string, player: string,
    copy: WorldCopier, signal: AbortSignal) {
  await world.assertUnchanged(signal);
  const checkpointDevice = (await lstat(checkpoint, { bigint: true })).dev;
  const final = await snapshot(checkpoint, checkpointDevice, signal);
  const parent = path.dirname(world.location);
  const fs = await statfs(parent, { bigint: true });
  // Both copies may require real blocks even when reflink is requested.
  if (fs.bavail * fs.bsize <= BigInt(final.bytes + world.bytes))
    throw new Error("There is not enough space to publish the world with a backup.");
  const transaction = await mkdtemp(path.join(parent, ".gameharness-backup-"));
  const replacement = path.join(transaction, "world");
  let committing = false;
  try {
    await copy(checkpoint, replacement, signal);
    await saveWorldAgent(replacement, player, signal);
    for (const name of restoreFiles) {
      const target = path.join(replacement, name);
      await rm(target, { recursive: true, force: true });
      const source = path.join(`/proc/self/fd/${world.fd}/.`, name);
      if (await exists(source))
        await copy(`/proc/self/fd/3/${name}`, target, signal, world.fd);
    }
    await setLocalPlayer(replacement, await levelData(`/proc/self/fd/${world.fd}/.`));
    await levelData(replacement);
    const lock = await lockWorld(replacement, signal);
    try {
      const next = await lstat(replacement, { bigint: true });
      await writeFile(path.join(transaction, "backup.json"), JSON.stringify({ world: world.location, backup: replacement,
        original: identity(world.source), replacement: identity(next) }) + "\n", { mode: 0o600, flag: "wx" });
      const sync = Bun.spawn(["sync", "-f", transaction], { signal, stdout: "ignore", stderr: "ignore" });
      if (await sync.exited !== 0) throw new Error("The replacement save could not be synchronized.");
      await world.assertUnchanged(signal);
      await lock.assertHeld();
      signal.throwIfAborted();
      committing = true;
      // Once the syscall is dispatched, let it finish and keep the directory
      // even on error. A failure after exchange must not remove the backup.
      const swap = Bun.spawn(["/usr/bin/python3", "-I", "-S", "-c", exchange, world.location, replacement,
        String(world.source.dev), String(world.source.ino), String(next.dev), String(next.ino)], { stdout: "ignore", stderr: "ignore" });
      if (await swap.exited !== 0) {
        if (identity(await lstat(world.location, { bigint: true })) === identity(world.source)) {
          committing = false;
          throw new Error("The filesystem could not atomically replace the selected world.");
        }
        throw new Error(`Could not confirm the world replacement. Inspect the preserved backup at ${replacement}.`);
      }
      return { path: world.location, backup: replacement };
    } finally { await lock.close(); }
  } finally {
    if (!committing) await rm(transaction, { recursive: true, force: true });
  }
}
