import { expect, test } from "bun:test";

for (const mode of ["cli", "desktop"]) test(`${mode}: summary policy and applied plans survive failed calls and repeated stop`, async () => {
  const child = Bun.spawn([process.execPath, new URL("./helpers/strategist-accounting.fixture.ts", import.meta.url).pathname], {
    env: { ...process.env, GAMEHARNESS_GUI_TELEMETRY: mode === "desktop" ? "1" : "", TYPESAFE_API_KEY: "" },
    stdout: "pipe", stderr: "pipe",
  });
  const [code, stdout, stderr] = await Promise.all([
    child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
  ]);
  expect({ code, stderr }).toEqual({ code: 0, stderr: "" });
  expect(stdout).toContain("counted once");
  expect(stdout).toContain("summary, rationale and failed-call cleanup verified");
  expect(stdout).toContain("superseded reply discarded, request accounting preserved");
  expect(stdout).toContain("chat answered once, request accounting preserved");
}, 15_000);

test("chat and plans share provider failure backoff", async () => {
  const child = Bun.spawn([process.execPath, new URL("./helpers/strategist-chat-backoff.fixture.ts", import.meta.url).pathname], {
    env: { ...process.env, GAMEHARNESS_GUI_TELEMETRY: "", TYPESAFE_API_KEY: "" }, stdout: "pipe", stderr: "pipe",
  });
  const [code, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
  expect({ code, stderr }).toEqual({ code: 0, stderr: "" });
  expect(stdout).toContain("chat observes shared backoff");
}, 15000);
