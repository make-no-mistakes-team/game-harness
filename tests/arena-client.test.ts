import { expect, test } from "bun:test";
import { MinecraftClient } from "../src/minecraft/client.ts";
import { arenaPlayerName, ARENA_PLAYER, offlineUuid } from "../src/minecraft/arena-profile.ts";

const configuration = {
  runtimeCache: "/synthetic", port: 25565, goal: "ender_dragon", evidenceDir: "/synthetic",
  display: ":99", authority: "/synthetic", stillOwned: () => true,
};

test("arena slots have distinct stable vanilla offline identities", () => {
  const names = [0, 1, 2, 3].map(arenaPlayerName);
  expect(names).toEqual(["Agent_1", "Agent_2", "Agent_3", "Agent_4"]);
  expect(new Set(names.map(offlineUuid)).size).toBe(4);
  expect(names.map(offlineUuid)).not.toContain(offlineUuid(ARENA_PLAYER));
  for (const slot of [-1, 4, .5, NaN, Infinity]) expect(() => arenaPlayerName(slot)).toThrow("arena slot");
});

test("arena launch rejects unintended goals and account modes before setup", async () => {
  const client = new MinecraftClient(process.cwd(), { sourceMinecraft: "/synthetic/never-read" });
  for (const change of [{ goal: "diamond" }, { revealOresDiagnostic: true }, { port: 0 }, { arena: -1 }, { arena: 4 }]) {
    let setup = false;
    await expect(client.launchDragonAgent({ ...configuration, ...change,
      onSetup: () => { setup = true; },
    }, "arena" in change ? change.arena! : 0, new AbortController().signal)).rejects.toThrow();
    expect(setup).toBe(false);
  }
});

test("each arena slot reaches dependency setup without official account lookup", async () => {
  const client = new MinecraftClient(process.cwd(), { sourceMinecraft: "/synthetic/never-read" });
  for (const arena of ["solo", 0, 1, 2, 3] as const) {
    const reached = new Error("reached local dependency setup");
    await expect(client.launchDragonAgent({ ...configuration,
      onSetup: phase => { expect(phase).toBe("client_dependencies"); throw reached; },
    }, arena, new AbortController().signal)).rejects.toBe(reached);
  }
});

test("ordinary launch still enters official session verification", async () => {
  const client = new MinecraftClient(process.cwd(), { sourceMinecraft: "/synthetic/never-read" });
  const reached = new Error("official verification entry");
  await expect(client.launchAgent({ ...configuration, goal: "diamond", onSetup: phase => {
    expect(phase).toBe("client_session_check"); throw reached;
  } }, new AbortController().signal)).rejects.toBe(reached);
});

// A real stored ZIP entry exercises the shipped-manifest reader and staging path.
function actorJar(manifest: unknown, arena?: unknown): Buffer {
  const sources: [string, unknown][] = [["fabric.mod.json", manifest]];
  if (arena !== undefined) sources.push(["gameharness-dragon.json", arena]);
  const entries: Buffer[] = [], headers: Buffer[] = [];
  let offset = 0;
  for (const [file, value] of sources) {
    const name = Buffer.from(file), payload = Buffer.from(JSON.stringify(value));
    const crc = Bun.hash.crc32(payload) >>> 0;
    const local = Buffer.alloc(30), central = Buffer.alloc(46);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(payload.length, 18);
    local.writeUInt32LE(payload.length, 22);
    local.writeUInt16LE(name.length, 26);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt32LE(crc, 16);
    central.writeUInt32LE(payload.length, 20);
    central.writeUInt32LE(payload.length, 24);
    central.writeUInt16LE(name.length, 28);
    central.writeUInt32LE(offset, 42);
    entries.push(local, name, payload);
    headers.push(central, name);
    offset += local.length + name.length + payload.length;
  }
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(sources.length, 8);
  end.writeUInt16LE(sources.length, 10);
  end.writeUInt32LE(Buffer.concat(headers).length, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...entries, ...headers, end]);
}

test("End trials reject a compatible ordinary actor that lacks the arena contract", async () => {
  const { mkdtemp, writeFile, rm } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const { requireDragonArenaActor, DRAGON_ACTOR_REBUILD } = await import("../src/minecraft/arena-artifact.ts");
  const { requireModelActorWire } = await import("../src/minecraft/mod-artifact.ts");
  const { default: manifest } = await import("../mod/src/main/resources/fabric.mod.json");
  const root = await mkdtemp(join(tmpdir(), "arena-contract-"));
  try {
    const source = join(root, "actor.jar");
    const ordinary = { ...manifest, custom: { "gameharness:model_work_wire": manifest.custom["gameharness:model_work_wire"] } };
    await writeFile(source, actorJar(ordinary));
    const launcher = new MinecraftClient(root, { dataDir: join(root, "old-client") });
    const oldHash = await launcher.stageAgentArtifact(source, true);
    const installed = join(launcher.directory, "mods/survival-agent.jar");
    expect(await requireModelActorWire(installed)).toBe(oldHash);
    await expect(requireDragonArenaActor(installed, oldHash)).rejects.toThrow(DRAGON_ACTOR_REBUILD);

    const { default: arena } = await import("../mod/src/main/resources/gameharness-dragon.json");
    for (const version of [0, "1", arena.version + 1]) {
      await writeFile(source, actorJar(ordinary, { version }));
      const hash = await requireModelActorWire(source);
      await expect(requireDragonArenaActor(source, hash)).rejects.toThrow(DRAGON_ACTOR_REBUILD);
    }

    await writeFile(source, actorJar(manifest, arena));
    const current = new MinecraftClient(root, { dataDir: join(root, "arena-client") });
    const hash = await current.stageAgentArtifact(source, true);
    const copied = join(current.directory, "mods/survival-agent.jar");
    expect(await requireDragonArenaActor(copied, hash)).toBe(hash);
    await expect(requireDragonArenaActor(copied, oldHash)).rejects.toThrow(DRAGON_ACTOR_REBUILD);
    expect(await requireModelActorWire(copied)).toBe(hash);

    await writeFile(source, Buffer.from("truncated jar"));
    await expect(requireDragonArenaActor(source, hash)).rejects.toThrow(DRAGON_ACTOR_REBUILD);
  } finally { await rm(root, { recursive: true, force: true }); }
});
