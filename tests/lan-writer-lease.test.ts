import { expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { mkdtemp, mkdir, rename, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createWriterLease, openDrainedWriters } from "../src/agent/writer-lease.ts";

test.skipIf(process.platform !== "darwin")("LAN storage stays reserved until the last inherited descriptor closes", async () => {
  const root = await mkdtemp(join(tmpdir(), "lan-lease-"));
  const dir = join(root, "first");
  const signal = AbortSignal.timeout(6000);
  await mkdir(dir, { mode: 0o700 });
  const owner = await createWriterLease(dir, signal);
  const writer = spawn("/bin/sh", ["-c", "test -f /dev/fd/3 && echo ready && read done"], {
    stdio: ["pipe", "pipe", "ignore", owner.fd], signal,
  });
  const stopped = new Promise(resolve => writer.once("close", resolve));
  try {
    await new Promise<void>((resolve, reject) => {
      writer.once("error", reject);
      writer.once("exit", () => reject(new Error("Missing inherited writer descriptor")));
      writer.stdout!.once("data", () => resolve());
    });
    await owner.close();
    expect(await openDrainedWriters(root, owner.receipt, signal)).toBeNull();
    writer.stdin!.end("done\n");
    await stopped;
    const reclaimed = await openDrainedWriters(root, owner.receipt, signal);
    expect(reclaimed).not.toBeNull();
    await reclaimed?.close();
    await rename(join(dir, "writers.lock"), join(dir, "old"));
    await writeFile(join(dir, "writers.lock"), "", { mode: 0o600 });
    expect(await openDrainedWriters(root, owner.receipt, signal)).toBeNull();
  } finally {
    writer.stdin?.end();
    await stopped;
    await owner.close();
    await rm(root, { recursive: true, force: true });
  }
});
