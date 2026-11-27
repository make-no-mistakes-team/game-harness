import { expect, test } from "bun:test";
import { createHash, randomUUID } from "node:crypto";
import { lstat, mkdir, mkdtemp, readFile, realpath, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { admitBedWarsArtifacts, BEDWARS_ARTIFACT_REGISTRATION } from "../src/bedwars/storage.ts";

async function fixture() {
  const root = await mkdtemp(path.join(await realpath(tmpdir()), "bedwars-retention-"));
  const archive = path.join(root, "matches");
  await mkdir(archive, { mode: 0o700 });
  async function match(ageDays: number, options: { pinned?: boolean; drained?: boolean; registered?: boolean } = {}) {
    const matchId = randomUUID(), directory = path.join(archive, `${matchId}-fixture`);
    const endedAt = new Date(Date.now() - ageDays * 86400000).toISOString();
    const startedAt = new Date(Date.parse(endedAt) - 1000).toISOString();
    await mkdir(directory, { mode: 0o700 });
    await writeFile(path.join(directory, "declaration.json"), JSON.stringify({ matchId, startedAt,
      ...(options.registered === false ? {} : { artifactRetention: BEDWARS_ARTIFACT_REGISTRATION }) }));
    await writeFile(path.join(directory, "outcome.json"), JSON.stringify({ matchId, endedAt, drained: options.drained ?? true,
      slots: [{ id: "red", usage: { requests: 3 } }] }));
    await mkdir(path.join(directory, "red"));
    await writeFile(path.join(directory, "red", "screen.mp4"), Buffer.alloc(8192));
    if (options.pinned) await writeFile(path.join(directory, "pin.json"), '{"reason":"manual review"}');
    return { matchId, directory };
  }
  return { root, archive, match, close: () => rm(root, { recursive: true, force: true }) };
}

test("admission expires only the oldest excess payload and retains durable accounting", async () => {
  const f = await fixture();
  try {
    const oldest = await f.match(2);
    for (let i = 0; i < 9; i++) await f.match(1);
    const outcome = await readFile(path.join(oldest.directory, "outcome.json"), "utf8");
    const declaration = await readFile(path.join(oldest.directory, "declaration.json"), "utf8");
    await writeFile(path.join(oldest.directory, "operator-note.txt"), "keep");
    const result = await admitBedWarsArtifacts(f.archive, 1024);
    expect(result.expired).toEqual([oldest.matchId]);
    expect(await readFile(path.join(oldest.directory, "outcome.json"), "utf8")).toBe(outcome);
    expect(await readFile(path.join(oldest.directory, "declaration.json"), "utf8")).toBe(declaration);
    expect(await readFile(path.join(oldest.directory, "operator-note.txt"), "utf8")).toBe("keep");
    expect(JSON.parse(await readFile(path.join(oldest.directory, "expired.json"), "utf8")))
      .toMatchObject({ status: "expired", reason: "count", matchId: oldest.matchId });
    await expect(lstat(path.join(oldest.directory, "red"))).rejects.toMatchObject({ code: "ENOENT" });
  } finally { await f.close(); }
});

test("old pinned, undrained and unregistered matches remain protected", async () => {
  const f = await fixture();
  try {
    const eligible = await f.match(15);
    const protectedRuns = [await f.match(16, { pinned: true }), await f.match(16, { drained: false }),
      await f.match(16, { registered: false })];
    expect((await admitBedWarsArtifacts(f.archive, 1024)).expired).toEqual([eligible.matchId]);
    for (const entry of protectedRuns) {
      expect((await lstat(path.join(entry.directory, "red", "screen.mp4"))).size).toBe(8192);
      await expect(lstat(path.join(entry.directory, "expired.json"))).rejects.toMatchObject({ code: "ENOENT" });
    }
  } finally { await f.close(); }
});

test("unfinished expiry resumes only with unchanged declaration and outcome", async () => {
  const f = await fixture();
  try {
    const entry = await f.match(1);
    const hashFile = async (name: string) => createHash("sha256").update(await readFile(path.join(entry.directory, name))).digest("hex");
    await writeFile(path.join(entry.directory, "expired.json"), JSON.stringify({ schemaVersion: 1,
      matchId: entry.matchId, status: "deleting", requestedAt: new Date().toISOString(), expiredAt: null, reason: "bytes",
      declarationSha256: await hashFile("declaration.json"), outcomeSha256: await hashFile("outcome.json"),
      payloads: ["server", "red", "blue", "green", "yellow", "match-events.jsonl"] }));
    expect((await admitBedWarsArtifacts(f.archive, 1024)).expired).toEqual([entry.matchId]);
    expect(JSON.parse(await readFile(path.join(entry.directory, "expired.json"), "utf8")))
      .toMatchObject({ status: "expired", reason: "bytes" });
  } finally { await f.close(); }
});

test("symlink payloads refuse deletion and cannot traverse into outside worlds", async () => {
  const f = await fixture();
  try {
    const entry = await f.match(15);
    const outside = path.join(f.root, "personal-world");
    await mkdir(outside);
    await writeFile(path.join(outside, "save.dat"), "precious");
    await symlink(outside, path.join(entry.directory, "server"));
    await expect(admitBedWarsArtifacts(f.archive, 1024)).rejects.toThrow("ownership is uncertain");
    expect(await readFile(path.join(outside, "save.dat"), "utf8")).toBe("precious");
    expect((await lstat(path.join(entry.directory, "red", "screen.mp4"))).size).toBe(8192);
  } finally { await f.close(); }
});

test("expired slots unlink their managed asset-object references while preserving installed assets", async () => {
  const f = await fixture();
  try {
    const entry = await f.match(15);
    const shared = path.join(f.root, "installed-minecraft", "assets", "objects");
    await mkdir(shared, { recursive: true });
    await writeFile(path.join(shared, "asset.bin"), "installed content");
    for (const slot of ["red", "blue", "green", "yellow"]) {
      const assets = path.join(entry.directory, slot, "native-client", "assets");
      await mkdir(assets, { recursive: true });
      await symlink(shared, path.join(assets, "objects"), "dir");
    }
    expect((await admitBedWarsArtifacts(f.archive, 1024)).expired).toEqual([entry.matchId]);
    expect(await readFile(path.join(shared, "asset.bin"), "utf8")).toBe("installed content");
    for (const slot of ["red", "blue", "green", "yellow"])
      await expect(lstat(path.join(entry.directory, slot))).rejects.toMatchObject({ code: "ENOENT" });
  } finally { await f.close(); }
});

test("a dangling managed asset-object link can expire without resolving its target", async () => {
  const f = await fixture();
  try {
    const entry = await f.match(15);
    const assets = path.join(entry.directory, "red", "native-client", "assets");
    await mkdir(assets, { recursive: true });
    await symlink(path.join(f.root, "removed-installation"), path.join(assets, "objects"), "dir");
    expect((await admitBedWarsArtifacts(f.archive, 1024)).expired).toEqual([entry.matchId]);
  } finally { await f.close(); }
});

test("an unexpected symlink inside a slot prevents all payload deletion", async () => {
  const f = await fixture();
  try {
    const entry = await f.match(15);
    const assets = path.join(entry.directory, "red", "native-client", "assets");
    const outside = path.join(f.root, "personal-world");
    await mkdir(assets, { recursive: true });
    await mkdir(outside);
    await writeFile(path.join(outside, "save.dat"), "precious");
    await symlink(outside, path.join(assets, "indexes"), "dir");
    await expect(admitBedWarsArtifacts(f.archive, 1024)).rejects.toThrow("ownership is uncertain");
    expect(await readFile(path.join(outside, "save.dat"), "utf8")).toBe("precious");
    expect((await lstat(path.join(entry.directory, "red", "screen.mp4"))).size).toBe(8192);
    await expect(lstat(path.join(entry.directory, "expired.json"))).rejects.toMatchObject({ code: "ENOENT" });
  } finally { await f.close(); }
});

test("ten undrained runs refuse admission without inventing cleanup authority", async () => {
  const f = await fixture();
  try {
    for (let i = 0; i < 10; i++) await f.match(15, { drained: false });
    await expect(admitBedWarsArtifacts(f.archive, 1024)).rejects.toThrow("Protected BedWars evidence");
  } finally { await f.close(); }
});
