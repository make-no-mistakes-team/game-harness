import { expect, test } from "bun:test";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { finalRunEvidence } from "../src/agent/run.ts";
import { verifySurvival } from "../src/agent/verify.ts";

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
