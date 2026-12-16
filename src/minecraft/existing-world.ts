import { spawn } from "node:child_process";
import { requireWorldPath } from "./world-path.ts";
import { constants, type BigIntStats } from "node:fs";
import { copyFile, lstat, mkdir, mkdtemp, open, readdir, realpath, rename, rm, statfs, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import path from "node:path";
import { gzipSync } from "node:zlib";
import { holdsSessionLock, takeSessionLock } from "./session-lock.ts";
import { nbtInt, readGzipNbt, WORLD_DATA_VERSION, type NbtTag } from "./world-nbt.ts";

const playerFiles = ["playerdata", "stats", "advancements"] as const;
const restoreFiles = [...playerFiles, "level.dat_old", "session.lock"] as const;
const agentFiles = [
  ["playerdata", ".dat"], ["playerdata", ".dat_old"], ["stats", ".json"], ["advancements", ".json"],
] as const;
const absent = (error: unknown) => (error as NodeJS.ErrnoException).code === "ENOENT";
const identity = (entry: BigIntStats) => `${entry.dev}:${entry.ino}`;
const stamp = (entry: BigIntStats) => `${identity(entry)}:${entry.mode}:${entry.nlink}:${entry.size}:${entry.mtimeNs}:${entry.ctimeNs}`;
export type WorldCopier = (source: string, target: string, signal: AbortSignal, inheritedFd?: number) => Promise<void>;

const worldMessages = {
  world_unavailable: "Could not access the selected Minecraft world.",
  world_missing: "Could not find the selected Minecraft world.",
  world_path: "Select the world with a path that has no parent (..) components.",
  world_mode: "The selected world must use Survival mode without hardcore.",
  world_version: "The selected world must be a Minecraft Java 1.21.4 save.",
  world_busy: "Close the selected Minecraft world before running the agent.",
  world_changed: "The selected world changed during the run.",
  world_files: "The selected world must contain owned directories and files on one filesystem.",
  world_space: "There is not enough space to save the selected world with a backup.",
  player_identity: "Invalid saved world player identity.",
  player_conflict: "A different player already has this local identity. The original world was left unchanged.",
  player_save_missing: "The server did not save the agent's player data.",
  shutdown_unconfirmed: "Could not confirm a clean shutdown and save of the selected world.",
  publication_failed: "Could not save changes to the selected world.",
  publication_unconfirmed: "Could not confirm the world replacement. Inspect the preserved backup.",
} as const;

export class ExistingWorldFault extends Error {
  constructor(readonly code: keyof typeof worldMessages) { super(worldMessages[code]); }
}

export type ExistingWorldPlayer = { profileId: string; serverId: string };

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
    throw new ExistingWorldFault("world_version");
  return { ...level, data };
}

async function setLocalPlayer(directory: string, player?: Buffer) {
  const { bytes, data } = await levelData(directory);
  const current = data.fields?.get("Player");
  if (!current && !player) return;
  const offset = current?.start ?? data.end - 1;
  const parts: Buffer[] = [bytes.subarray(0, offset)];
  if (player) parts.push(player);
  parts.push(bytes.subarray(current?.end ?? offset));
  const next = path.join(directory, ".gameharness-level.dat");
  await writeFile(next, gzipSync(Buffer.concat(parts)), { mode: 0o600, flag: "wx" });
  await rename(next, path.join(directory, "level.dat"));
}

const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

function agentSaveDirectory(directory: string, { profileId, serverId }: ExistingWorldPlayer) {
  const id = profileId.toLowerCase();
  if ((!/^[0-9a-f]{32}$/.test(id) && !uuid.test(id)) || !uuid.test(serverId))
    throw new ExistingWorldFault("player_identity");
  return path.join(directory, ".gameharness", "players", id.replaceAll("-", ""));
}

/** Restore the agent's vanilla files before the client connects. */
export async function restoreWorldAgent(directory: string, player: ExistingWorldPlayer, signal: AbortSignal) {
  const saved = agentSaveDirectory(directory, player);
  const legacy = await exists(saved) ? undefined : path.join(path.dirname(saved), player.serverId);
  for (const [folder, extension] of agentFiles) {
    signal.throwIfAborted();
    const file = `${player.serverId}${extension}`;
    const from = legacy ? path.join(legacy, folder, file) : path.join(saved, folder + extension);
    if (!await exists(from)) continue;
    await mkdir(path.join(directory, folder), { recursive: true, mode: 0o700 });
    const target = path.join(directory, folder, file);
    if (folder === "playerdata") {
      const { root, bytes } = await readGzipNbt(from);
      const stored = root.fields?.get("UUID");
      // Vanilla reads the embedded UUID when it loads the renamed player file.
      if (stored?.type === 11 && stored.end - stored.payload === 20) {
        const current = Buffer.from(player.serverId.replaceAll("-", ""), "hex");
        if (!current.equals(bytes.subarray(stored.payload + 4, stored.end))) {
          current.copy(bytes, stored.payload + 4);
          await writeFile(target, gzipSync(bytes), { flag: "wx", mode: 0o600 });
          continue;
        }
      }
    }
    await copyFile(from, target, constants.COPYFILE_EXCL);
  }
}

