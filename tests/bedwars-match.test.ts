import { expect, test } from "bun:test";
import { mkdtemp, readdir, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import type { AuthManager } from "../src/auth/manager.ts";
import { slotIds } from "../src/bedwars/protocol.ts";

test.skipIf(process.platform !== "linux")("a match with missing Minecraft profiles drains without opening a model session", async () => {
  const [{ BedWarsMatch }, { waitFor }] = await Promise.all([
    import("../src/bedwars/match.ts"), import("../src/bedwars/processes.ts"),
  ]);
  const fixture = await mkdtemp(path.join(await realpath(tmpdir()), "bedwars-admission-"));
  const auth = {
    snapshot: () => ({ status: "ready", models: [
      { provider: "openai-codex", id: "fixture", input_modalities: ["image"] },
    ] }),
    createInferenceSession() { throw new Error("The profile preflight must precede model calls."); },
  } as unknown as AuthManager;
  const match = new BedWarsMatch({
    projectRoot: path.resolve(import.meta.dir, ".."), dataDir: fixture,
    sourceMinecraft: path.join(fixture, "missing-launcher-data"),
    profiles: ["FixtureRed", "FixtureBlue", "FixtureGreen", "FixtureYellow"],
    durationSeconds: 30, maxRequests: 1, auth,
  });
  const selections = slotIds.map(slotId => ({ slotId, modelId: "openai-codex/fixture" }));
  try {
    await writeFile(path.join(fixture, "provisioning-consent.json"), JSON.stringify({
      eulaAccepted: true, minecraftVersion: "1.21.4", eulaUrl: "https://www.minecraft.net/en-us/eula",
    }));
    await match.start(selections);
    await expect(match.start(selections)).rejects.toThrow("Close the active match");
    const result = await waitFor(() => {
      const state = match.snapshot();
      if (state.configurable) return state;
    }, AbortSignal.timeout(5000));
    expect(result.phase).toBe("failed");
    expect(result.status).toContain("four distinct, authenticated official Launcher profiles");
    expect(result.totalRequests).toBe(0);
    const data = path.join(fixture, "bedwars");
    expect(await readdir(data)).not.toContain("active.lock");
    const records = path.join(data, "matches");
    const directories = await readdir(records);
    expect(directories).toHaveLength(1);
    const outcome = await Bun.file(path.join(records, directories[0]!, "outcome.json")).json();
    expect(outcome.drained).toBe(true);
    expect(outcome.slots.map((slot: { usage: { requests: number } }) => slot.usage.requests)).toEqual([0, 0, 0, 0]);
  } finally {
    await match.stop();
    await rm(fixture, { recursive: true, force: true });
  }
}, 10_000);
