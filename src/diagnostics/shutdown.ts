import type { ChildProcess } from "node:child_process";
import { readFile, writeFile, type FileHandle } from "node:fs/promises";
import path from "node:path";
import type { macCapture } from "../agent/mac-capture.ts";

function exited(child: ChildProcess) {
  return child.exitCode !== null || child.signalCode !== null;
}

function waitExit(child: ChildProcess, timeout: number) {
  if (exited(child)) return Promise.resolve(true);
  return new Promise<boolean>(resolve => {
    const done = () => { clearTimeout(timer); resolve(true); };
    const timer = setTimeout(() => { child.off("close", done); resolve(false); }, timeout);
    child.once("close", done);
  });
}

async function stopGroup(child: ChildProcess | undefined, graceful: string | null, graceMs: number) {
  if (!child || exited(child)) return;
  if (graceful && child.stdin?.writable) {
    child.stdin.on("error", () => {});
    child.stdin.write(graceful);
  }
  if (graceMs && await waitExit(child, graceMs)) return;
  if (!child.pid || exited(child)) return;
  for (const [signal, timeout] of [["SIGTERM", 3000], ["SIGKILL", 1500]] as const) {
    try { process.kill(-child.pid, signal); } catch { /* Wait for the owned child. */ }
    if (await waitExit(child, timeout)) return;
  }
  throw new Error("Diagnostic process failed to exit.");
}

type DiagnosticRun = {
  runDir: string;
  metrics: {
    passed: boolean;
    reason: string;
    modelPlansPublished: number;
    modelPlansApplied: number;
    modelPlanTasks: string[];
    modelPlanStances?: string[];
    modelDescentMethods?: string[];
  };
  strategist?: {
    stop(): Promise<void>;
    outcome(): { plansPublished: number; plansApplied: number };
  };
  evaluate?: () => { passed: boolean; reason: string };
  afterSave?: () => Promise<void>;
  clientProc?: ChildProcess;
  recorderProc?: ChildProcess;
  serverProc?: ChildProcess;
  capture?: Pick<Awaited<ReturnType<typeof macCapture>>, "finish" | "close">;
  serverLogFd: FileHandle;
  ffmpegLogFd: FileHandle;
};

async function drainStrategist({ strategist, metrics, runDir }: DiagnosticRun) {
  if (!strategist) return;
  try {
    await strategist.stop();
  } finally {
    // stop() reconciles the last applied plan before draining credentials and
    // preview writes. Preserve the reconciled counts even if a later step fails.
    const out = strategist.outcome();
    metrics.modelPlansPublished = out.plansPublished;
    metrics.modelPlansApplied = out.plansApplied;
    const events = await readFile(path.join(runDir, "strategist/events.jsonl"), "utf8").catch(() => "");
    for (const line of events.split("\n")) {
      if (!line) continue;
      let event;
      try { event = JSON.parse(line); } catch { continue; }
      if (event?.event !== "plan_published") continue;
      if (typeof event.combatStance === "string") metrics.modelPlanStances?.push(event.combatStance);
      if (typeof event.descentMethod === "string") metrics.modelDescentMethods?.push(event.descentMethod);
      if (Array.isArray(event.tasks)) for (const task of event.tasks) {
        if (typeof task?.kind === "string")
          metrics.modelPlanTasks.push(metrics.modelDescentMethods ? `${task.kind}:${task.target ?? ""}` : task.kind);
      }
    }
  }
}

/** Always attempt the world save, even when releasing video resources fails. */
export async function finishDiagnostic(run: DiagnosticRun) {
  const { clientProc, recorderProc, serverProc, capture, metrics } = run;
  let failed = false;
  const attempt = async (step: () => Promise<void>) => {
    try { await step(); } catch { failed = true; }
  };
  await attempt(() => stopGroup(clientProc, null, 0));
  const stopRecorder = async () => {
    if (capture) await attempt(() => capture.finish());
    await attempt(() => stopGroup(recorderProc, capture ? null : "q", 3500));
    if (capture) await attempt(() => capture.close());
  };
  const [strategyOK] = await Promise.all([
    drainStrategist(run).then(() => true, () => false),
    stopRecorder(),
    attempt(() => stopGroup(serverProc, "stop\n", 45_000)),
  ]);
  await Promise.all([attempt(() => run.serverLogFd.close()), attempt(() => run.ffmpegLogFd.close())]);

  // A worker that failed during startup or observation already has a reason.
  // Never score its partial observations or overwrite that first failure.
  if (run.evaluate || metrics.passed) {
    if (!strategyOK) {
      metrics.passed = false;
      metrics.reason = "Diagnostic strategist did not drain cleanly";
    } else if (failed || serverProc?.exitCode !== 0 || recorderProc?.exitCode !== 0 || !clientProc || !exited(clientProc)) {
      metrics.passed = false;
      metrics.reason = "Diagnostic shutdown or recording incomplete";
    } else if (run.evaluate) {
      try {
        await run.afterSave?.();
        Object.assign(metrics, run.evaluate());
      }
      catch { metrics.passed = false; metrics.reason = "Diagnostic evaluation failed"; }
    }
  }
  await writeFile(path.join(run.runDir, "result.json"), JSON.stringify(metrics, null, 2) + "\n", { mode: 0o600 });
}
