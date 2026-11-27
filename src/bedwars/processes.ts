import { spawn, type ChildProcess, type ChildProcessWithoutNullStreams } from "node:child_process";
import { randomBytes } from "node:crypto";
import { open, writeFile } from "node:fs/promises";
import { createInterface } from "node:readline";
import path from "node:path";

export type ProcessExit = { code: number | null; signal: NodeJS.Signals | null };

export function ownProcess(child: ChildProcess) {
  let exit: ProcessExit | undefined;
  const closed = new Promise<ProcessExit>(resolve => {
    child.on("error", () => {});
    child.once("close", (code, signal) => { exit = { code, signal }; resolve(exit); });
  });
  return { child, closed, get exit() { return exit; } };
}
export type OwnedProcess = ReturnType<typeof ownProcess>;

export async function waitFor<T>(
  read: () => T | undefined | Promise<T | undefined>,
  signal: AbortSignal,
): Promise<T> {
  for (;;) {
    signal.throwIfAborted();
    const value = await read();
    if (value !== undefined) return value;
    await Bun.sleep(100);
  }
}

export async function stopProcess(process: OwnedProcess, graceful: NodeJS.Signals, graceMs = 5000) {
  if (!process.exit) process.child.kill(graceful);
  const cleared = await Promise.race([process.closed, Bun.sleep(graceMs).then(() => null)]);
  if (!cleared) process.child.kill("SIGKILL");
  const final = cleared ?? await Promise.race([process.closed, Bun.sleep(5000).then(() => null)]);
  if (!final) throw new Error("An owned BedWars process could not be drained.");
  return final;
}

export function watchLines(child: ChildProcessWithoutNullStreams, accept: (line: string) => void) {
  const lines = createInterface({ input: child.stdout, crlfDelay: Infinity });
  lines.on("line", accept);
  child.stderr.resume();
  child.stdin.on("error", () => {});
}

async function addDisplayCookie(authority: string, display: string, cookie: string, signal: AbortSignal) {
  signal.throwIfAborted();
  const process = ownProcess(spawn("xauth", ["-f", authority, "add", display, "MIT-MAGIC-COOKIE-1", cookie],
    { stdio: "ignore" }));
  const timeout = AbortSignal.any([signal, AbortSignal.timeout(3000)]);
  try {
    const result = await waitFor(() => process.exit, timeout);
    if (result.code !== 0) throw new Error("Could not prepare private display authorization.");
  } finally {
    if (!process.exit) await stopProcess(process, "SIGTERM");
  }
}

export async function openDisplay(directory: string, signal: AbortSignal) {
  const authority = path.join(directory, "Xauthority");
  // xauth cookies are kept in the private slot directory.
  await writeFile(authority, "", { mode: 0o600, flag: "wx" });
  const cookie = randomBytes(16).toString("hex");
  await addDisplayCookie(authority, ":0", cookie, signal);
  const child = spawn("Xvfb", ["-displayfd", "1", "-screen", "0", "1280x720x24",
    "-nolisten", "tcp", "-auth", authority], { stdio: ["ignore", "pipe", "ignore"] });
  const process = ownProcess(child);
  let result = "";
  child.stdout.on("data", (chunk: Buffer) => {
    if (result.length < 48) result += chunk.toString();
  });
  try {
    const number = await waitFor(() => {
      if (process.exit) throw new Error("Private Xvfb display exited during startup.");
      return /^(\d{1,5})\n$/.exec(result)?.[1];
    }, signal);
    const display = `:${number}`;
    if (display !== ":0") await addDisplayCookie(authority, display, cookie, signal);
    return { process, display, authority };
  } catch (error) {
    await stopProcess(process, "SIGTERM");
    throw error;
  }
}

export async function recordDisplay(directory: string, display: string, authority: string, seconds: number) {
  const file = await open(path.join(directory, "recording.log"), "wx", 0o600);
  try {
    return ownProcess(spawn("ffmpeg", ["-nostdin", "-hide_banner", "-loglevel", "warning",
      "-f", "x11grab", "-framerate", "30", "-video_size", "1280x720", "-i", display,
      "-an", "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
      "-t", String(seconds), "-fs", String(256 * 1024 ** 2), path.join(directory, "screen.mp4")], {
      env: { PATH: "/usr/bin:/bin", HOME: directory, LANG: "C.UTF-8", XAUTHORITY: authority },
      stdio: ["ignore", "ignore", file.fd],
    }));
  } finally { await file.close(); }
}
