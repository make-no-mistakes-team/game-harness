import { expect, test } from "bun:test";

test("the strategist accounts for plans, superseded goals and chat requests in one session", async () => {
  const child = Bun.spawn([process.execPath, new URL("./helpers/strategist-accounting.fixture.ts", import.meta.url).pathname], {
    stdout: "pipe", stderr: "pipe",
  });
  const [code, stdout, stderr] = await Promise.all([
    child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
  ]);
  expect({ code, stderr }).toEqual({ code: 0, stderr: "" });
  expect(stdout).toContain("counted once");
  expect(stdout).toContain("superseded reply discarded, request accounting preserved");
  expect(stdout).toContain("chat answered once, request accounting preserved");
}, 15_000);
