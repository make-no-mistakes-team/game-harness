import { expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, open, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { finishDiagnostic } from "../src/diagnostics/shutdown.ts";

test("a failed capture cleanup still drains both workers, closes logs and writes a failed diagnostic", async () => {
  const runDir = await mkdtemp(join(tmpdir(), "diagnostic-close-"));
  const serverLogFd = await open(join(runDir, "server.log"), "wx");
  const ffmpegLogFd = await open(join(runDir, "recorder.log"), "wx");
  const worker = (command: string) => spawn(process.execPath, ["-e",
    `process.exit((await Bun.stdin.text()).trim() === ${JSON.stringify(command)} ? 0 : 1)`],
    { detached: true, stdio: ["pipe", "ignore", "ignore"] });
  const serverProc = spawn(process.execPath, ["-e",
    'process.stdin.once("data", bytes => process.exit(bytes.toString() === "stop\\n" ? 0 : 1))'],
    { detached: true, stdio: ["pipe", "ignore", "ignore"] });
  const recorderProc = worker(""), clientProc = worker("");
  try {
    const closed = once(clientProc, "close");
    clientProc.stdin.end();
    await closed;
    const metrics = { passed: true, reason: "initial result" };
    await finishDiagnostic({
      runDir, metrics, clientProc, recorderProc, serverProc, serverLogFd, ffmpegLogFd,
      capture: {
        async finish() { recorderProc.stdin.end(); },
        async close() { throw new Error("cleanup refused"); },
      },
    });
    expect(recorderProc.exitCode).toBe(0);
    expect(serverProc.exitCode).toBe(0);
    expect(serverLogFd.fd).toBe(-1);
    expect(ffmpegLogFd.fd).toBe(-1);
    expect(JSON.parse(await readFile(join(runDir, "result.json"), "utf8"))).toEqual({
      passed: false, reason: "Diagnostic shutdown or recording incomplete",
    });
  } finally {
    for (const proc of [clientProc, serverProc, recorderProc])
      if (proc.exitCode === null && proc.signalCode === null) proc.kill("SIGKILL");
    await rm(runDir, { recursive: true, force: true });
  }
}, 15000);
