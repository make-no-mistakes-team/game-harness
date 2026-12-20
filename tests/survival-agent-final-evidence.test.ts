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
