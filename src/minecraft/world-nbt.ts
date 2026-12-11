import { constants } from "node:fs";
import { open } from "node:fs/promises";
import { gunzipSync } from "node:zlib";

export const WORLD_DATA_VERSION = 4189;
const MAX_NBT_BYTES = 16 * 1024 * 1024;

export interface NbtTag {
  type: number;
  start: number;
  payload: number;
  end: number;
  value?: number;
  fields?: Map<string, NbtTag>;
}

/** Parse offsets as well as structure so edits can preserve untouched bytes,
 * including Java's modified UTF-8 strings and arrays of 64-bit values. */
function parseWorldNbt(bytes: Buffer): NbtTag {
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
    const end = offset + length;
    // DataInput.readUTF encodes UTF-16 code units, including surrogate halves.
    // A standard UTF-8 decoder would collapse distinct keys into replacement characters.
    const units = Buffer.allocUnsafe(length * 2);
    let input = offset;
    let output = 0;
    function continuation() {
      if (input === end || (bytes[input]! & 0xc0) !== 0x80)
        throw new Error("Invalid Minecraft NBT name encoding.");
      return bytes[input++]! & 0x3f;
    }
    while (input < end) {
      const first = bytes[input++]!;
      let unit: number;
      if (first < 0x80) unit = first;
      else if ((first & 0xe0) === 0xc0) unit = ((first & 0x1f) << 6) | continuation();
      else if ((first & 0xf0) === 0xe0) unit = ((first & 0x0f) << 12) | (continuation() << 6) | continuation();
      else throw new Error("Invalid Minecraft NBT name encoding.");
      units.writeUInt16LE(unit, output);
      output += 2;
    }
    return units.toString("utf16le", 0, output);
  }
  function tag(type: number, start: number, depth: number): NbtTag {
    if (depth > 128 || --remainingTags < 0) throw new Error("Minecraft NBT is too complex.");
    const node: NbtTag = { type, start, payload: cursor, end: cursor };
    switch (type) {
      case 1: take(1); break;
      case 2: take(2); break;
      case 3: node.value = int(); break;
      case 4: case 6: take(8); break;
      case 5: take(4); break;
      case 7: take(int()); break;
      case 8: take(bytes.readUInt16BE(take(2))); break;
      case 9: {
        const item = byte(), count = int();
        if (count < 0 || count > remainingTags || (count > 0 && (item < 1 || item > 12)))
          throw new Error("Invalid Minecraft NBT list.");
        for (let i = 0; i < count; i++) tag(item, cursor, depth + 1);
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
