import { createHash } from "node:crypto";
import { constants } from "node:fs";
import { lstat, open, readdir, realpath, rm, statfs } from "node:fs/promises";
import path from "node:path";
import { z } from "zod";
import { diskBytes } from "../agent/storage.ts";
import { privateJson } from "../minecraft/client.ts";

export const BEDWARS_ARTIFACT_LIMIT_BYTES = 50 * 1024 ** 3;
export const BEDWARS_ARTIFACT_REGISTRATION = Object.freeze({ schemaVersion: 1, owner: "gameharness-bedwars" });
const MAX_UNPINNED = 10;
const MAX_AGE_MS = 14 * 24 * 60 * 60 * 1000;
const payloads = ["server", "red", "blue", "green", "yellow", "match-events.jsonl"] as const;
const assetObjectLinks = new Set(["red", "blue", "green", "yellow"]
  .map(slot => `${slot}/native-client/assets/objects`));
const protectedMarkers = ["pin.json", "frozen.json", "active.json", "active.lock"];
const declarationSchema = z.object({
  matchId: z.uuid(), startedAt: z.iso.datetime(),
  artifactRetention: z.object({ schemaVersion: z.literal(1), owner: z.literal("gameharness-bedwars") }).strict(),
  pinned: z.boolean().optional(), frozen: z.boolean().optional(),
});
const outcomeSchema = z.object({ matchId: z.uuid(), endedAt: z.iso.datetime(), drained: z.boolean() });
const expirySchema = z.object({
  schemaVersion: z.literal(1), matchId: z.uuid(), status: z.enum(["deleting", "expired"]),
  requestedAt: z.iso.datetime(), expiredAt: z.iso.datetime().nullable(), reason: z.enum(["age", "count", "bytes", "interrupted"]),
  declarationSha256: z.string().regex(/^[a-f0-9]{64}$/), outcomeSha256: z.string().regex(/^[a-f0-9]{64}$/),
  payloads: z.array(z.string()),
}).strict();
type Expiry = z.infer<typeof expirySchema>;
interface Candidate {
  directory: string;
  matchId: string;
  endedAt: number;
  declarationSha256: string;
  outcomeSha256: string;
  pending: Expiry | null;
}

const hash = (value: Buffer) => createHash("sha256").update(value).digest("hex");
async function exists(file: string) {
  try { await lstat(file); return true; }
  catch (error) { if ((error as NodeJS.ErrnoException).code === "ENOENT") return false; throw error; }
}
async function archiveBytes(directory: string, signal?: AbortSignal): Promise<number> {
  if (process.platform === "linux") return await diskBytes(directory, signal);
  async function walk(file: string): Promise<number> {
    signal?.throwIfAborted();
    const stat = await lstat(file);
    let bytes = stat.blocks * 512;
    if (stat.isDirectory()) for (const name of await readdir(file))
      bytes += await walk(path.join(file, name));
    return bytes;
  }
  return await walk(directory);
}
async function metadata(file: string) {
  const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const stat = await handle.stat();
    if (!stat.isFile() || stat.uid !== process.getuid?.() || stat.size > 64 * 1024)
      throw new Error("Unowned BedWars metadata");
    const bytes = Buffer.alloc(64 * 1024 + 1);
    let total = 0;
    while (total < bytes.length) {
      const result = await handle.read(bytes, total, bytes.length - total, null);
      if (!result.bytesRead) break;
      total += result.bytesRead;
    }
    if (total > 64 * 1024) throw new Error("Oversized BedWars metadata");
    const value = bytes.subarray(0, total);
    return { json: JSON.parse(value.toString("utf8")), hash: hash(value) };
  } finally { await handle.close(); }
}
async function protectedRun(directory: string) {
  for (const marker of protectedMarkers) if (await exists(path.join(directory, marker))) return true;
  return false;
}
async function inspect(directory: string, now: number) {
  try {
    const stat = await lstat(directory);
    if (!stat.isDirectory() || stat.isSymbolicLink() || stat.uid !== process.getuid?.() ||
      (stat.mode & 0o077) !== 0 || await realpath(directory) !== path.resolve(directory)) return null;
    const declaration = await metadata(path.join(directory, "declaration.json"));
    const declared = declarationSchema.parse(declaration.json);
    if (!new RegExp(`^${declared.matchId}-[A-Za-z0-9]+$`).test(path.basename(directory))) return null;
    const pinned = declared.pinned === true || declared.frozen === true || await protectedRun(directory);
    const startedAt = Date.parse(declared.startedAt);
    if (startedAt > now) return null;
    let outcome;
    try { outcome = await metadata(path.join(directory, "outcome.json")); }
    catch { return { pinned, candidate: null, expired: false }; }
    const ended = outcomeSchema.parse(outcome.json);
    if (ended.matchId !== declared.matchId || !ended.drained || Date.parse(ended.endedAt) < startedAt || Date.parse(ended.endedAt) > now)
      return { pinned, candidate: null, expired: false };
    let receipt: Expiry | null = null;
    if (await exists(path.join(directory, "expired.json"))) {
      receipt = expirySchema.parse((await metadata(path.join(directory, "expired.json"))).json);
      if (receipt.matchId !== declared.matchId || receipt.declarationSha256 !== declaration.hash ||
        receipt.outcomeSha256 !== outcome.hash || JSON.stringify(receipt.payloads) !== JSON.stringify(payloads)) return null;
    }
    return { pinned, expired: receipt?.status === "expired", candidate: pinned ? null : {
      directory, matchId: declared.matchId, endedAt: Date.parse(ended.endedAt), declarationSha256: declaration.hash,
      outcomeSha256: outcome.hash, pending: receipt?.status === "deleting" ? receipt : null,
    } satisfies Candidate };
  } catch {
    // Unregistered or unreadable material remains protected and counted by du.
    return null;
  }
}

