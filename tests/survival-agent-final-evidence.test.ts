import { expect, test } from "bun:test";
import { mkdir, mkdtemp, rename, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { LifeLedger } from "../src/agent/lives.ts";
import { finalRunEvidence, modelStopChannel } from "../src/agent/run.ts";
import { verifySurvival } from "../src/agent/verify.ts";

test("a terminal claim published between polls survives a network stop only with current-life and vanilla proof", async () => {
  const dir = await mkdtemp(join(tmpdir(), "survival-racing-win-"));
  try {
    const stats = join(dir, "stats"), video = join(dir, "screen.mp4");
    const saved = join(stats, "127d3ae0-4132-4aac-804e-54528afce41b.json");
    await mkdir(stats);
    await writeFile(video, "recording");
    const actor = { tick: 40, wall_ms: 1200, goal: "wooden_pickaxe" as const, alive: true as const, won: true,
      status: "goal reached", life: 1, deaths: 0, respawns: 0, life_phase: "playing" as const,
      health: 20, x: 1, y: 64, z: 2, inventory: { "minecraft:wooden_pickaxe": 1 } };
    const publish = async (value: unknown) => {
      await writeFile(join(dir, ".progress.tmp"), JSON.stringify(value));
      await rename(join(dir, ".progress.tmp"), join(dir, "progress.json"));
    };
    const stop = async (kind: "network" | "quota") => {
      const owner = new AbortController();
      const channel = modelStopChannel(dir, owner.signal, status => owner.abort(status));
      channel.onFailure("connection check failed", kind);
      await channel.result(true);
      return channel;
    };
    const ledger = new LifeLedger(true);
    const previous = { ...actor, tick: 35, won: false, inventory: {} };
    ledger.snapshot(previous, 100);
    await publish(previous);
    const tooEarly = await stop("network");
    await publish(actor);
    const disconnected = await stop("network");
    ledger.snapshot(actor, 500);
    const prior = disconnected.priorVictory(actor.goal, actor, ledger);
    expect(prior?.progress).toEqual(actor);
    expect(tooEarly.priorVictory(actor.goal, actor, ledger)).toBeUndefined();
    expect((await stop("quota")).priorVictory(actor.goal, actor, ledger)).toBeUndefined();
    expect(disconnected.priorVictory("diamond", actor, ledger)).toBeUndefined();
    expect(disconnected.priorVictory(actor.goal, { ...actor, inventory: {} }, ledger)).toBeUndefined();
    const verify = () => verifySurvival(stats, actor.goal, prior!.progress);
    await writeFile(saved, JSON.stringify({ stats: {} }));
    expect(await finalRunEvidence(dir, video, 0, verify)).toMatchObject({
      verification: { verified: false }, rejection: { status: "unverified" },
    });
    await writeFile(saved, JSON.stringify({ stats: { "minecraft:crafted": { "minecraft:wooden_pickaxe": 1 } } }));
    expect(await finalRunEvidence(dir, video, 0, verify)).toMatchObject({ verification: { verified: true }, rejection: null });
    const death = { ...actor, tick: 41, deaths: 1, alive: false, life_phase: "death_screen" };
    const respawn = { ...actor, tick: 42, life: 2, deaths: 1, respawns: 1 };
    ledger.receipt(death, 510);
    ledger.receipt(respawn, 520);
    expect(disconnected.priorVictory(actor.goal, actor, ledger)).toBeUndefined();
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("an accounting timeout preserves the closed-world verdict and recording size but still rejects a win", async () => {
  const dir = await mkdtemp(join(tmpdir(), "survival-final-evidence-"));
  try {
    const stats = join(dir, "stats");
    const video = join(dir, "screen.mp4");
    await mkdir(stats);
    await writeFile(join(stats, "127d3ae0-4132-4aac-804e-54528afce41b.json"),
      JSON.stringify({ stats: { "minecraft:crafted": { "minecraft:wooden_pickaxe": 1 } } }));
    await writeFile(video, "fixture");
    const claim = { alive: true, won: true, goal: "wooden_pickaxe", inventory: { "minecraft:wooden_pickaxe": 1 } };
    const verify = () => verifySurvival(stats, claim.goal, claim);
    const timeout = async () => { throw new Error("du timed out"); };
    expect(await finalRunEvidence(dir, video, 0, verify, timeout)).toMatchObject({
      recordingBytes: 7, measuredBytes: null, storageFailure: "du timed out",
      verification: { verified: true, crafted: 1 }, rejection: { status: "failed" },
    });
    expect(await finalRunEvidence(dir, video, 0, verify)).toMatchObject({
      verification: { verified: true }, rejection: null, storageFailure: null,
    });
    expect(await finalRunEvidence(dir, video, 0, null)).toMatchObject({
      verification: null, rejection: { status: "unverified" },
    });
    expect(await finalRunEvidence(dir, video, 1, verify)).toMatchObject({ rejection: { status: "recorder_exit" } });
    await writeFile(video, "");
    expect(await finalRunEvidence(dir, video, 0, verify)).toMatchObject({ rejection: { status: "recorder_exit" } });
    claim.won = false;
    expect(await finalRunEvidence(dir, video, 0, verify)).toMatchObject({
      verification: { verified: false }, rejection: { status: "unverified" },
    });
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("Mac goal evidence requires final video coverage within one frame of the observed claim", async () => {
  const dir = await mkdtemp(join(tmpdir(), "recording-coverage-"));
  try {
    const video = join(dir, "screen.mp4");
    await writeFile(video, "recording");
    const verify = async () => ({ verified: true, reason: "saved", mined: 0, crafted: 1, pickedUp: 0 });
    const firstFrameNs = 900_000_000_000n;
    const evidence = (offset: bigint, frames: number | null) =>
      finalRunEvidence(dir, video, 0, verify, async () => 10, { firstFrameNs, claimNs: firstFrameNs + offset, frames });
    expect(await evidence(1_348_000_000n, 44)).toMatchObject({ rejection: null, coverage: { coversClaim: true } });
    expect((await evidence(1_033_333_333n, 30)).rejection).toBeNull();
    for (const [offset, frames] of [[1_347_000_000n, 14], [1_033_333_334n, 30], [-1n, 30], [1n, null], [1n, 0]] as const) {
      expect(await evidence(offset, frames)).toMatchObject({
        verification: { verified: true, crafted: 1 }, recordingBytes: 9,
        coverage: { coversClaim: false }, rejection: { status: "recorder_exit" },
      });
    }
  } finally { await rm(dir, { recursive: true, force: true }); }
});
