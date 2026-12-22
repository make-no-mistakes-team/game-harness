import { expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdir, mkdtemp, open, readFile, rm, writeFile } from "node:fs/promises";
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
    const metrics = { passed: true, reason: "initial result",
      modelPlansPublished: 0, modelPlansApplied: 0, modelPlanTasks: [] as string[] };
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
    expect(JSON.parse(await readFile(join(runDir, "result.json"), "utf8"))).toMatchObject({
      passed: false, reason: "Diagnostic shutdown or recording incomplete",
    });
  } finally {
    for (const proc of [clientProc, serverProc, recorderProc])
      if (proc.exitCode === null && proc.signalCode === null) proc.kill("SIGKILL");
    await rm(runDir, { recursive: true, force: true });
  }
}, 15000);

for (const mode of ["capture error", "capture and stop errors", "stop error", "success"] as const) {
  test(`diagnostic waits for the final model receipt on ${mode}`, async () => {
    const runDir = await mkdtemp(join(tmpdir(), "diagnostic-strategy-"));
    const serverLogFd = await open(join(runDir, "server.log"), "wx");
    const ffmpegLogFd = await open(join(runDir, "recorder.log"), "wx");
    const worker = () => spawn(process.execPath, ["-e",
      'process.stdin.once("data", bytes => process.exit(bytes.toString().trim() === "stop" ? 0 : 1))'],
      { detached: true, stdio: ["pipe", "ignore", "ignore"] });
    const serverProc = worker(), clientProc = worker();
    const recorderProc = spawn(process.execPath, ["-e", "await Bun.stdin.text()"],
      { detached: true, stdio: ["pipe", "ignore", "ignore"] });
    const release = Promise.withResolvers<void>();
    let stops = 0, applied = 1, savedChecks = 0;
    const captureFailed = mode.startsWith("capture");
    const stopFailed = mode === "stop error" || mode === "capture and stop errors";
    const original = "error: Minecraft recording stopped advancing.";
    const metrics = {
      passed: false, reason: captureFailed ? original : "incomplete",
      ...(stopFailed ? { modelDescentMethods: [] as string[] } : { modelPlanStances: [] as string[] }),
      modelPlansPublished: 0, modelPlansApplied: 0, modelPlanTasks: [] as string[],
    };
    try {
      const closed = once(clientProc, "close");
      clientProc.stdin.end("stop");
      await closed;
      const saved = once(serverProc, "close"), recorded = once(recorderProc, "close");
      const finished = finishDiagnostic({
        runDir, metrics, clientProc, recorderProc, serverProc, serverLogFd, ffmpegLogFd,
        capture: { async finish() { recorderProc.stdin.end(); }, async close() {} },
        strategist: {
          async stop() {
            stops++;
            await release.promise;
            await mkdir(join(runDir, "strategist"));
            await writeFile(join(runDir, "strategist/events.jsonl"), JSON.stringify({
              event: "plan_published", combatStance: "defend", descentMethod: "water",
              tasks: [{ kind: "gather", target: "stone" }],
            }) + "\n");
            applied++;
            if (stopFailed) throw new Error("test drain error");
          },
          outcome: () => ({ plansPublished: 3, plansApplied: applied }),
        },
        afterSave: async () => {
          expect(serverProc.exitCode).toBe(0);
          expect(recorderProc.exitCode).toBe(0);
          expect(metrics.modelPlansApplied).toBe(2);
          savedChecks++;
        },
        evaluate: captureFailed ? undefined : () => ({ passed: metrics.modelPlansApplied === 2 && savedChecks === 1, reason: "evaluated" }),
      });
      // Neither process may wait behind a delayed provider close.
      await Promise.all([saved, recorded]);
      expect(serverProc.exitCode).toBe(0);
      expect(recorderProc.exitCode).toBe(0);
      expect(await Bun.file(join(runDir, "result.json")).exists()).toBe(false);
      release.resolve();
      await finished;
      expect(stops).toBe(1);
      expect(savedChecks).toBe(mode === "success" ? 1 : 0);
      const result = JSON.parse(await readFile(join(runDir, "result.json"), "utf8"));
      expect(result).toMatchObject({ passed: mode === "success", modelPlansApplied: 2, modelPlansPublished: 3 });
      expect(result).toMatchObject(stopFailed
        ? { modelDescentMethods: ["water"], modelPlanTasks: ["gather:stone"] }
        : { modelPlanStances: ["defend"], modelPlanTasks: ["gather"] });
      if (captureFailed) expect(result.reason).toBe(original);
      else if (stopFailed) expect(result.reason).toContain("strategist");
    } finally {
      release.resolve();
      for (const child of [clientProc, serverProc, recorderProc])
        if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
      await rm(runDir, { recursive: true, force: true });
    }
  }, 15000);
}