async function saveWorldAgent(directory: string, player: ExistingWorldPlayer, signal: AbortSignal) {
  const saved = agentSaveDirectory(directory, player);
  await mkdir(saved, { recursive: true, mode: 0o700 });
  for (const [folder, extension] of agentFiles) {
    signal.throwIfAborted();
    const from = path.join(directory, folder, `${player.serverId}${extension}`);
    const target = path.join(saved, folder + extension);
    if (!await exists(from)) {
      if (extension === ".dat") throw new ExistingWorldFault("player_save_missing");
      await rm(target, { force: true });
      continue;
    }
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
      throw new ExistingWorldFault("world_busy");
    if (entry.size === 0n) await handle.writeFile("\u2603");
    return {
      fd: handle.fd,
      async assertHeld() {
        if (identity(await lstat(file, { bigint: true })) !== identity(entry) || !holdsSessionLock(handle.fd, entry))
          throw new ExistingWorldFault("world_changed");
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
      throw new ExistingWorldFault("world_files");
    // Vanilla can write the lock marker before noticing that the world is busy.
    const value = relative === "session.lock" ? identity(entry) : stamp(entry);
    if (expected && expected.get(relative) !== value) throw new ExistingWorldFault("world_changed");
    entries.set(relative, value);
    bytes += Math.max(Number(entry.blocks) * 512, Number(entry.size));
    if (entry.isDirectory()) for (const child of await readdir(target)) await visit(path.join(relative, child));
  }
  await visit(".");
  if (expected && expected.size !== entries.size) throw new ExistingWorldFault("world_changed");
  return { entries, bytes };
}

export async function openExistingWorld(selected: string, signal: AbortSignal) {
  if (process.platform !== "linux") throw new Error("Existing-world runs use the Linux Survival launcher.");
  try { requireWorldPath(selected); }
  catch { throw new ExistingWorldFault("world_path"); }
  const location = await realpath(selected.startsWith("~/") ? path.resolve(homedir(), selected.slice(2)) : path.resolve(selected))
    .catch(error => { if (absent(error)) throw new ExistingWorldFault("world_missing"); throw error; });
  const handle = await open(location, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_DIRECTORY);
  let lock: Awaited<ReturnType<typeof lockWorld>> | undefined;
  try {
    const source = await handle.stat({ bigint: true });
    if (source.uid !== BigInt(process.getuid!())) throw new Error("Select a Minecraft world you own.");
    const pinned = `/proc/self/fd/${handle.fd}/.`;
    await levelData(pinned);
    lock = await lockWorld(pinned, signal);
    const held = lock;
    const { bytes, data } = await levelData(pinned);
    const difficultyTag = data.fields?.get("Difficulty");
    const difficulty = difficultyTag?.type === 1 ? ["peaceful", "easy", "normal", "hard"][bytes[difficultyTag.payload]!] : "normal";
    if (!difficulty) throw new ExistingWorldFault("world_mode");
    const settings = { difficulty, hardcore: data.fields?.get("hardcore")?.type === 1 &&
      bytes[data.fields.get("hardcore")!.payload] === 1, gameType: data.fields?.has("GameType") ? nbtInt(data, "GameType") : 0 };
    const initial = await snapshot(pinned, source.dev, signal);
    async function assertUnchanged(activeSignal: AbortSignal) {
      if (identity(await lstat(location, { bigint: true })) !== identity(source))
        throw new ExistingWorldFault("world_changed");
      await held.assertHeld();
      await snapshot(pinned, source.dev, activeSignal, initial.entries);
    }
    return {
      location, source, settings, fd: handle.fd, sessionFd: held.fd, bytes: initial.bytes,
      assertUnchanged,
      async close() { try { await held.close(); } finally { await handle.close(); } },
    };
  } catch (error) {
    try { await lock?.close(); } finally { await handle.close(); }
    throw error;
  }
}

export type ExistingWorld = Awaited<ReturnType<typeof openExistingWorld>>;

async function copySelectedWorld(world: ExistingWorld, target: string, copy: WorldCopier, signal: AbortSignal) {
  await world.assertUnchanged(signal);
  await copy("/proc/self/fd/3/.", target, signal, world.fd);
  await world.assertUnchanged(signal);
}

export async function stageExistingWorld(world: ExistingWorld, target: string, copy: WorldCopier, signal: AbortSignal) {
  await copySelectedWorld(world, target, copy, signal);
  for (const name of restoreFiles)
    await rm(path.join(target, name), { recursive: true, force: true });
  await setLocalPlayer(target);
}

export function canonicalPlayerId(id: string) {
  const lower = id.toLowerCase();
  if (uuid.test(lower)) return lower;
  return /^([0-9a-f]{8})([0-9a-f]{4})([0-9a-f]{4})([0-9a-f]{4})([0-9a-f]{12})$/.exec(lower)?.slice(1).join("-");
}

function savedPlayerId(bytes: Buffer, player: { fields?: Map<string, { type: number; payload: number; end: number }> }) {
  const tag = player.fields?.get("UUID");
  if (tag?.type !== 11 || tag.end - tag.payload !== 20) return;
  return canonicalPlayerId(bytes.subarray(tag.payload + 4, tag.end).toString("hex"));
}

function replacePlayerId(bytes: Buffer, player: NbtTag, from: string, to: string) {
  if (savedPlayerId(bytes, player) !== from) throw new ExistingWorldFault("player_identity");
  Buffer.from(to.replaceAll("-", ""), "hex").copy(bytes, player.fields!.get("UUID")!.payload + 4);
}

// Only the private working copy uses the local name-based UUID. Never merge two players' saves.
async function moveHostFiles(directory: string, from: string, to: string, staging: boolean) {
  for (const [folder, ext] of agentFiles) {
    const source = path.join(directory, folder, from + ext);
    const target = path.join(directory, folder, to + ext);
    if (await exists(target)) throw new ExistingWorldFault("player_conflict");
    if (staging && ext === ".dat") {
      // The integrated server's Player tag below is authoritative, even if its .dat is older.
      if (await exists(source)) {
        const saved = await readGzipNbt(source);
        if (savedPlayerId(saved.bytes, saved.root) !== from) throw new ExistingWorldFault("player_identity");
        await rm(source);
      }
      continue;
    }
    if (!await exists(source)) continue;
    if (folder === "playerdata") {
      const { bytes, root } = await readGzipNbt(source);
      replacePlayerId(bytes, root, from, to);
      await writeFile(target, gzipSync(bytes), { mode: 0o600, flag: "wx" });
      await rm(source);
    } else await rename(source, target);
  }
}

/** Preserve the LAN guest and import the host's latest singleplayer state under the server's UUID. */
export async function stageLanWorld(world: ExistingWorld, target: string, agentId: string, copy: WorldCopier,
    signal: AbortSignal, localHostId?: string) {
  if (!uuid.test(agentId) || localHostId !== undefined && (!uuid.test(localHostId) || localHostId === agentId))
    throw new ExistingWorldFault("player_identity");
  await copySelectedWorld(world, target, copy, signal);
  const { bytes, data } = await levelData(target);
  const host = data.fields?.get("Player");
  const hostId = host && savedPlayerId(bytes, host);
  if (host?.type !== 10 || !hostId || hostId === agentId) throw new ExistingWorldFault("player_identity");
  const directory = path.join(target, "playerdata");
  const agent = await readGzipNbt(path.join(directory, `${agentId}.dat`));
  if (savedPlayerId(agent.bytes, agent.root) !== agentId) throw new ExistingWorldFault("player_identity");
  if (localHostId && localHostId !== hostId) {
    await moveHostFiles(target, hostId, localHostId, true);
    replacePlayerId(bytes, host, hostId, localHostId);
  }
  const difficultyTag = data.fields?.get("Difficulty");
  const hardcoreTag = data.fields?.get("hardcore");
  const difficulty = difficultyTag?.type === 1 ? ["peaceful", "easy", "normal", "hard"][bytes[difficultyTag.payload]!] : undefined;
  const hardcore = hardcoreTag?.type === 1 && bytes[hardcoreTag.payload] === 1;
  const version = data.fields!.get("DataVersion")!;
  const hostFile = Buffer.concat([Buffer.from([10, 0, 0]), bytes.subarray(host.payload, host.end - 1),
    ...(host.fields?.has("DataVersion") ? [] : [bytes.subarray(version.start, version.end)]), Buffer.from([0])]);
  await writeFile(path.join(directory, `${localHostId ?? hostId}.dat`), gzipSync(hostFile), { mode: 0o600 });
  await rm(path.join(target, "session.lock"), { force: true });
  await setLocalPlayer(target);
  return { hostId, difficulty: difficulty ?? "normal", hardcore };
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
async function publishWorld(world: ExistingWorld, checkpoint: string, copy: WorldCopier, signal: AbortSignal,
    writerFd: number | undefined, prepare: (candidate: string) => Promise<void>) {
  await world.assertUnchanged(signal);
  const checkpointDevice = (await lstat(checkpoint, { bigint: true })).dev;
  const final = await snapshot(checkpoint, checkpointDevice, signal);
  const parent = path.dirname(world.location);
  const fs = await statfs(parent, { bigint: true });
  // Both copies may require real blocks even when reflink is requested.
  if (fs.bavail * fs.bsize <= BigInt(final.bytes + world.bytes))
    throw new ExistingWorldFault("world_space");
  const transaction = await mkdtemp(path.join(parent, ".gameharness-backup-"));
  const replacement = path.join(transaction, "world");
  let committing = false;
  try {
    await copy(checkpoint, replacement, signal);
    await prepare(replacement);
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
      const exit = await new Promise<number | null>((resolve, reject) => {
        // The swap holds both vanilla locks and the reservation until it exits.
        const child = spawn("/usr/bin/python3", ["-I", "-S", "-c", exchange, world.location, replacement,
          String(world.source.dev), String(world.source.ino), String(next.dev), String(next.ino)], {
          stdio: ["ignore", "ignore", "ignore", world.sessionFd, lock.fd, ...(writerFd === undefined ? [] : [writerFd])],
        });
        child.once("error", reject);
        child.once("close", resolve);
      });
      if (exit !== 0) {
        if (identity(await lstat(world.location, { bigint: true })) === identity(world.source)) {
          committing = false;
          throw new ExistingWorldFault("publication_failed");
        }
        throw new ExistingWorldFault("publication_unconfirmed");
      }
    } finally { await lock.close(); }
  } finally {
    if (!committing) await rm(transaction, { recursive: true, force: true });
  }
}

export async function publishExistingWorld(world: ExistingWorld, checkpoint: string, player: ExistingWorldPlayer,
    copy: WorldCopier, signal: AbortSignal, writerFd?: number) {
  await publishWorld(world, checkpoint, copy, signal, writerFd, async replacement => {
    await saveWorldAgent(replacement, player, signal);
    const legacy = path.join(path.dirname(agentSaveDirectory(replacement, player)), player.serverId);
    await rm(legacy, { recursive: true, force: true });
    for (const name of restoreFiles) {
      const target = path.join(replacement, name);
      await rm(target, { recursive: true, force: true });
      const source = path.join(`/proc/self/fd/${world.fd}/.`, name);
      if (await exists(source)) await copy(`/proc/self/fd/3/${name}`, target, signal, world.fd);
    }
    const original = await levelData(`/proc/self/fd/${world.fd}/.`);
    const playerTag = original.data.fields?.get("Player");
    await setLocalPlayer(replacement, playerTag && original.bytes.subarray(playerTag.start, playerTag.end));
  });
}

/** The updated host must resume as the local player when the save is reopened in singleplayer. */
export async function publishLanWorld(world: ExistingWorld, checkpoint: string, hostId: string,
    copy: WorldCopier, signal: AbortSignal, writerFd: number, guest?: { localHostId: string; agentId: string }) {
  if (!uuid.test(hostId)) throw new ExistingWorldFault("player_identity");
  await publishWorld(world, checkpoint, copy, signal, writerFd, async replacement => {
    if (guest) {
      const { localHostId, agentId } = guest;
      if (!uuid.test(localHostId) || !uuid.test(agentId) || localHostId === agentId || hostId === agentId)
        throw new ExistingWorldFault("player_identity");
      const agent = await readGzipNbt(path.join(replacement, "playerdata", `${agentId}.dat`));
      if (savedPlayerId(agent.bytes, agent.root) !== agentId) throw new ExistingWorldFault("player_identity");
      if (hostId !== localHostId) await moveHostFiles(replacement, localHostId, hostId, false);
    }
    const host = await readGzipNbt(path.join(replacement, "playerdata", `${hostId}.dat`));
    if (savedPlayerId(host.bytes, host.root) !== hostId) throw new ExistingWorldFault("player_identity");
    const player = Buffer.concat([Buffer.from([10, 0, 6]), Buffer.from("Player"), host.bytes.subarray(host.root.payload)]);
    await setLocalPlayer(replacement, player);
  });
}
