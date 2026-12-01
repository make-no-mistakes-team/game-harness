import { expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { deflateSync, gzipSync, inflateSync } from "node:zlib";
import { openExistingWorld, publishExistingWorld, stageExistingWorld, type WorldCopier } from "../src/minecraft/existing-world.ts";
import { depositSavedGoal } from "../src/minecraft/world-delivery.ts";
import { nbtInt, nbtString, parseWorldNbt, readGzipNbt } from "../src/minecraft/world-nbt.ts";

const int = (value: number) => { const bytes = Buffer.alloc(4); bytes.writeInt32BE(value); return bytes; };
const name = (value: string) => Buffer.concat([Buffer.from([0, value.length]), Buffer.from(value)]);
const tag = (type: number, key: string, value: Buffer) => Buffer.concat([Buffer.from([type]), name(key), value]);
const field = (key: string, value: string) => tag(8, key, name(value));
const number = (key: string, value: number) => tag(3, key, int(value));
const body = (...values: Buffer[]) => Buffer.concat([...values, Buffer.from([0])]);
const compound = (key: string, ...values: Buffer[]) => tag(10, key, body(...values));
const list = (key: string, ...values: Buffer[]) => tag(9, key, Buffer.concat([Buffer.from([10]), int(values.length), ...values]));
const level = (version = 4189) => gzipSync(compound("", compound("Data", number("DataVersion", version), number("SpawnX", -9),
  number("SpawnZ", 24), compound("Player", field("custom", "original single-player data")))));
const copy: WorldCopier = async (source, target, signal, fd) => {
  const exit = await new Promise<number | null>((resolve, reject) => {
    const process = spawn("cp", ["-R", "-P", "--", source, target], {
      signal, stdio: fd === undefined ? "ignore" : ["ignore", "ignore", "ignore", fd],
    });
    process.once("close", resolve);
    process.once("error", reject);
  });
  if (exit !== 0) throw new Error("Fixture copy failed");
};

test.skipIf(process.platform !== "linux")("existing save is leased, stages a separate actor and publishes with original player data and a backup", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "existing-world-"));
  const source = path.join(root, "My world");
  const staged = path.join(root, "staged");
  const signal = new AbortController().signal;
  try {
    await mkdir(path.join(source, "region"), { recursive: true });
    await mkdir(path.join(source, "playerdata"));
    await writeFile(path.join(source, "level.dat"), level());
    await writeFile(path.join(source, "region/r.0.0.mca"), "old terrain");
    await writeFile(path.join(source, "playerdata/human.dat"), "human inventory");
    const world = await openExistingWorld(source, signal);
    try {
      expect(world.spawn).toEqual({ x: -9, z: 24 });
      await expect(openExistingWorld(source, signal)).rejects.toThrow("Close the selected Minecraft world");
      await stageExistingWorld(world, staged, copy, signal);
      expect((await readGzipNbt(path.join(staged, "level.dat"))).root.fields?.get("Data")?.fields?.has("Player")).toBe(false);
      expect(await Bun.file(path.join(staged, "playerdata/human.dat")).exists()).toBe(false);
      await mkdir(path.join(staged, "playerdata"));
      await writeFile(path.join(staged, "playerdata/agent.dat"), "agent inventory");
      await writeFile(path.join(staged, "region/r.0.0.mca"), "changes made by the actor");
      const saved = await publishExistingWorld(world, staged, copy, signal);
      expect(saved.path).toBe(source);
      expect(await readFile(path.join(source, "region/r.0.0.mca"), "utf8")).toBe("changes made by the actor");
      expect(await readFile(path.join(saved.backup, "region/r.0.0.mca"), "utf8")).toBe("old terrain");
      expect(await readFile(path.join(source, "level.dat"))).toEqual(level());
      expect(await readFile(path.join(source, "playerdata/human.dat"), "utf8")).toBe("human inventory");
      expect(await Bun.file(path.join(source, "playerdata/agent.dat")).exists()).toBe(false);
    } finally { await world.close(); }
  } finally { await rm(root, { recursive: true, force: true }); }
});

test.skipIf(process.platform !== "linux")("publication refuses a source changed during the attempt", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "existing-world-conflict-"));
  const source = path.join(root, "save"), staged = path.join(root, "staged");
  const signal = new AbortController().signal;
  try {
    await mkdir(source);
    await writeFile(path.join(source, "level.dat"), level());
    const world = await openExistingWorld(source, signal);
    try {
      await stageExistingWorld(world, staged, copy, signal);
      await writeFile(path.join(source, "outside-edit"), "original player's edit");
      await expect(publishExistingWorld(world, staged, copy, signal)).rejects.toThrow("changed during the run");
      expect(await readFile(path.join(source, "outside-edit"), "utf8")).toBe("original player's edit");
    } finally { await world.close(); }
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("delivery moves actual saved stacks into the prepared chest and leaves unrelated chunk data intact", async () => {
  const world = await mkdtemp(path.join(tmpdir(), "delivery-chest-"));
  const player = "0e007a4a-13f0-43ec-9ef0-735a2d0aba4b";
  const chest = { x: 2, y: 63, z: 2 };
  try {
    await mkdir(path.join(world, "region"));
    await mkdir(path.join(world, "playerdata"));
    const stack = (slot: number, id: string, count: number) =>
      body(tag(1, "Slot", Buffer.from([slot])), field("id", id), number("count", count));
    await writeFile(path.join(world, `playerdata/${player}.dat`), gzipSync(compound("", list("Inventory",
      stack(7, "minecraft:diamond", 3), stack(8, "minecraft:coal", 4)))));
    const name = field("CustomName", '"GameHarness Delivery"');
    const unrelated = field("unchanged", "original chunk data");
    const nbt = compound("", number("DataVersion", 4189), unrelated, list("block_entities", body(field("id", "minecraft:chest"),
      number("x", chest.x), number("y", chest.y), number("z", chest.z), name)));
    const source = deflateSync(nbt);
    const region = Buffer.alloc(3 * 4096);
    region.writeUIntBE(2, 0, 3);
    region[3] = 1;
    region.writeUInt32BE(source.length + 1, 8192);
    region[8196] = 2;
    source.copy(region, 8197);
    const file = path.join(world, "region/r.0.0.mca");
    await writeFile(file, region);
    const delivery = await depositSavedGoal(world, `${player}.json`, "minecraft:diamond", chest);
    expect(delivery.count).toBe(3);
    const saved = await readFile(file);
    const offset = saved.readUIntBE(0, 3) * 4096;
    const edited = inflateSync(saved.subarray(offset + 5, offset + 4 + saved.readUInt32BE(offset)));
    const parsed = parseWorldNbt(edited);
    expect(edited.includes(unrelated)).toBe(true);
    const contents = parsed.fields!.get("block_entities")!.entries![0]!.fields!.get("Items")!.entries!;
    expect(contents).toHaveLength(1);
    expect(nbtString(contents[0]!, "id")).toBe("minecraft:diamond");
    expect(nbtInt(contents[0]!, "count")).toBe(3);
    await expect(depositSavedGoal(world, `${player}.json`, "minecraft:diamond", chest)).rejects.toThrow("no longer empty");
  } finally { await rm(world, { recursive: true, force: true }); }
});
