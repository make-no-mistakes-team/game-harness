import { expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { mkdir, mkdtemp, readdir, readFile, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { gzipSync } from "node:zlib";
import { openExistingWorld, publishExistingWorld, restoreWorldAgent, stageExistingWorld, type WorldCopier } from "../src/minecraft/existing-world.ts";
import { nbtInt, readGzipNbt } from "../src/minecraft/world-nbt.ts";

const int = (value: number) => { const bytes = Buffer.alloc(4); bytes.writeInt32BE(value); return bytes; };
const name = (value: string) => Buffer.concat([Buffer.from([0, value.length]), Buffer.from(value)]);
const tag = (type: number, key: string, value: Buffer) => Buffer.concat([Buffer.from([type]), name(key), value]);
const field = (key: string, value: string) => tag(8, key, name(value));
const number = (key: string, value: number) => tag(3, key, int(value));
const body = (...values: Buffer[]) => Buffer.concat([...values, Buffer.from([0])]);
const compound = (key: string, ...values: Buffer[]) => tag(10, key, body(...values));
const localPlayer = compound("Player", field("custom", "original single-player data"));
const level = (spawnX = -9, player = true) => gzipSync(compound("", compound("Data", number("DataVersion", 4189),
  number("SpawnX", spawnX), ...(player ? [localPlayer] : []))));
const agent = { profileId: "8313662f98f041509be2973882f21de5", serverId: "0e007a4a-13f0-43ec-9ef0-735a2d0aba4b" };
const agentState = (serverId: string) => gzipSync(compound("", field("custom", "agent inventory and position"),
  tag(11, "UUID", Buffer.concat([int(4), Buffer.from(serverId.replaceAll("-", ""), "hex")]))));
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

test.skipIf(process.platform !== "linux")("existing save keeps world changes and the same agent can resume with its saved player data", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "existing-world-"));
  const source = path.join(root, "My world");
  const staged = path.join(root, "staged");
  const signal = new AbortController().signal;
  try {
    await mkdir(path.join(source, "region"), { recursive: true });
    await mkdir(path.join(source, "playerdata"));
    await writeFile(path.join(source, "level.dat"), level());
    await writeFile(path.join(source, "region/r.0.0.mca"), "old terrain");
    const playerFile = `playerdata/${agent.serverId}.dat`;
    await writeFile(path.join(source, playerFile), "human inventory");
    const world = await openExistingWorld(source, signal);
    try {
      await expect(openExistingWorld(source, signal)).rejects.toThrow("Close the selected Minecraft world");
      await stageExistingWorld(world, staged, copy, signal);
      expect((await readGzipNbt(path.join(staged, "level.dat"))).root.fields?.get("Data")?.fields?.has("Player")).toBe(false);
      await restoreWorldAgent(staged, agent, signal);
      expect(await Bun.file(path.join(staged, playerFile)).exists()).toBe(false);
      await expect(publishExistingWorld(world, staged, agent, copy, signal)).rejects.toThrow("did not save the agent's player data");
      const legacy = path.join(staged, ".gameharness", "players", agent.serverId, "playerdata");
      await mkdir(legacy, { recursive: true });
      await writeFile(path.join(legacy, `${agent.serverId}.dat`), agentState(agent.serverId));
      await restoreWorldAgent(staged, agent, signal);
      expect(await readFile(path.join(staged, playerFile))).toEqual(agentState(agent.serverId));
      await mkdir(path.join(staged, "stats"));
      await writeFile(path.join(staged, playerFile), agentState(agent.serverId));
      await writeFile(path.join(staged, `stats/${agent.serverId}.json`), "agent statistics");
      await writeFile(path.join(staged, "level.dat"), level(-11, false));
      await writeFile(path.join(staged, "region/r.0.0.mca"), "changes made by the actor");
      await publishExistingWorld(world, staged, agent, copy, signal);
      const backups = (await readdir(root)).filter(name => name.startsWith(".gameharness-backup-"));
      expect(backups).toHaveLength(1);
      const backup = path.join(root, backups[0]!, "world");
      const manifest = path.join(root, backups[0]!, "backup.json");
      expect(await Bun.file(manifest).json()).toMatchObject({ world: source, backup });
      expect((await stat(manifest)).mode & 0o077).toBe(0);
      expect(await readFile(path.join(source, "region/r.0.0.mca"), "utf8")).toBe("changes made by the actor");
      expect(await readFile(path.join(backup, "region/r.0.0.mca"), "utf8")).toBe("old terrain");
      expect(await readFile(path.join(backup, "level.dat"))).toEqual(level());
      const current = await readGzipNbt(path.join(source, "level.dat"));
      const data = current.root.fields!.get("Data")!;
      const player = data.fields!.get("Player")!;
      expect(nbtInt(data, "SpawnX")).toBe(-11);
      expect(current.bytes.subarray(player.start, player.end)).toEqual(localPlayer);
      expect(await readFile(path.join(source, playerFile), "utf8")).toBe("human inventory");
    } finally { await world.close(); }

    const reopened = await openExistingWorld(source, signal);
    try {
      const next = path.join(root, "next");
      await stageExistingWorld(reopened, next, copy, signal);
      const renamed = { ...agent, serverId: "31c322ee-b4e7-3aaf-8c4d-1601a2a82eb1" };
      await restoreWorldAgent(next, renamed, signal);
      expect(await readFile(path.join(next, `playerdata/${renamed.serverId}.dat`))).toEqual(agentState(renamed.serverId));
      expect(await readFile(path.join(next, `stats/${renamed.serverId}.json`), "utf8")).toBe("agent statistics");
      expect(await Bun.file(path.join(next, playerFile)).exists()).toBe(false);
    } finally { await reopened.close(); }
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("Java modified UTF-8 names in a real NBT compound remain distinct", async () => {
  const dir = await mkdtemp(path.join(tmpdir(), "minecraft-nbt-"));
  try {
    const file = path.join(dir, "level.dat");
    const key = (encoded: number[], value: number) => Buffer.concat([Buffer.from([3, 0, encoded.length, ...encoded]), int(value)]);
    const smile = [0xed, 0xa0, 0xbd, 0xed, 0xb8, 0x80];
    const existing = compound("Data", number("DataVersion", 4189), key(smile, 1),
      key([...smile.slice(0, -1), 0x81], 2), key([0xc0, 0x80], 3));
    await writeFile(file, gzipSync(compound("", existing)));
    const data = (await readGzipNbt(file)).root.fields!.get("Data")!;
    expect(nbtInt(data, "😀")).toBe(1);
    expect(nbtInt(data, "😁")).toBe(2);
    expect(nbtInt(data, "\0")).toBe(3);
    await writeFile(file, gzipSync(compound("", compound("Data", key(smile, 1), key(smile, 2)))));
    await expect(readGzipNbt(file)).rejects.toThrow("Duplicate Minecraft NBT tag");
  } finally { await rm(dir, { recursive: true, force: true }); }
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
      await expect(publishExistingWorld(world, staged, agent, copy, signal)).rejects.toThrow("changed during the run");
      expect(await readFile(path.join(source, "outside-edit"), "utf8")).toBe("original player's edit");
    } finally { await world.close(); }
  } finally { await rm(root, { recursive: true, force: true }); }
});
