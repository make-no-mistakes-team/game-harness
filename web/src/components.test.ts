import { expect, test } from "bun:test";
import { activityLabel, duration, firstGameplayTime, modelLabel, presentationCaption, resultLabel, savingLabel } from "./components.ts";

test("presentation retires an old thought without dropping live text or its matching plan", () => {
  const thought = { atMs: 40_000, text: "Looking for trees" };
  expect(presentationCaption(null, thought, 44_000, 40_620)).toBe(thought.text);
  expect(presentationCaption(null, thought, 44_000, 43_000)).toBeNull();
  expect(presentationCaption(null, thought, 151_000, 40_620)).toBeNull();
  expect(presentationCaption("Looking for ore", thought, 151_000, 102_000)).toBe("Looking for ore");
  expect(presentationCaption(null, undefined, 0, 0)).toBeNull();
});

test("the header separates useful waits, route waits and save verification", () => {
  expect(activityLabel("waiting for furnace (18s)")).toBe("Furnace · 18s remaining");
  expect(activityLabel("waiting for furnace (0s)")).toBe("Checking the furnace");
  expect(activityLabel("awaiting route at last safe footing")).toBe("Waiting for a route");
  expect(activityLabel("chopping wood")).toBe("Chopping wood");
  expect(savingLabel({ phase: "stopping", status: "Saving the world and verifying the goal." })).toBe("Verifying");
  expect(savingLabel({ phase: "stopping", status: "Stopping the agent and saving the world." })).toBe("Saving");
  expect(savingLabel({ phase: "playing", status: "chopping wood" })).toBeNull();
});

test("synchronized recordings open at the first playable timeline point", () => {
  expect(firstGameplayTime(29400, 9600, 670000)).toBeCloseTo(19.8);
  expect(firstGameplayTime(29400, null, 670000)).toBe(0);
  expect(firstGameplayTime(undefined, 9600, 670000)).toBe(0);
  expect(firstGameplayTime(700, 2000, 5000)).toBe(0);
  expect(firstGameplayTime(9000, 2000, 5000)).toBe(0);
});

test("run labels report the recorded effort without inventing a setting for older runs", () => {
  const catalog = [{ provider: "provider", id: "model", name: "Display name" }];
  expect(modelLabel({ model: "provider/model", reasoning: "high" }, catalog)).toBe("Display name · High reasoning");
  expect(modelLabel({ model: "other/model" }, catalog)).toBe("other/model");
  expect(modelLabel({ model: "provider/model", reasoning: "xhigh" })).toBe("provider/model · Extra high reasoning");
  expect(modelLabel({ model: "provider/model" })).toBe("provider/model");
});

test("run results use viewer-facing labels without turning unverified success into proof", () => {
  expect(resultLabel("won", true)).toBe("Goal verified");
  expect(resultLabel("won", false)).toBe("Not verified");
  expect(resultLabel("unverified")).toBe("Not verified");
  expect(resultLabel("interrupted")).toBe("Stopped");
  expect(resultLabel("died")).toBe("Died");
  expect(resultLabel("client_exit")).toBe("Game crashed");
  expect(resultLabel("wall_limit")).toBe("Time limit");
  expect(resultLabel("server_exit")).toBe("Failed");
  expect(resultLabel("future_status")).toBe("Unknown");
  expect(resultLabel(null)).toBe("Unknown");
});

test("history and replay durations retain meaningful short-run seconds", () => {
  expect(duration(null)).toBe("Unknown");
  expect(duration(0)).toBe("0s");
  expect(duration(55_000)).toBe("55s");
  expect(duration(60_000)).toBe("1m 0s");
  expect(duration(98_000)).toBe("1m 38s");
  expect(duration((6 * 60 + 52) * 60_000)).toBe("6h 52m");
});
