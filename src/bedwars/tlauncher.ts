import { createHash } from "node:crypto";
import { createReadStream } from "node:fs";
import { mkdir, readFile, rename, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import path from "node:path";

const VERSION = "1.21.4";
const METADATA_SHA1 = "755438a415fd952f48282c28987ce9c202875bb7";
const CLIENT_SHA1 = "a7e5a6024bfd3cd614625aa05629adf760020304";

type Library = {
  name: string;
  rules?: Array<{ action: string; os?: { name?: string }; features?: unknown }>;
  downloads?: { artifact?: { path: string; sha1: string; url: string; size: number } };
};
interface Metadata {
  id: string;
  libraries: Library[];
  assetIndex: { id: string; sha1: string };
}

export function localBedWarsProfile(name: string): { name: string; id: string } {
  if (!/^[A-Za-z0-9_]{3,16}$/.test(name)) throw new Error("BedWars player names must have 3–16 letters, digits or underscores.");
  const bytes = createHash("md5").update(`OfflinePlayer:${name}`).digest();
  bytes[6] = (bytes[6]! & 0x0f) | 0x30;
  bytes[8] = (bytes[8]! & 0x3f) | 0x80;
  return { name, id: bytes.toString("hex") };
}

export function defaultBedWarsInstallation(): string {
  return process.platform === "darwin"
    ? path.join(homedir(), "Library", "Application Support", "minecraft")
    : path.join(homedir(), ".minecraft");
}

export function localLibraryApplies(library: Library, platform = process.platform, arch = process.arch): boolean {
  const os = platform === "darwin" ? "osx" : "linux";
  const classifier = library.name.split(":")[3];
  if (platform === "darwin" && library.name.startsWith("org.lwjgl:") && classifier?.startsWith("natives-macos")) {
    if (arch === "arm64" ? classifier !== "natives-macos-arm64" : classifier === "natives-macos-arm64") return false;
  }
  if (!library.rules) return true;
  let allowed = false;
  for (const rule of library.rules)
    if (!rule.features && (!rule.os || rule.os.name === os)) allowed = rule.action === "allow";
  return allowed;
}

async function matches(file: string, expected: string, signal: AbortSignal): Promise<boolean> {
  try {
    const hash = createHash("sha1");
    for await (const bytes of createReadStream(file, { signal })) hash.update(bytes);
    return hash.digest("hex") === expected;
  } catch (error) {
    signal.throwIfAborted();
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return false;
    throw error;
  }
}

async function acquire(url: string, destination: string, expected: string, maxBytes: number, signal: AbortSignal) {
  if (await matches(destination, expected, signal)) return;
  const response = await fetch(url, { signal: AbortSignal.any([signal, AbortSignal.timeout(30_000)]) });
  if (!response.ok || !response.body) throw new Error("Pinned Minecraft dependency download failed.");
  const parts: Uint8Array[] = [];
  let size = 0;
  for await (const part of response.body) {
    size += part.length;
    if (size > maxBytes) throw new Error("Pinned Minecraft dependency exceeded its size bound.");
    parts.push(part);
  }
  const bytes = Buffer.concat(parts);
  if (createHash("sha1").update(bytes).digest("hex") !== expected) throw new Error("Pinned Minecraft dependency checksum mismatch.");
  await mkdir(path.dirname(destination), { recursive: true, mode: 0o700 });
  await writeFile(destination + ".tmp", bytes, { mode: 0o600 });
  signal.throwIfAborted();
  await rename(destination + ".tmp", destination);
}

/** Reads installed vanilla assets and adds verified dependencies only to the owned cache. */
export async function prepareTLauncherInstallation(source: string, dataDir: string, signal: AbortSignal) {
  const clientJar = path.join(source, "versions", VERSION, `${VERSION}.jar`);
  if (!await matches(clientJar, CLIENT_SHA1, signal))
    throw new Error("Install and launch vanilla Minecraft 1.21.4 in TLauncher before starting BedWars.");
  const metadata = path.join(dataDir, "bedwars-dependencies", "1.21.4.json");
  await acquire(`https://piston-meta.mojang.com/v1/packages/${METADATA_SHA1}/${VERSION}.json`,
    metadata, METADATA_SHA1, 256 * 1024, signal);
  const version = JSON.parse(await readFile(metadata, "utf8")) as Metadata;
  const assetIndex = path.join(source, "assets", "indexes", `${version.assetIndex.id}.json`);
  if (!await matches(assetIndex, version.assetIndex.sha1, signal))
    throw new Error("The installed Minecraft asset index is incomplete. Launch vanilla 1.21.4 once in TLauncher.");
  const libraries: Array<{ name: string; file: string }> = [];
  for (const library of version.libraries) {
    signal.throwIfAborted();
    if (!localLibraryApplies(library)) continue;
    const artifact = library.downloads?.artifact;
    if (!artifact) continue;
    const installed = path.join(source, "libraries", artifact.path);
    let file = installed;
    if (!await matches(installed, artifact.sha1, signal)) {
      file = path.join(dataDir, "bedwars-dependencies", "libraries", artifact.path);
      await acquire(artifact.url, file, artifact.sha1, artifact.size, signal);
    }
    libraries.push({ name: library.name, file });
  }
  return { libraries, assetIndex: version.assetIndex.id, clientJar };
}
