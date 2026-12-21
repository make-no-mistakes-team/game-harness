import { expect, test } from "bun:test";
import { recordingArgs } from "../src/diagnostics/dragon-video.ts";

test("the four labeled arena views share one recording in player order", () => {
  const displays = [":100", ":101", ":102", ":103"];
  const names = ["Agent_1", "Agent_2", "Agent_3", "Agent_4"];
  const args = recordingArgs(displays, names, "screen.mp4");
  expect(args.filter((_, i) => args[i - 1] === "-i")).toEqual(displays);
  expect(args.filter(v => v === "960x540")).toHaveLength(4);
  const filter = args[args.indexOf("-filter_complex") + 1]!;
  expect(filter).toContain("[p0][p1][p2][p3]xstack=inputs=4:layout=0_0|w0_0|0_h0|w0_h0");
  for (const [slot, name] of names.entries()) {
    const panel = filter.split(";")[slot]!;
    expect(panel).toStartWith(`[${slot}:v]`);
    expect(panel).toContain(`text='${name}'`);
    expect(panel).toEndWith(`[p${slot}]`);
  }
  expect(args.at(-1)).toBe("screen.mp4");
});

test("a single view retains its original resolution and no composite labels", () => {
  const args = recordingArgs([":100"], ["HarnessAgent"], "screen.mp4");
  expect(args).toContain("1280x720");
  expect(args).not.toContain("-filter_complex");
});

test("reject reused displays, ambiguous labels and invalid layout sizes", () => {
  expect(() => recordingArgs([":1", ":1"], ["A", "B"], "test.mp4")).toThrow();
  expect(() => recordingArgs([":1", ":2"], ["A", "A"], "test.mp4")).toThrow();
  expect(() => recordingArgs([":1", ":2", ":3"], ["A", "B", "C"], "test.mp4")).toThrow();
  expect(() => recordingArgs([":1", ":2"], ["foo:bar", "B"], "test.mp4")).toThrow();
});
