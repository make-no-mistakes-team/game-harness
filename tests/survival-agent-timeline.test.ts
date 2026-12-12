import { expect, test } from "bun:test";
import { mkdir, mkdtemp, open, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { SurvivalAgent } from "../src/server/survival-agent.ts";
import { AgentVideo } from "../src/server/video.ts";

for (const failure of ["open", "write"] as const) {
  test(`a timeline ${failure} failure disables telemetry without stopping the run or retrying`, async () => {
    const root = await mkdtemp(join(tmpdir(), "gameharness-timeline-"));
    const agent = new SurvivalAgent(root, join(root, "data"));
    const run = "2026-12-01T10-00-00.000Z-wooden_pickaxe-Ab1Cd2";
    const directory = join(root, "local/survival-agent/runs", run);
    const file = join(directory, "gui-timeline.jsonl");
    const startedAt = "2026-12-01T10:00:00.000Z";
    const attempt: Parameters<SurvivalAgent["recordTimeline"]>[0] = {
      goal: "wooden_pickaxe", strategy: "deterministic", began: performance.now(),
      stop: new AbortController(), worldStop: new AbortController(), done: Promise.resolve(), display: null,
      video: new AgentVideo(), thoughts: null,
      view: { ...agent.snapshot(), run, goal: "wooden_pickaxe", strategy: "deterministic",
        phase: "playing", status: "gathering wood", health: 20, inventory: { "minecraft:oak_log": 1 } },
      timeline: null, timelineStart: null, timelineLast: null, timelineFailed: false,
    };
    try {
      await mkdir(directory, { recursive: true, mode: 0o700 });
      await writeFile(join(directory, "declaration.json"), JSON.stringify({ startedAt }));
      await writeFile(file, "previous timeline data\n");
      if (failure === "write") {
        // A real read-only descriptor makes write() reject. The open case
        // instead reaches O_EXCL with an already existing timeline file.
        attempt.timeline = await open(file, "r");
        attempt.timelineStart = Date.parse(startedAt);
      }
      agent["active"] = attempt;
      await agent["recordTimeline"](attempt);
      expect(attempt.timelineFailed).toBe(true);
      expect(attempt.stop.signal.aborted).toBe(false);
      expect(agent.snapshot()).toMatchObject({ phase: "playing", status: "gathering wood" });

      // Even if writing becomes possible, a failed observer stays disabled.
      await attempt.timeline?.close();
      attempt.timeline = await open(file, "a");
      attempt.timelineStart = Date.parse(startedAt);
      for (const count of [2, 3]) {
        attempt.view.inventory = { "minecraft:oak_log": count };
        await agent["recordTimeline"](attempt);
      }
      expect(await readFile(file, "utf8")).toBe("previous timeline data\n");
      expect(attempt.stop.signal.aborted).toBe(false);
      expect(agent.snapshot().phase).toBe("playing");

      expect(agent.stop().phase).toBe("stopping");
      expect(attempt.stop.signal.aborted).toBe(true);
    } finally {
      await attempt.timeline?.close();
      await agent.close();
      await rm(root, { recursive: true, force: true });
    }
  });
}

test("an inherited-item refusal releases only the matching goal request and permits retry", async () => {
  const root = await mkdtemp(join(tmpdir(), "goal-refusal-"));
  const agent = new SurvivalAgent(root, root);
  const run = "2026-12-01T10-00-00.000Z-diamond-Ab1Cd2";
  const directory = join(root, "local/survival-agent/runs", run);
  const attempt: Parameters<SurvivalAgent["updateProgress"]>[0] = {
    goal: "diamond", strategy: "deterministic", began: performance.now(),
    stop: new AbortController(), worldStop: new AbortController(), done: Promise.resolve(),
    display: { display: ":12", authority: "", ffmpeg: "", live: () => true }, video: new AgentVideo(),
    thoughts: null, timeline: null, timelineStart: null, timelineLast: null, timelineFailed: false,
    view: { ...agent.snapshot(), run, goal: "diamond", phase: "playing", goalRevision: 0 },
  };
  try {
    await mkdir(directory, { recursive: true, mode: 0o700 });
    agent["active"] = attempt;
    const change = () => agent.changeGoal({ run, goal: "stone_pickaxe", revision: 0 });
    await change();
    const request = JSON.parse(await readFile(join(directory, "goal-request.json"), "utf8"));
    expect(request.commandId).toBeString();
    await writeFile(join(directory, "goal-rejected.json"), JSON.stringify({ ...request, reason: "already_carried" }));
    await agent["updateProgress"](attempt, run);
    expect(agent.snapshot()).toMatchObject({ goal: "diamond", goalRevision: 0, phase: "playing" });
    expect(agent.snapshot().pendingGoal).toBeUndefined();
    expect(agent.snapshot().goalNotice).toContain("already had");
    await change();
    await agent["updateProgress"](attempt, run);
    expect(agent.snapshot().pendingGoal).toBe("stone_pickaxe");
    expect(agent.snapshot().goalNotice).toBeUndefined();
    await writeFile(join(directory, "active-goal.json"), JSON.stringify({ run, revision: 1, goal: "stone_pickaxe" }));
    await writeFile(join(directory, "progress.json"), JSON.stringify({ goalRevision: 1, goal: "stone_pickaxe", tick: 20 }));
    await agent["updateProgress"](attempt, run);
    expect(agent.snapshot()).toMatchObject({ goal: "stone_pickaxe", goalRevision: 1 });
    expect(agent.snapshot().pendingGoal).toBeUndefined();
  } finally {
    await agent.close();
    await rm(root, { recursive: true, force: true });
  }
});
