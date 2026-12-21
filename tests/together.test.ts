import { expect, test } from "bun:test";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { awaitSelectedWorld, TogetherFault } from "../src/server/together.ts";

test("the visible host owns one listing and leaving the selected world ends the invitation", async () => {
  const dir = await mkdtemp(join(tmpdir(), "together-"));
  const file = join(dir, "world");
  let exited = false;
  const wait = () => awaitSelectedWorld(dir, () => exited, AbortSignal.timeout(2000));
  try {
    const pending = wait();
    await Bun.sleep(20);
    await writeFile(file, "52321");
    const selected = await pending;
    expect(selected.port).toBe(52321);
    expect(await selected.watch()).toBeFalse();
    await writeFile(file, "54201");
    expect(await selected.watch()).toBeTrue();
    await writeFile(file, "left");
    expect(await selected.watch()).toBeTrue();
    await expect(wait()).rejects.toThrow("left the world");
    for (const invalid of ["unavailable", "failed", "0", "99999", "2e3", "1234\n", "localhost:25565"]) {
      await writeFile(file, invalid);
      await expect(wait()).rejects.toBeInstanceOf(TogetherFault);
    }
    await writeFile(file, "52321");
    exited = true;
    expect(await selected.watch()).toBeTrue();
    await expect(wait()).rejects.toThrow("closed");
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("cancel while choosing a save without starting an agent", async () => {
  const dir = await mkdtemp(join(tmpdir(), "together-"));
  try {
    const controller = new AbortController();
    const waiting = awaitSelectedWorld(dir, () => false, controller.signal);
    controller.abort();
    await expect(waiting).rejects.toThrow();
  } finally { await rm(dir, { recursive: true, force: true }); }
});
