import { expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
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
const agent = "0e007a4a-13f0-43ec-9ef0-735a2d0aba4b";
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
    const playerFile = `playerdata/${agent}.dat`;
    await writeFile(path.join(source, playerFile), "human inventory");
    const world = await openExistingWorld(source, signal);
    try {
      await expect(openExistingWorld(source, signal)).rejects.toThrow("Close the selected Minecraft world");
      await stageExistingWorld(world, staged, copy, signal);
      expect((await readGzipNbt(path.join(staged, "level.dat"))).root.fields?.get("Data")?.fields?.has("Player")).toBe(false);
      await restoreWorldAgent(staged, agent, signal);
      expect(await Bun.file(path.join(staged, playerFile)).exists()).toBe(false);
      await expect(publishExistingWorld(world, staged, agent, copy, signal)).rejects.toThrow("did not save the agent's player data");
      await mkdir(path.join(staged, "playerdata"));
      await mkdir(path.join(staged, "stats"));
      await writeFile(path.join(staged, playerFile), "agent inventory and position");
      await writeFile(path.join(staged, `stats/${agent}.json`), "agent statistics");
      await writeFile(path.join(staged, "level.dat"), level(-11, false));
      await writeFile(path.join(staged, "region/r.0.0.mca"), "changes made by the actor");
      const saved = await publishExistingWorld(world, staged, agent, copy, signal);
      expect(saved.path).toBe(source);
      expect(await readFile(path.join(source, "region/r.0.0.mca"), "utf8")).toBe("changes made by the actor");
      expect(await readFile(path.join(saved.backup, "region/r.0.0.mca"), "utf8")).toBe("old terrain");
      expect(await readFile(path.join(saved.backup, "level.dat"))).toEqual(level());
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
      await restoreWorldAgent(next, agent, signal);
      expect(await readFile(path.join(next, playerFile), "utf8")).toBe("agent inventory and position");
      expect(await readFile(path.join(next, `stats/${agent}.json`), "utf8")).toBe("agent statistics");
    } finally { await reopened.close(); }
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
      await expect(publishExistingWorld(world, staged, agent, copy, signal)).rejects.toThrow("changed during the run");
      expect(await readFile(path.join(source, "outside-edit"), "utf8")).toBe("original player's edit");
    } finally { await world.close(); }
  } finally { await rm(root, { recursive: true, force: true }); }
});
