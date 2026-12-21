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
  for (const change of [{ goal: "diamond" }, { revealOresDiagnostic: true }, { port: 0 }, { dragonArena: -1 }, { dragonArena: 4 }]) {
    let setup = false;
    await expect(client.launchAgent({ ...configuration, dragonArena: 0, ...change,
      onSetup: () => { setup = true; },
    }, new AbortController().signal)).rejects.toThrow();
    expect(setup).toBe(false);
  }
});

test("each arena slot reaches dependency setup without official account lookup", async () => {
  const client = new MinecraftClient(process.cwd(), { sourceMinecraft: "/synthetic/never-read" });
  for (const dragonArena of [0, 1, 2, 3]) {
    const reached = new Error("reached local dependency setup");
    await expect(client.launchAgent({ ...configuration, dragonArena,
      onSetup: phase => { expect(phase).toBe("client_dependencies"); throw reached; },
    }, new AbortController().signal)).rejects.toBe(reached);
  }
});
