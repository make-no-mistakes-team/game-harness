import { expect, test } from "bun:test";
import { join } from "node:path";
const runner = join(import.meta.dir, "../src/agent/run.ts");
const runName = "2026-11-23T14-05-01.000Z-diamond-Ab1Cd2";
const model = ["--strategy", "model", "--model", "fixture/model"];
async function invoke(...args: string[]) {
  const child = Bun.spawn([process.execPath, "--no-env-file", runner, ...args], {
    stdout: "pipe", stderr: "pipe", env: { ...process.env, DISPLAY: "", ...(process.platform === "darwin" ? { PATH: "/nonexistent" } : {}), SURVIVAL_AGENT_ORPHAN_SCOPE: "" },
  });
  const [code, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
  return { code, stdout, stderr };
}
test("legacy ordinary commands give migration instructions before launch or account access", async () => {
  for (const args of [["diamond"], ["--strategy", "deterministic", "nether_portal"], ["--parallel-world", "diamond"],
    ["diamond", "--continue-from", runName], ["diamond", "--recover-crash-autosave", runName],
    ["diamond", "--recover-orphan-autosave", runName], ["--diagnostic-reveal-ores", "diamond"]])
    expect(await invoke(...args)).toMatchObject({ code: 1, stdout: "", stderr: expect.stringContaining("--strategy model --model PROVIDER/MODEL") });
});
test("explicit model, parallel, continuation and ore-assisted commands reach the real display guard", async () => {
  for (const args of [["--parallel-world", ...model, "diamond"], [...model, "diamond", "--parallel-world", "--continue-from", runName],
    [...model, "nether_portal"], ["--diagnostic-reveal-ores", ...model, "diamond"], [...model, "beat_game"],
    [...model, "--task", "Build a shelter", "custom", "--continue-from", runName],
    [...model, "--reasoning", "high", "diamond", "--continue-from", runName]])
    expect(await invoke(...args)).toMatchObject({ code: 1, stdout: "", stderr: expect.stringContaining(process.platform === "darwin" ? "ffmpeg is required" : "refusing to use a desktop display") });
});
test("a lane flag cannot hide a missing reasoning value", async () => {
  expect(await invoke("--strategy", "model", "--model", "fixture/model", "--reasoning", "--parallel-world", "high", "diamond"))
    .toMatchObject({ code: 1, stderr: expect.stringContaining("Invalid or repeated --reasoning") });
});
test("parallel admission rejects recovery and diagnostic worlds before setup", async () => {
  for (const args of [[...model, "diamond", "--recover-crash-autosave", runName], [...model, "diamond", "--recover-orphan-autosave", runName],
    ["diamond", "--replay-incident", runName], ["--diagnostic-pool"]])
    expect(await invoke(...args, "--parallel-world")).toMatchObject({ code: 1, stderr: expect.stringContaining("only available for ordinary") });
});
test("same-boot recovery requires a scope and v1 diagnostics are not accepted", async () => {
  expect(await invoke(...model, "diamond", "--recover-orphan-autosave", runName)).toMatchObject({ code: 1, stderr: expect.stringContaining("Set SURVIVAL_AGENT_ORPHAN_SCOPE") });
  for (const flag of ["--diagnostic-descent", "--diagnostic-terrain", "--diagnostic-macro-trial", "--diagnostic-urgent-creeper"])
    expect(await invoke(flag)).toMatchObject({ code: 1, stderr: expect.stringContaining("Usage:") });
  expect(await invoke("--parallel-world", "diamond", "--parallel-world")).toMatchObject({ code: 1, stderr: expect.stringContaining("Repeated --parallel-world") });
});
test("world history requires explicit opt-in and excludes diagnostics and crash recovery", async () => {
  for (const args of [[...model, "diamond"], [...model, "diamond", "--continue-from", runName],
    [...model, "--task", "--remember-world", "custom"]])
    expect(await invoke("--remember-world", ...args)).toMatchObject({
      code: 1, stdout: "", stderr: expect.stringContaining("refusing to use a desktop display"),
    });
  expect(await invoke("--remember-world", ...model, "diamond", "--remember-world"))
    .toMatchObject({ code: 1, stderr: expect.stringContaining("Repeated --remember-world") });
  for (const args of [[...model, "--diagnostic-reveal-ores", "diamond"], ["--diagnostic-pool"],
    ["diamond", "--replay-incident", runName, "--diagnostic-order", "mine_ore:iron:1"],
    [...model, "diamond", "--recover-crash-autosave", runName], [...model, "diamond", "--recover-orphan-autosave", runName]])
    expect(await invoke(...args, "--remember-world")).toMatchObject({
      code: 1, stdout: "", stderr: expect.stringContaining("--remember-world requires ordinary model play"),
    });
});
test("reconnect is a distinct source for an explicit ordinary model", async () => {
  expect(await invoke(...model, "diamond", "--reconnect-from", runName)).toMatchObject({
    code: 1, stdout: "", stderr: expect.stringContaining("refusing to use a desktop display"),
  });
  expect(await invoke(...model, "--diagnostic-reveal-ores", "diamond", "--reconnect-from", runName))
    .toMatchObject({ code: 1, stderr: expect.stringContaining("--reconnect-from requires ordinary model play") });
  for (const extra of [["--continue-from", runName], ["--recover-crash-autosave", runName], ["--reconnect-from", runName]])
    expect(await invoke(...model, "diamond", "--reconnect-from", runName, ...extra))
      .toMatchObject({ code: 1, stderr: expect.stringContaining("Usage:") });
});
test("Wiki lookups are opt-in for ordinary model play and a task cannot act as the flag", async () => {
  for (const args of [[...model, "diamond"], [...model, "--task", "--wiki", "custom"],
    [...model, "diamond", "--remember-world", "--reconnect-from", runName]])
    expect(await invoke("--wiki", ...args)).toMatchObject({
      code: 1, stdout: "", stderr: expect.stringContaining("refusing to use a desktop display"),
    });
  expect(await invoke("--wiki", "diamond")).toMatchObject({ code: 1, stderr: expect.stringContaining("--strategy model") });
  expect(await invoke("--wiki", ...model, "diamond", "--wiki"))
    .toMatchObject({ code: 1, stderr: expect.stringContaining("Repeated --wiki") });
  for (const args of [["--diagnostic-pool"], [...model, "diamond", "--diagnostic-reveal-ores"],
    ["diamond", "--replay-incident", runName, "--diagnostic-order", "mine_ore:iron:1"]])
    expect(await invoke("--wiki", ...args)).toMatchObject({ code: 1, stderr: expect.stringContaining("--wiki requires ordinary model play") });
});
