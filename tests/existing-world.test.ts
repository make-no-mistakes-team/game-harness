import { expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { open, mkdir, mkdtemp, readdir, readFile, rm, stat, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { gzipSync } from "node:zlib";
import { openExistingWorld, publishExistingWorld, publishLanWorld, restoreWorldAgent, stageExistingWorld,
  stageLanWorld, type WorldCopier } from "../src/minecraft/existing-world.ts";
import { nbtInt, readGzipNbt } from "../src/minecraft/world-nbt.ts";
import { bindLanHost, integratedHostName, LanSaveLog } from "../src/minecraft/lan-host.ts";
import { LAN_GUEST_NAME, offlineUuid } from "../src/minecraft/local-profile.ts";
import { createWriterLease } from "../src/agent/writer-lease.ts";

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
      await restoreWorldAgent(next, { ...agent, profileId: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" }, signal);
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

test("LAN log requires the ordered shutdown and detects a replacement integrated server", () => {
  const save = new LanSaveLog();
  const line = (message: string, thread = "Server thread") => `[12:12:12] [${thread}/INFO]: ${message}\n`;
  const dimensions = "ThreadedAnvilChunkStorage: All dimensions are saved";
  save.append(line(dimensions));
  save.append(line("Stopping server", "Render thread"));
  expect(save.stopping).toBe(false);
  save.append(line("Stopping server").slice(0, -6));
  expect(save.stopping).toBe(false);
  save.append(line("Stopping server").slice(-6) + line("Saving worlds") + line(dimensions));
  expect(save.stopping).toBe(true);
  expect(save.saved).toBe(false);
  save.append(line("Saving players") + line("Saving worlds") + line(dimensions));
  expect(save.saved).toBe(true);
  save.append("[12:12:12] [Server thread/WARN]: Failed to save player data for Fixture\n");
  expect(save.saved).toBe(false);
  const failedLevel = new LanSaveLog();
  failedLevel.append(line("Stopping server") + "[12:12:12] [Server thread/ERROR]: Failed to save level Fixture\n" +
    line("Saving players") + line("Saving worlds") + line(dimensions));
  expect(failedLevel.saved).toBe(false);
  save.append(line("Starting integrated minecraft server version 1.21.4"));
  expect(save.replaced).toBe(true);
});

test.skipIf(process.platform !== "linux")("LAN transfer restores both online UUIDs and makes the final host the singleplayer character", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "lan-shared-save-"));
  const source = path.join(root, "save"), staged = path.join(root, "staged");
  const signal = AbortSignal.timeout(6000);
  const hostId = "5b9e71e3-ea29-4e96-841c-421dda290614";
  const guestId = "9f949f0f-f13f-43fb-91e0-63a970e6b78a";
  const player = (key: string, id: string, inventory: number) => compound(key,
    tag(11, "UUID", Buffer.concat([int(4), Buffer.from(id.replaceAll("-", ""), "hex")])),
    number("testInventoryCount", inventory), field("Dimension", "minecraft:the_nether"));
  const hostFile = `playerdata/${hostId}.dat`, guestFile = `playerdata/${guestId}.dat`;
  try {
    await mkdir(path.join(source, "playerdata"), { recursive: true });
    await writeFile(path.join(source, "level.dat"), gzipSync(compound("", compound("Data", number("DataVersion", 4189),
      tag(1, "Difficulty", Buffer.from([3])), player("Player", hostId, 17)))));
    await writeFile(path.join(source, hostFile), gzipSync(player("", hostId, 2)));
    await writeFile(path.join(source, guestFile), gzipSync(player("", guestId, 30)));
    const world = await openExistingWorld(source, signal);
    const lease = await createWriterLease(root, signal);
    try {
      expect(await stageLanWorld(world, staged, guestId, copy, signal)).toEqual({ hostId, difficulty: "hard", hardcore: false });
      const stagedHost = await readGzipNbt(path.join(staged, hostFile));
      expect(nbtInt(stagedHost.root, "testInventoryCount")).toBe(17);
      expect(nbtInt(stagedHost.root, "DataVersion")).toBe(4189);
      expect(await readFile(path.join(staged, guestFile))).toEqual(gzipSync(player("", guestId, 30)));
      await writeFile(path.join(staged, hostFile), gzipSync(player("", hostId, 41)));
      await writeFile(path.join(staged, guestFile), gzipSync(player("", guestId, 22)));
      await publishLanWorld(world, staged, hostId, copy, signal, lease.fd);
      const saved = (await readGzipNbt(path.join(source, "level.dat"))).root.fields!.get("Data")!.fields!.get("Player")!;
      expect(nbtInt(saved, "testInventoryCount")).toBe(41);
      expect(await readFile(path.join(source, guestFile))).toEqual(gzipSync(player("", guestId, 22)));
      expect((await readdir(root)).filter(name => name.startsWith(".gameharness-backup-")).length).toBe(1);
    } finally { await lease.close(); await world.close(); }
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

for (const difficulty of [0, 3]) test.skipIf(process.platform !== "linux")("existing folder preserves difficulty " + difficulty + " and exact trailing space", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "world-difficulty-"));
  const source = path.join(root, "World "), neighbor = path.join(root, "World");
  const staged = path.join(root, "staged"), signal = new AbortController().signal;
  const data = gzipSync(compound("", compound("Data", number("DataVersion", 4189), number("GameType", 0),
    tag(1, "Difficulty", Buffer.from([difficulty])), tag(1, "DifficultyLocked", Buffer.from([1])))));
  try {
    await mkdir(source); await mkdir(neighbor);
    await writeFile(path.join(source, "level.dat"), data);
    await writeFile(path.join(neighbor, "level.dat"), level());
    const world = await openExistingWorld(source, signal);
    try {
      expect(world.location).toBe(source);
      expect(world.settings).toEqual({ difficulty: difficulty === 0 ? "peaceful" : "hard", hardcore: false, gameType: 0 });
      await stageExistingWorld(world, staged, copy, signal);
      await mkdir(path.join(staged, "playerdata"));
      await writeFile(path.join(staged, "playerdata", agent.serverId + ".dat"), agentState(agent.serverId));
      await publishExistingWorld(world, staged, agent, copy, signal);
      expect(await readFile(path.join(source, "level.dat"))).toEqual(data);
      expect(await readFile(path.join(neighbor, "level.dat"))).toEqual(level());
    } finally { await world.close(); }
  } finally { await rm(root, { recursive: true, force: true }); }
});

test.skipIf(process.platform !== "linux")("world paths reject parent traversal before following symlinks", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "world-parent-"));
  const one = path.join(root, "saves/World"), two = path.join(root, "archive/World");
  try {
    await mkdir(one, { recursive: true }); await mkdir(two, { recursive: true });
    await mkdir(path.join(root, "archive/other"));
    await symlink(path.join(root, "archive/other"), path.join(root, "saves/link"));
    await writeFile(path.join(one, "level.dat"), "first");
    await writeFile(path.join(two, "level.dat"), "second");
    const ambiguous = root + "/saves/link/../World";
    await expect(openExistingWorld(ambiguous, new AbortController().signal)).rejects.toThrow("no parent");
    await expect(bindLanHost(ambiguous, 25565, new AbortController().signal)).rejects.toThrow("no parent");
    await expect(bindLanHost("~/saves/../World", 25565, new AbortController().signal)).rejects.toThrow("no parent");
    expect(await readFile(path.join(one, "level.dat"), "utf8")).toBe("first");
    expect(await readFile(path.join(two, "level.dat"), "utf8")).toBe("second");
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("the pinned log identifies only the current integrated owner on the selected port", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "integrated-owner-"));
  const file = await open(path.join(root, "latest.log"), "w+");
  const owner = () => file.stat().then(s => integratedHostName(file, s.size, 25431, AbortSignal.timeout(2000)));
  const start = "[12:00:00] [Server thread/INFO]: Starting integrated minecraft server version 1.21.4\n";
  const name = "[12:00:02] [Server thread/INFO]: Captain[local:E:00abcd] logged in with entity id 1 at (1, 2, 3)\r\n";
  const port = "[12:00:03] [Render thread/INFO]: Started serving on 25431\n";
  try {
    await file.writeFile(start + name + port + start + port);
    expect(await owner()).toBeUndefined();
    await file.writeFile(start + "x".repeat(65000) + "\n" + name + port.replace("25431", "25432"));
    expect(await owner()).toBeUndefined();
    await file.writeFile(port + name.replace("Captain[local:E:00abcd]", "Other[/127.0.0.1:1234]") +
      name.replace("Captain", "<Chat> Fake"));
    expect(await owner()).toBe("Captain");
    await file.writeFile("[12:00:04] [Server thread/INFO]: Stopping server\n");
    expect(await owner()).toBeUndefined();
  } finally { await file.close(); await rm(root, { recursive: true, force: true }); }
});

