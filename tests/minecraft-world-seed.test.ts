import { expect, test } from "bun:test";
import { regeneration, seededDiagnostic, serverProperties } from "../src/agent/run.ts";
test("ordinary v2 worlds are fresh random Normal Survival worlds with no operator seed or diagnostic provisioning", () => {
  const properties = serverProperties(25565);
  expect(properties).toContain("server-ip=127.0.0.1\nserver-port=25565\n");
  expect(properties).toContain("gamemode=survival\ndifficulty=normal\n");
  expect(properties).toContain("view-distance=12\nsimulation-distance=6\n");
  expect(properties).not.toContain("level-seed=");
  expect(properties).not.toContain("level-type=minecraft\\:flat");
  expect(properties).toContain("max-players=1\n");
  expect(properties).toContain("enable-rcon=false\n");
});

test("regeneration uses the exact signed long only for the server and labels evidence separately", () => {
  const sourceRun = "2026-12-01T10-00-00.000Z-stone_pickaxe-Ab1Cd2";
  for (const seed of [0n, -(1n << 63n), (1n << 63n) - 1n]) {
    const retry = regeneration("stone_pickaxe", { sourceRun, seed });
    expect(retry.properties).toBe(`level-seed=${seed}\n`);
    expect(retry.world).toEqual({ type: "vanilla-regeneration", sourceRun, seed: "reused",
      fresh: true, mode: "survival", difficulty: "normal" });
    expect(serverProperties(25565)).not.toContain("level-seed=");
  }
  expect(() => regeneration("stone_pickaxe", { sourceRun, seed: 1n << 63n })).toThrow();
  expect(() => regeneration("stone_pickaxe", { sourceRun: "../" + sourceRun, seed: 1n })).toThrow();
  expect(() => regeneration("iron_pickaxe", { sourceRun, seed: 1n })).toThrow();
});

test("seeded diagnostic validates signed 64-bit seeds and labels world separately", () => {
  const diag = seededDiagnostic(-6836074408991795292n, [-235, 97, 202]);
  expect(diag.properties).toBe("level-seed=-6836074408991795292\n");
  expect(diag.world).toEqual({
    type: "vanilla-seeded", seed: "seeded", spawn: [-235, 97, 202], fresh: true, mode: "survival", difficulty: "normal",
  });
  expect(() => seededDiagnostic(1n << 63n)).toThrow();
});
