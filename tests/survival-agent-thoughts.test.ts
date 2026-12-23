import { expect, test } from "bun:test";
import { appendFile, mkdir, mkdtemp, rename, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { ThoughtLog } from "../src/server/thoughts.ts";
import { SurvivalAgent } from "../src/server/survival-agent.ts";
import { AgentVideo } from "../src/server/video.ts";
import { displayThought } from "../src/strategist/thought-text.ts";

const start = Date.parse("2026-12-01T10:00:00.000Z");
test("streaming and replay captions show plain headings without interpreting model text", async () => {
  const root = await mkdtemp(join(tmpdir(), "gameharness-caption-"));
  try {
    const dir = join(root, "strategist");
    await mkdir(dir);
    await writeFile(join(dir, "events.jsonl"), line(1, "**Checking the quarry**") +
      line(2, "Use 2 * 3 and **check** ore.") + line(3, "**/home/example/key**"));
    await writeFile(join(dir, "thinking.json"), JSON.stringify({ done: false, text: "**Digging a stair" }));
    const log = new ThoughtLog(root, start);
    await log.poll();
    expect(log.live).toBe("Digging a stair");
    expect(log.items.map(i => i.text)).toEqual(["Checking the quarry", "Use 2 * 3 and check ore.", "[redacted]"]);
  } finally { await rm(root, { recursive: true, force: true }); }
});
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

test("private material is withheld from summaries and historical rationales", () => {
  for (const text of ["Authorization: Bearer abc", "device code: xyz", "Open /home/example/key", "sk-example", "ts_live_example"])
    expect(displayThought(text)).toBe("[redacted]");
  expect(displayThought("Mine 3/5 ore near 10, 25, -40.")).toBe("Mine 3/5 ore near 10, 25, -40.");
});

test("a new run never advances its feed cursor using the preceding run's thoughts", () => {
  const agent = new SurvivalAgent("/unused", "/unused");
  const log = new ThoughtLog("/unused", start);
  log.items.push({ n: 0, atMs: 1, text: "Previous run", source: "rationale" });
  agent["lastThoughts"] = log;
  agent["last"] = { ...agent.snapshot(), run: "previous", phase: "ended" };
  expect(agent.thoughts("previous", 0).items).toEqual(log.items);
  agent["active"] = {
    goal: "diamond", strategy: "model", began: performance.now(), stop: new AbortController(),
    done: Promise.resolve(), display: null, video: new AgentVideo(), thoughts: null,
    view: { ...agent.snapshot(), run: "next", phase: "starting" },
    timeline: null, timelineStart: null, timelineLast: null, timelineFailed: false,
  };
  expect(agent.thoughts("next", 0)).toEqual({ items: [], live: null });
  agent["active"].thoughts = new ThoughtLog("/unused", start);
  agent["active"].thoughts.live = "New run";
  expect(agent.thoughts("previous", 0)).toEqual({ items: [], live: null });
  expect(agent.thoughts("next", 0)).toEqual({ items: [], live: "New run" });
});
