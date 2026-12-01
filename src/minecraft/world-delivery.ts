import { randomUUID } from "node:crypto";
import type { ChildProcess } from "node:child_process";
import { constants } from "node:fs";
import { open, type FileHandle } from "node:fs/promises";
import path from "node:path";
import { deflateSync, gunzipSync, inflateSync } from "node:zlib";
import { MAX_NBT_BYTES, nbtInt, nbtString, parseWorldNbt, readGzipNbt, WORLD_DATA_VERSION } from "./world-nbt.ts";

export interface DeliveryChest { x: number; y: number; z: number }
const CHEST_NAME = "GameHarness Delivery";
const sector = 4096;
const offsets = [[2, 2], [-2, 2], [2, -2], [-2, -2], [4, 0], [0, 4], [-4, 0], [0, -4],
  [6, 6], [-6, 6], [6, -6], [-6, -6]] as const;

async function tryChest(server: ChildProcess, x: number, z: number, signal: AbortSignal) {
  const { stdin, stdout } = server;
  if (!stdin || !stdout) throw new Error("The owned server console is unavailable.");
  const deadline = AbortSignal.any([signal, AbortSignal.timeout(8_000)]);
  deadline.throwIfAborted();
  const stamp = `GH-delivery-${randomUUID()}`;
  const result = Promise.withResolvers<DeliveryChest | null>();
  let pending = "";
  let placed: DeliveryChest | null = null;
  const output = (chunk: Buffer) => {
    const lines = (pending + chunk.toString("utf8")).split("\n");
    pending = (lines.pop() ?? "").slice(-2048);
    for (const line of lines) {
      const message = /^\[[^\]]+\] \[Server thread\/INFO\]: (.*)$/.exec(line.trimEnd())?.[1];
      if (!message) continue;
      const match = /^Changed the block at (-?\d+), (-?\d+), (-?\d+)$/.exec(message);
      if (match && Number(match[1]) === x && Number(match[3]) === z) placed = { x, y: Number(match[2]), z };
      if (message.endsWith(`[Server] ${stamp}`)) result.resolve(placed);
    }
  };
  const closed = () => result.reject(new Error("The server closed before placing the delivery chest."));
  const abort = () => result.reject(deadline.reason);
  stdout.on("data", output);
  server.once("close", closed);
  deadline.addEventListener("abort", abort, { once: true });
  try {
    const neighbours = ["~1 ~ ~", "~-1 ~ ~", "~ ~ ~1", "~ ~ ~-1"]
      .map(pos => `unless block ${pos} minecraft:chest`).join(" ");
    stdin.write(`execute in minecraft:overworld positioned ${x} 0 ${z} positioned over motion_blocking_no_leaves ` +
      `if block ~ ~ ~ minecraft:air if block ~ ~1 ~ minecraft:air ` +
      `unless block ~ ~-1 ~ minecraft:air unless block ~ ~-1 ~ minecraft:water unless block ~ ~-1 ~ minecraft:lava ${neighbours} ` +
      `run setblock ~ ~ ~ minecraft:chest{CustomName:'${JSON.stringify({ text: CHEST_NAME })}'} keep\nsay ${stamp}\n`,
    error => { if (error) result.reject(error); });
    return await result.promise;
  } finally {
    deadline.removeEventListener("abort", abort);
    server.off("close", closed);
    stdout.off("data", output);
  }
}

/** Reserve a new empty container beside world spawn on the private server. */
export async function prepareDeliveryChest(server: ChildProcess, spawn: { x: number; z: number }, signal: AbortSignal) {
  for (const [dx, dz] of offsets) {
    const placed = await tryChest(server, spawn.x + dx, spawn.z + dz, signal);
    if (placed) return placed;
  }
  throw new Error("No clear delivery-chest location was found near the world's spawn.");
}

async function readExactly(file: FileHandle, length: number, position: number) {
  const bytes = Buffer.alloc(length);
  let done = 0;
  while (done < length) {
    const { bytesRead } = await file.read(bytes, done, length - done, position + done);
    if (!bytesRead) throw new Error("Truncated Minecraft region file.");
    done += bytesRead;
  }
  return bytes;
}

async function writeExactly(file: FileHandle, bytes: Buffer, position: number) {
  let done = 0;
  while (done < bytes.length) {
    const { bytesWritten } = await file.write(bytes, done, bytes.length - done, position + done);
    if (!bytesWritten) throw new Error("Could not write the Minecraft region file.");
    done += bytesWritten;
  }
}

/** Transfer the verified actor's actual saved stacks into the prepared chest.
 * Runs after a clean server save. It preserves unrelated chunk NBT byte for byte. */
