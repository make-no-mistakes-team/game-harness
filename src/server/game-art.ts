import { closeSync, openSync, readSync, statSync } from "node:fs";
import { homedir } from "node:os";
import path from "node:path";
import { inflateRawSync } from "node:zlib";

/**
 * Reads individual textures from the user's own installed Minecraft 1.21.4 client for local display only.
 * Nothing is copied into the repository or distributed; a missing jar simply yields no art.
 */
const KEY = /^(?:(?:item|block)\/[a-z0-9_]{1,48}|gui\/container\/inventory|gui\/sprites\/(?:hud|advancements)\/[a-z0-9_/]{1,48})$/;
const MAX_ENTRY = 2 * 1024 * 1024;

export function artEntry(key: string): string | null {
  if (!KEY.test(key) || key.includes("//") || key.includes("..")) return null;
  return `assets/minecraft/textures/${key}.png`;
}

interface Entry { offset: number; compressed: number; size: number; method: number }

export class GameArt {
  private index: Map<string, Entry> | null = null;
  private readonly cache = new Map<string, Buffer | null>();
  constructor(private readonly jar = path.join(homedir(), ".minecraft/versions/1.21.4/1.21.4.jar")) {}

  private read(fd: number, position: number, length: number) {
    const buffer = Buffer.alloc(length);
    let done = 0;
    while (done < length) {
      const n = readSync(fd, buffer, done, length - done, position + done);
      if (n <= 0) throw new Error("short read");
      done += n;
    }
    return buffer;
  }

  private load(): Map<string, Entry> {
    if (this.index) return this.index;
    const index = new Map<string, Entry>();
    let fd: number | undefined;
    try {
      fd = openSync(this.jar, "r");
      const size = statSync(this.jar).size;
      const tailLength = Math.min(size, 70_000);
      const tail = this.read(fd, size - tailLength, tailLength);
      let eocd = -1;
      for (let i = tail.length - 22; i >= 0; i--) if (tail.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
      if (eocd < 0) throw new Error("not a zip");
      const count = tail.readUInt16LE(eocd + 10), cdSize = tail.readUInt32LE(eocd + 12), cdOffset = tail.readUInt32LE(eocd + 16);
      if (cdSize > 32 * 1024 * 1024 || cdOffset + cdSize > size) throw new Error("invalid central directory");
      const cd = this.read(fd, cdOffset, cdSize);
      let p = 0;
      for (let n = 0; n < count && p + 46 <= cd.length && cd.readUInt32LE(p) === 0x02014b50; n++) {
        const method = cd.readUInt16LE(p + 10), compressed = cd.readUInt32LE(p + 20), full = cd.readUInt32LE(p + 24);
        const nameLength = cd.readUInt16LE(p + 28), extra = cd.readUInt16LE(p + 30), comment = cd.readUInt16LE(p + 32);
        const offset = cd.readUInt32LE(p + 42);
        const name = cd.toString("utf8", p + 46, p + 46 + nameLength);
        if (name.startsWith("assets/minecraft/textures/") && name.endsWith(".png"))
          index.set(name, { offset, compressed, size: full, method });
        p += 46 + nameLength + extra + comment;
      }
    } catch { /* Missing or unreadable jar: no art. */ }
    finally { if (fd !== undefined) closeSync(fd); }
    return (this.index = index);
  }

  png(key: string): Buffer | null {
    const entryName = artEntry(key);
    if (!entryName) return null;
    if (this.cache.has(entryName)) return this.cache.get(entryName)!;
    let result: Buffer | null = null;
    const entry = this.load().get(entryName);
    if (entry && entry.size <= MAX_ENTRY && entry.compressed <= MAX_ENTRY) {
      let fd: number | undefined;
      try {
        fd = openSync(this.jar, "r");
        const header = this.read(fd, entry.offset, 30);
        if (header.readUInt32LE(0) === 0x04034b50) {
          const start = entry.offset + 30 + header.readUInt16LE(26) + header.readUInt16LE(28);
          const data = this.read(fd, start, entry.compressed);
          result = entry.method === 0 ? data : entry.method === 8 ? inflateRawSync(data, { maxOutputLength: MAX_ENTRY }) : null;
          if (result?.length !== entry.size) result = null;
        }
      } catch { result = null; }
      finally { if (fd !== undefined) closeSync(fd); }
    }
    if (!result && key.startsWith("item/")) {
      const name = key.slice(5);
      for (const suffix of ["", "_front", "_side", "_top"]) {
        result = this.png(`block/${name}${suffix}`);
        if (result) break;
      }
    }
    if (this.cache.size < 600) this.cache.set(entryName, result);
    return result;
  }
}
