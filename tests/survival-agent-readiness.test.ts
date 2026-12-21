import { Database } from "bun:sqlite";
import { expect, test } from "bun:test";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { eulaAccepted, laneBusy } from "../src/server/readiness.ts";

test("readiness excludes its own primary run but blocks CLI locks and stranded reservations", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-lane-"));
  const directory = join(root, "local/survival-pilot");
  await mkdir(directory, { recursive: true });
  const primary = new Database(join(directory, "owner.sqlite"), { create: true });
  const secondary = new Database(join(directory, "diagnostic-owner.sqlite"), { create: true });
  const ledger = new Database(join(directory, "admission.sqlite"), { create: true });
  try {
    ledger.run("CREATE TABLE reservations (id INTEGER PRIMARY KEY, survival INTEGER, diagnostic INTEGER)");
    ledger.run("INSERT INTO reservations VALUES (1, 0, 0)");
    expect(laneBusy(root)).toBe(false);
    primary.run("BEGIN IMMEDIATE");
    expect(laneBusy(root)).toBe(true);
    expect(laneBusy(root, true)).toBe(false);
    secondary.run("BEGIN IMMEDIATE");
    expect(laneBusy(root, true)).toBe(true);
    secondary.run("ROLLBACK");
    primary.run("ROLLBACK");
    ledger.run("UPDATE reservations SET survival=4096");
    expect(laneBusy(root)).toBe(true);
    expect(laneBusy(root, true)).toBe(false);
    ledger.run("UPDATE reservations SET survival=0, diagnostic=4096");
    expect(laneBusy(root, true)).toBe(true);
  } finally { ledger.close(); secondary.close(); primary.close(); await rm(root, { recursive: true, force: true }); }
});

test("readiness accepts the same existing EULA consent as the runner", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-consent-"));
  try {
    const directory = join(root, "data"), runtime = join(root, "local/runtime");
    await mkdir(runtime, { recursive: true });
    expect(await eulaAccepted(root, directory)).toBe(false);
    await writeFile(join(runtime, "provisioning-consent.json"), JSON.stringify({ eulaAccepted: true, minecraftVersion: "1.21.4", eulaUrl: "https://www.minecraft.net/en-us/eula" }));
    expect(await eulaAccepted(root, directory)).toBe(true);
    await writeFile(join(runtime, "provisioning-consent.json"), JSON.stringify({ eulaAccepted: true, minecraftVersion: "1.21.3", eulaUrl: "https://www.minecraft.net/en-us/eula" }));
    expect(await eulaAccepted(root, directory)).toBe(false);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("Mac preview requires the multipart JPEG muxer separately from the JPEG encoder", async () => {
  const { macRecorderProblem } = await import("../src/agent/recorder-tools.ts");
  const dir = await mkdtemp(join(tmpdir(), "recorder-tools-"));
  const file = join(dir, "ffmpeg");
  try {
    for (const available of [false, true]) {
      await writeFile(file, `#!/bin/sh
case "$2" in
  -encoders) echo ' V..... libx264 H.264
 V..... mjpeg Motion JPEG' ;;
  -muxers) echo '  E  mjpeg raw MJPEG
  E  ${available ? "mpjpeg" : "other"} MIME multipart JPEG' ;;
esac
`, { mode: 0o700 });
      const result = await macRecorderProblem(file);
      if (available) expect(result).toBeNull();
      else expect(result).toContain("mpjpeg muxer");
    }
  } finally { await rm(dir, { recursive: true }); }
});