export async function depositSavedGoal(world: string, statisticsFile: string, item: string, chest: DeliveryChest) {
  if (!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\.json$/i.test(statisticsFile))
    throw new Error("Missing the verified agent's saved identity.");
  const player = await readGzipNbt(path.join(world, "playerdata", statisticsFile.replace(/\.json$/, ".dat")));
  const inventory = player.root.fields?.get("Inventory");
  if (inventory?.type !== 9 || inventory.elementType !== 10) throw new Error("The verified agent's saved inventory is missing.");
  const stacks = inventory.entries!.filter(stack => nbtString(stack, "id") === item);
  if (!stacks.length || stacks.length > 27) throw new Error("The saved goal items do not fit in one delivery chest.");
  let delivered = 0;
  const items = stacks.map((stack, index) => {
    const count = nbtInt(stack, "count");
    const slot = stack.fields?.get("Slot");
    if (!slot || slot.type !== 1 || count < 1 || count > 99) throw new Error("Invalid saved item stack.");
    delivered += count;
    // Preserve the whole actual ItemStack, including item components.
    return Buffer.concat([player.bytes.subarray(stack.start, slot.payload), Buffer.from([index]),
      player.bytes.subarray(slot.end, stack.end)]);
  });

  const cx = Math.floor(chest.x / 16), cz = Math.floor(chest.z / 16);
  const region = path.join(world, "region", `r.${Math.floor(cx / 32)}.${Math.floor(cz / 32)}.mca`);
  const bucket = ((cx & 31) + (cz & 31) * 32) * 4;
  const file = await open(region, constants.O_RDWR | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const entry = await file.stat();
    if (!entry.isFile() || entry.nlink !== 1 || entry.uid !== process.getuid?.() || entry.size < sector * 2 || entry.size % sector)
      throw new Error("Expected an owned Minecraft region file.");
    const location = await readExactly(file, 4, bucket);
    const start = location.readUIntBE(0, 3) * sector;
    const size = location[3]! * sector;
    if (start < sector * 2 || size < sector || start + size > entry.size) throw new Error("Delivery chunk not saved.");
    const header = await readExactly(file, 5, start);
    const length = header.readUInt32BE(0);
    if (length < 2 || length > size - 4) throw new Error("Invalid Minecraft chunk length.");
    const encoded = await readExactly(file, length - 1, start + 5);
    const compression = header[4];
    const bytes = compression === 1 ? gunzipSync(encoded, { maxOutputLength: MAX_NBT_BYTES }) :
      compression === 2 ? inflateSync(encoded, { maxOutputLength: MAX_NBT_BYTES }) : compression === 3 ? encoded : null;
    if (!bytes) throw new Error("The delivery chunk uses unsupported compression.");
    const chunk = parseWorldNbt(bytes);
    if (nbtInt(chunk, "DataVersion") !== WORLD_DATA_VERSION) throw new Error("Unexpected saved delivery-chunk version.");
    const entities = chunk.fields?.get("block_entities");
    const container = entities?.entries?.find(block => nbtString(block, "id") === "minecraft:chest" &&
      nbtInt(block, "x") === chest.x && nbtInt(block, "y") === chest.y && nbtInt(block, "z") === chest.z);
    const named = container && nbtString(container, "CustomName");
    // Vanilla canonicalizes a plain text component to a JSON string on save.
    const label = named && JSON.parse(named);
    const previous = container?.fields?.get("Items");
    if (!container || label !== CHEST_NAME && label?.text !== CHEST_NAME ||
        previous && (previous.type !== 9 || previous.entries!.length))
      throw new Error("The prepared delivery chest is missing or no longer empty.");
    const count = Buffer.alloc(4);
    count.writeInt32BE(items.length);
    const list = Buffer.concat([Buffer.from([9, 0, 5]), Buffer.from("Items"), Buffer.from([10]), count, ...items]);
    const replacement = Buffer.concat([bytes.subarray(0, previous?.start ?? container.end - 1), list,
      bytes.subarray(previous?.end ?? container.end - 1)]);
    const compressed = deflateSync(replacement);
    const sectors = Math.ceil((compressed.length + 5) / sector);
    const endSector = entry.size / sector;
    if (sectors > 255 || endSector > 0xff_ffff) throw new Error("The delivery chunk exceeds the region encoding limits.");
    // Append before publishing the changed location. A failed write leaves the old chunk readable.
    const payload = Buffer.alloc(sectors * sector);
    payload.writeUInt32BE(compressed.length + 1);
    payload[4] = 2;
    compressed.copy(payload, 5);
    await writeExactly(file, payload, entry.size);
    await file.sync();
    location.writeUIntBE(endSector, 0, 3);
    location[3] = sectors;
    await writeExactly(file, location, bucket);
    await file.sync();
  } finally { await file.close(); }
  return { ...chest, dimension: "minecraft:overworld", item, count: delivered };
}
