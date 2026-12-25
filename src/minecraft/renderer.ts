import { execFile } from "node:child_process";
import path from "node:path";
import { promisify } from "node:util";

const probe = promisify(execFile);
const zink = { MESA_LOADER_DRIVER_OVERRIDE: "zink", LIBGL_KOPPER_DRI2: "true" };
const eglProbeScript = path.join(import.meta.dir, "egl-probe.ts");

async function defaultProbeEglDevice(settings: Record<string, string>, signal: AbortSignal): Promise<boolean> {
  const { stdout } = await probe(process.execPath, [eglProbeScript], {
    env: settings, cwd: settings.HOME, encoding: "utf8", timeout: 2_500, killSignal: "SIGKILL", signal,
  });
  return /^EGL_DEVICE_OK:/m.test(stdout);
}

// Probe the actual private display with the same restricted client
// environment. Presence of a GPU on the desktop says nothing about Xvfb.
export async function renderEnvironment(
  env: Record<string, string>,
  signal: AbortSignal,
  inspect?: (settings: Record<string, string>) => Promise<string>,
  probeEglDevice?: (settings: Record<string, string>) => Promise<boolean>,
): Promise<Record<string, string>> {
  const runInspect = inspect ?? (async (settings: Record<string, string>) => {
    const { stdout, stderr } = await probe("/usr/bin/glxinfo", ["-B"], {
      env: settings, cwd: settings.HOME, encoding: "utf8", timeout: 2_500, killSignal: "SIGKILL", signal,
    });
    return stderr ? `${stderr}\n${stdout}` : stdout;
  });
  const runEglProbe = probeEglDevice ?? (inspect ? async () => false : (settings: Record<string, string>) => defaultProbeEglDevice(settings, signal));
  signal.throwIfAborted();
  try {
    const initial = await runInspect(env);
    if (!/^OpenGL renderer string: (llvmpipe|softpipe)\b/im.test(initial)) return env;
    signal.throwIfAborted();
    try {
      const candidate = { ...env, ...zink };
      const result = await runInspect(candidate);
      signal.throwIfAborted();
      if (/^\s*Accelerated: yes\s*$/im.test(result)
          && /^OpenGL renderer string: zink\b/im.test(result)
          && !/llvmpipe|lavapipe|softpipe/i.test(result)
          && !/zink: could not create swapchain|No DRI3 support|MESA: error:/i.test(result)
          && /^OpenGL core profile version string: (?:[4-9]\.\d|3\.[3-9])/m.test(result)) return candidate;
    } catch {
      signal.throwIfAborted();
    }
    if (await runEglProbe(env)) {
      signal.throwIfAborted();
      return { ...env, GAMEHARNESS_EGL_DEVICE: "1" };
    }
  } catch {
    signal.throwIfAborted();
    // Missing or incompatible optional renderer. Keep the system default.
  }
  return env;
}
