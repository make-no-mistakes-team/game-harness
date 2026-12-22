import { expect, test } from "bun:test";
import { duration, modelLabel, resultLabel } from "./components.ts";

test("run labels report the recorded effort without inventing a setting for older runs", () => {
  expect(modelLabel({ model: "provider/model", reasoning: "xhigh" })).toBe("provider/model · Extra high reasoning");
  expect(modelLabel({ model: "provider/model" })).toBe("provider/model");
  expect(modelLabel({ model: "provider/model", wikiEnabled: false })).toBe("provider/model");
  expect(modelLabel({ model: "provider/model", wikiEnabled: true })).toBe("provider/model · Wiki enabled");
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