test.skipIf(process.platform !== "linux")("guest continuation maps only the host and restores separate players on every handoff", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "guest-return-"));
  const source = path.join(root, "save");
  const hostId = "5b9e71e3-ea29-4e96-841c-421dda290614";
  const guest = { agentId: offlineUuid(LAN_GUEST_NAME), localHostId: offlineUuid("Captain") };
  const signal = AbortSignal.timeout(15000);
  const player = (key: string, id: string, amount: number, x: number, dimension: string) => compound(key,
    tag(11, "UUID", Buffer.concat([int(4), Buffer.from(id.replaceAll("-", ""), "hex")])),
    number("testInventoryCount", amount), number("x", x), field("Dimension", dimension));
  const tagFor = (id: string, n: number) => gzipSync(player("", id, n, 20 + n, "minecraft:the_nether"));
  const file = (id: string) => `playerdata/${id}.dat`;
  const lease = await createWriterLease(root, signal);
  try {
    for (const dir of ["playerdata", "stats", "advancements"]) await mkdir(path.join(source, dir), { recursive: true });
    await writeFile(path.join(source, "level.dat"), gzipSync(compound("", compound("Data", number("DataVersion", 4189),
      player("Player", hostId, 17, 37, "minecraft:the_nether")))));
    await writeFile(path.join(source, file(hostId)), tagFor(hostId, 1));
    await writeFile(path.join(source, file(hostId) + "_old"), tagFor(hostId, 3));
    await writeFile(path.join(source, file(guest.agentId)), tagFor(guest.agentId, 30));
    for (const dir of ["stats", "advancements"]) {
      await writeFile(path.join(source, dir, hostId + ".json"), "17");
      await writeFile(path.join(source, dir, guest.agentId + ".json"), "30");
    }
    for (let i = 0; i < 2; i++) {
      const stage = path.join(root, "server" + i);
      const world = await openExistingWorld(source, signal);
      try {
        expect((await stageLanWorld(world, stage, guest.agentId, copy, signal, guest.localHostId)).hostId).toBe(hostId);
        const live = await readGzipNbt(path.join(stage, file(guest.localHostId)));
        expect(nbtInt(live.root, "testInventoryCount")).toBe(17 + i);
        expect(live.bytes.includes(Buffer.from(guest.localHostId.replaceAll("-", ""), "hex"))).toBe(true);
        expect(await readFile(path.join(stage, file(guest.agentId)))).toEqual(tagFor(guest.agentId, 30 + i));
        for (const dir of ["stats", "advancements"]) {
          expect(await readFile(path.join(stage, dir, guest.localHostId + ".json"), "utf8")).toBe(String(17 + i));
          await writeFile(path.join(stage, dir, guest.localHostId + ".json"), String(18 + i));
        }
        await writeFile(path.join(stage, file(guest.localHostId)), tagFor(guest.localHostId, 18 + i));
        await writeFile(path.join(stage, file(guest.agentId)), tagFor(guest.agentId, 31 + i));
        await publishLanWorld(world, stage, hostId, copy, signal, lease.fd, guest);
      } finally { await world.close(); }
      const result = await readGzipNbt(path.join(source, "level.dat"));
      const saved = result.root.fields!.get("Data")!.fields!.get("Player")!;
      expect(result.bytes.subarray(saved.start, saved.end)).toEqual(player("Player", hostId, 18 + i, 38 + i, "minecraft:the_nether"));
      expect(await readFile(path.join(source, file(guest.agentId)))).toEqual(tagFor(guest.agentId, 31 + i));
      expect(await readFile(path.join(source, file(hostId) + "_old"))).toEqual(tagFor(hostId, 3));
      for (const dir of ["stats", "advancements", "playerdata"]) {
        expect((await readdir(path.join(source, dir))).some(name => name.startsWith(guest.localHostId))).toBe(false);
      }
    }
    expect((await readdir(root)).filter(name => name.startsWith(".gameharness-backup-"))).toHaveLength(2);
    const conflict = path.join(source, file(guest.localHostId));
    await writeFile(conflict, tagFor(guest.localHostId, 81));
    const world = await openExistingWorld(source, signal);
    try {
      await expect(stageLanWorld(world, path.join(root, "conflict"), guest.agentId, copy, signal, guest.localHostId))
        .rejects.toThrow("different player");
      await expect(stageLanWorld(world, path.join(root, "collision"), guest.agentId, copy, signal, guest.agentId))
        .rejects.toThrow("identity");
      expect(await readFile(conflict)).toEqual(tagFor(guest.localHostId, 81));
    } finally { await world.close(); }
  } finally { await lease.close(); await rm(root, { recursive: true, force: true }); }
});
