import { constants } from "node:fs";
import { open } from "node:fs/promises";
import { gunzipSync } from "node:zlib";

export const WORLD_DATA_VERSION = 4189;
export const MAX_NBT_BYTES = 16 * 1024 * 1024;

export interface NbtTag {
  type: number;
  start: number;
  payload: number;
  end: number;
  value?: number | string;
  fields?: Map<string, NbtTag>;
  entries?: NbtTag[];
  elementType?: number;
}

/** Parse offsets as well as structure so edits can preserve untouched bytes,
 * including Java's modified UTF-8 strings and arrays of 64-bit values. */
export function parseWorldNbt(bytes: Buffer): NbtTag {
  if (!bytes.length || bytes.length > MAX_NBT_BYTES) throw new Error("Minecraft NBT exceeds the supported size.");
  let cursor = 0;
  let remainingTags = 250_000;
  function take(length: number) {
    if (length < 0 || cursor + length > bytes.length) throw new Error("Invalid Minecraft NBT length.");
    const start = cursor;
    cursor += length;
    return start;
  }
  const byte = () => bytes.readUInt8(take(1));
  const int = () => bytes.readInt32BE(take(4));
  function string() {
    const length = bytes.readUInt16BE(take(2));
    const offset = take(length);
    return bytes.toString("utf8", offset, offset + length);
  }
  function tag(type: number, start: number, depth: number): NbtTag {
    if (depth > 128 || --remainingTags < 0) throw new Error("Minecraft NBT is too complex.");
    const node: NbtTag = { type, start, payload: cursor, end: cursor };
    switch (type) {
      case 1: node.value = bytes.readInt8(take(1)); break;
      case 2: node.value = bytes.readInt16BE(take(2)); break;
      case 3: node.value = int(); break;
      case 4: case 6: take(8); break;
      case 5: take(4); break;
      case 7: take(int()); break;
      case 8: node.value = string(); break;
      case 9: {
        const item = byte(), count = int();
        if (count < 0 || count > remainingTags || (count > 0 && (item < 1 || item > 12)))
          throw new Error("Invalid Minecraft NBT list.");
        node.elementType = item;
        node.entries = [];
        for (let i = 0; i < count; i++) node.entries.push(tag(item, cursor, depth + 1));
        break;
      }
      case 10: {
        node.fields = new Map();
        for (;;) {
          const childStart = cursor;
          const child = byte();
          if (child === 0) break;
          const name = string();
          if (node.fields.has(name)) throw new Error("Duplicate Minecraft NBT tag.");
          node.fields.set(name, tag(child, childStart, depth + 1));
        }
        break;
      }
      case 11: take(int() * 4); break;
      case 12: take(int() * 8); break;
      default: throw new Error("Unknown Minecraft NBT tag.");
    }
    node.end = cursor;
    return node;
  }
  if (byte() !== 10) throw new Error("Expected a Minecraft NBT compound.");
  string();
  const root = tag(10, 0, 0);
  if (cursor !== bytes.length) throw new Error("Unexpected trailing Minecraft NBT data.");
  return root;
}

export function nbtInt(compound: NbtTag, key: string) {
  const tag = compound.fields?.get(key);
  if (!tag || tag.type !== 3 || typeof tag.value !== "number") throw new Error(`Missing Minecraft NBT integer ${key}.`);
  return tag.value;
}

export function nbtString(compound: NbtTag, key: string) {
  const tag = compound.fields?.get(key);
  return tag?.type === 8 && typeof tag.value === "string" ? tag.value : undefined;
}

export async function readGzipNbt(file: string) {
  const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const entry = await handle.stat();
    if (!entry.isFile() || entry.nlink !== 1 || entry.uid !== process.getuid?.() || entry.size > MAX_NBT_BYTES)
      throw new Error("Expected a regular owned Minecraft save file.");
    const bytes = gunzipSync(await handle.readFile(), { maxOutputLength: MAX_NBT_BYTES });
    return { bytes, root: parseWorldNbt(bytes) };
  } finally { await handle.close(); }
}
