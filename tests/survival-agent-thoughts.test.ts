import { expect, test } from "bun:test";
import { appendFile, mkdir, mkdtemp, rename, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { ThoughtLog } from "../src/server/thoughts.ts";

const start = Date.parse("2026-12-01T10:00:00.000Z");
const line = (n: number, text = `Thought ${n}`) => JSON.stringify({ event: "plan_published", at: new Date(start + n).toISOString(), rationale: text }) + "\n";
test("thoughts retain every earlier line beyond 5000 and share concurrent polling", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-thoughts-"));
  try {
    await mkdir(join(root, "strategist"));
    const file = join(root, "strategist/events.jsonl"), log = new ThoughtLog(root, start);
    await writeFile(file, Array.from({ length: 5003 }, (_, n) => line(n)).join(""));
    await Promise.all([log.poll(), log.poll(), log.poll()]);
    expect(log.items[0]).toMatchObject({ n: 0, text: "Thought 0" });
    expect(log.items[5002]).toMatchObject({ n: 5002, text: "Thought 5002", atMs: 5002 });
    expect(log.items).toHaveLength(5003);
    await appendFile(file, line(5003));
    await log.poll();
    expect(log.items.slice(5003)).toEqual([{ n: 5003, atMs: 5003, text: "Thought 5003", source: "rationale" }]);
  } finally { await rm(root, { recursive: true, force: true }); }
});

test("thoughts preserve split UTF-8, recover truncation/replacement and discard oversized lines", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-thought-bytes-"));
  try {
    await mkdir(join(root, "strategist"));
    const file = join(root, "strategist/events.jsonl"), log = new ThoughtLog(root, start);
    const encoded = Buffer.from(line(1, "Found 🪵 near spawn")), split = encoded.indexOf(Buffer.from("🪵")) + 1;
    await writeFile(file, encoded.subarray(0, split));
    await log.poll();
    expect(log.items).toEqual([]);
    await appendFile(file, encoded.subarray(split));
    await log.poll();
    expect(log.items[0]?.text).toBe("Found 🪵 near spawn");
    await writeFile(file, line(2));
    await log.poll();
    expect(log.items[1]).toMatchObject({ n: 1, text: "Thought 2" });
    await writeFile(`${file}.new`, line(2) + line(3));
    await rename(`${file}.new`, file);
    await log.poll();
    expect(log.items.map(item => item.text)).toEqual(["Found 🪵 near spawn", "Thought 2", "Thought 3"]);
    await writeFile(file, line(6, "A rewritten log that is longer than the prior checkpoint".repeat(4)));
    await log.poll();
    expect(log.items.at(-1)).toMatchObject({ n: 3, atMs: 6 });
    await appendFile(file, "x".repeat(300_000));
    await log.poll();
    await appendFile(file, `${line(4)}${line(5)}`);
    await log.poll();
    expect(log.items.at(-1)).toMatchObject({ n: 4, text: "Thought 5" });
    expect(log.items.some(item => item.text === "Thought 4")).toBe(false);
    await writeFile(join(root, "outside.json"), JSON.stringify({ done: false, text: "private" }));
    await symlink(join(root, "outside.json"), join(root, "strategist/thinking.json"));
    await log.poll();
    expect(log.live).toBeNull();
  } finally { await rm(root, { recursive: true, force: true }); }
});
