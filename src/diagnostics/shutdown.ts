import type { ChildProcess } from "node:child_process";
import { writeFile, type FileHandle } from "node:fs/promises";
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
  metrics: { passed: boolean; reason: string };
  clientProc?: ChildProcess;
  recorderProc?: ChildProcess;
  serverProc?: ChildProcess;
  capture?: Pick<Awaited<ReturnType<typeof macCapture>>, "finish" | "close">;
  serverLogFd: FileHandle;
  ffmpegLogFd: FileHandle;
};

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
  await Promise.all([stopRecorder(), attempt(() => stopGroup(serverProc, "stop\n", 45_000))]);
  await Promise.all([attempt(() => run.serverLogFd.close()), attempt(() => run.ffmpegLogFd.close())]);
  if (failed || metrics.passed && (serverProc?.exitCode !== 0 || recorderProc?.exitCode !== 0 ||
      !clientProc || !exited(clientProc))) {
    metrics.passed = false;
    metrics.reason = "Diagnostic shutdown or recording incomplete";
  }
  await writeFile(path.join(run.runDir, "result.json"), JSON.stringify(metrics, null, 2) + "\n", { mode: 0o600 });
}
