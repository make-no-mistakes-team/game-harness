import { readFileSync } from "node:fs";
import { totalmem } from "node:os";

// Both JVMs permit 2 GiB of heap. Leave another GiB for native allocations,
// the recorder, display and runner in addition to the desktop reserve.
const LAUNCH_MIB = 5 * 1024;
const INTERVAL_MS = 1000;
export const MEMORY_UNAVAILABLE = "Cannot check available system memory. Check system memory reporting before starting.";
export const MEMORY_BUSY = "System memory is under pressure. Close unused apps or wait before starting Minecraft.";

export interface MemorySample {
  availableMiB: number;
  reserveMiB: number;
  some?: number;
  full?: number;
}
export function parseMemory(meminfo: string, pressure = ""): MemorySample | undefined {
  const amount = (name: string) => Number(new RegExp("^" + name + ":\\s+(\\d+) kB$", "m").exec(meminfo)?.[1]);
  const total = amount("MemTotal"), available = amount("MemAvailable");
  if (!Number.isSafeInteger(total) || total <= 0 || !Number.isSafeInteger(available) || available > total) return;
  const psi = (key: string) => {
    const sample = Number(new RegExp("^" + key + " avg10=([0-9.]+) ", "m").exec(pressure)?.[1]);
    return sample >= 0 && sample <= 100 ? sample : undefined;
  };
  return {
    availableMiB: Math.floor(available / 1024),
    reserveMiB: Math.max(2048, Math.min(4096, Math.ceil(total / (8 * 1024)))),
    some: psi("some"), full: psi("full"),
  };
}

// Query only. Darwin reports an integer percentage for the whole host.
// Round down to MiB and apply the same reserve as on Linux.
export function darwinMemory(report: string, totalBytes: number): MemorySample | undefined {
  const match = /^System-wide memory free percentage:\s*(\d{1,3})%\s*$/m.exec(report);
  const percent = Number(match?.[1]);
  if (!Number.isSafeInteger(totalBytes) || totalBytes <= 0 || !Number.isInteger(percent) || percent > 100) return;
  const total = totalBytes / (1024*1024);
  return {availableMiB: Math.floor(total * percent / 100), reserveMiB: Math.max(2048, Math.min(4096, Math.ceil(total / 8)))};
}

export function systemMemory() {
  if (process.platform === "darwin") {
    try {
      const result = Bun.spawnSync(["/usr/bin/memory_pressure", "-Q"], {
        env: { PATH:"/usr/bin:/bin", LC_ALL:"C" }, timeout: 800, stderr:"ignore",
      });
      return result.exitCode === 0 ? darwinMemory(result.stdout.toString(), totalmem()) : undefined;
    } catch { return; }
  }
  let psi = "";
  try { psi = readFileSync("/proc/pressure/memory", "utf8"); } catch { /* Optional on older kernels. */ }
  try { return parseMemory(readFileSync("/proc/meminfo", "utf8"), psi); }
  catch { return; }
}

function thrashing(m: MemorySample) {
  return (m.full ?? 0) >= 1 || (m.some ?? 0) >= 5;
}

export function launchMemory(m: MemorySample | undefined) {
  if (!m) return { id:"memory", ready:false, label: MEMORY_UNAVAILABLE };
  const need = m.reserveMiB + LAUNCH_MIB;
  const label = "Available memory " + (m.availableMiB / 1024).toFixed(1) + " GiB (need " +
    (Math.ceil(need / 102.4) / 10).toFixed(1) + " GiB)";
  return { id:"memory", ready: m.availableMiB >= need && !thrashing(m),
    label: thrashing(m) ? MEMORY_BUSY : label };
}

export function assertLaunchMemory(read = systemMemory) {
  const state = launchMemory(read());
  if (!state.ready) throw new Error(state.label.startsWith("Available memory") ? MEMORY_BUSY + " " + state.label : state.label);
}

/** Sample independently of client ticks, the model and disk scans. One low
 * sample may be a transient cache fluctuation. Leave immediately at the hard
 * floor or when the host is already losing time to memory contention. */
export function watchMemory(signal: AbortSignal, stop: (reason: "pressure" | "reserve" | "unavailable", sample?: MemorySample) => void,
    read = systemMemory) {
  let low = 0, missing = 0;
  let timer: ReturnType<typeof setInterval> | undefined;
  let ended = signal.aborted;
  function close() {
    ended = true;
    if (timer !== undefined) clearInterval(timer);
    signal.removeEventListener("abort", close);
  }
  function check() {
    if (ended) return;
    const m = read();
    if (!m) {
      if (++missing < 3) return;
      close();
      stop("unavailable");
      return;
    }
    missing = 0;
    low = m.availableMiB < m.reserveMiB ? low + 1 : 0;
    if (m.availableMiB >= m.reserveMiB * .75 && low < 2 && !thrashing(m)) return;
    close();
    stop(thrashing(m) ? "pressure" : "reserve", m);
  }
  if (!ended) {
    signal.addEventListener("abort", close, {once:true});
    timer = setInterval(check, INTERVAL_MS);
    timer.unref();
    check();
  }
  return check;
}