async function checkPayload(directory: string, file: string, device: number, signal?: AbortSignal): Promise<void> {
  signal?.throwIfAborted();
  const stat = await lstat(file);
  if (stat.dev !== device || stat.uid !== process.getuid?.())
    throw new Error("BedWars payload ownership is uncertain");
  if (stat.isSymbolicLink()) {
    // prepareAgentAssets creates these links to shared installed content. They
    // are owned directory entries; recursive rm unlinks them without traversal.
    if (!assetObjectLinks.has(path.relative(directory, file)))
      throw new Error("BedWars payload ownership is uncertain");
    return;
  }
  if (!(stat.isFile() || stat.isDirectory())) throw new Error("BedWars payload ownership is uncertain");
  if (stat.isDirectory()) for (const entry of await readdir(file))
    await checkPayload(directory, path.join(file, entry), device, signal);
}

async function expire(candidate: Candidate, reason: Expiry["reason"], signal?: AbortSignal) {
  const current = await inspect(candidate.directory, Date.now());
  const owned = current?.candidate;
  if (!owned || current.expired || owned.declarationSha256 !== candidate.declarationSha256 || owned.outcomeSha256 !== candidate.outcomeSha256)
    throw new Error("BedWars expiry ownership changed");
  const device = (await lstat(candidate.directory)).dev;
  for (const name of payloads) {
    const file = path.join(candidate.directory, name);
    if (await exists(file)) await checkPayload(candidate.directory, file, device, signal);
  }
  signal?.throwIfAborted();
  const receipt: Expiry = candidate.pending ?? {
    schemaVersion: 1, matchId: candidate.matchId, status: "deleting", requestedAt: new Date().toISOString(), expiredAt: null,
    reason, declarationSha256: candidate.declarationSha256, outcomeSha256: candidate.outcomeSha256, payloads: [...payloads],
  };
  const file = path.join(candidate.directory, "expired.json");
  await privateJson(file, receipt);
  for (const name of payloads) {
    signal?.throwIfAborted();
    if (await protectedRun(candidate.directory)) throw new Error("BedWars run became pinned during expiry");
    await rm(path.join(candidate.directory, name), { recursive: true, force: true });
  }
  await privateJson(file, { ...receipt, status: "expired", expiredAt: new Date().toISOString() });
}

/** Caller holds the BedWars match ownership lock throughout admission and run.
 * A pin.json or frozen.json entry protects a run. Only registered, drained
 * runs own the fixed payload paths above; outcomes and usage remain durable. */
export async function admitBedWarsArtifacts(archive: string, reservationBytes: number, signal?: AbortSignal) {
  signal?.throwIfAborted();
  if (!Number.isSafeInteger(reservationBytes) || reservationBytes < 1 || reservationBytes > BEDWARS_ARTIFACT_LIMIT_BYTES)
    throw new Error("Invalid BedWars evidence reservation");
  const root = path.resolve(archive), stat = await lstat(root);
  if (!stat.isDirectory() || stat.isSymbolicLink() || stat.uid !== process.getuid?.() || await realpath(root) !== root)
    throw new Error("BedWars archive ownership is uncertain");
  const now = Date.now();
  const candidates: Candidate[] = [];
  let unpinned = 0;
  for (const name of await readdir(root)) {
    signal?.throwIfAborted();
    const entry = await inspect(path.join(root, name), now);
    if (!entry || entry.expired) continue;
    if (!entry.pinned) unpinned++;
    if (entry.candidate) candidates.push(entry.candidate);
  }
  candidates.sort((a, b) => a.endedAt - b.endedAt || a.matchId.localeCompare(b.matchId));
  let used = await archiveBytes(root, signal);
  const expired: string[] = [];
  for (const candidate of candidates) {
    const ageExpired = now - candidate.endedAt >= MAX_AGE_MS;
    const tooMany = unpinned + 1 > MAX_UNPINNED;
    const tooLarge = used + reservationBytes > BEDWARS_ARTIFACT_LIMIT_BYTES;
    if (!candidate.pending && !ageExpired && !tooMany && !tooLarge) continue;
    await expire(candidate, candidate.pending ? "interrupted" : ageExpired ? "age" : tooMany ? "count" : "bytes", signal);
    expired.push(candidate.matchId);
    unpinned--;
    used = await archiveBytes(root, signal);
  }
  const free = await statfs(root, { bigint: true });
  signal?.throwIfAborted();
  if (unpinned + 1 > MAX_UNPINNED || used + reservationBytes > BEDWARS_ARTIFACT_LIMIT_BYTES ||
    free.bavail * free.bsize < BigInt(reservationBytes))
    throw new Error("Protected BedWars evidence fills the available storage budget");
  return { usedBytes: used, reservationBytes, expired };
}
