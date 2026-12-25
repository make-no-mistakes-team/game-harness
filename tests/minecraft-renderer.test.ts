import { expect, test } from "bun:test";
import { renderEnvironment } from "../src/minecraft/renderer.ts";

const env = { DISPLAY: ":99", HOME: "/private/client" };
const base = "OpenGL renderer string: llvmpipe (LLVM)";
const gpu = "   Accelerated: yes\nOpenGL renderer string: zink Vulkan\nOpenGL core profile version string: 4.6";

test("the private display can use a probed hardware renderer without inheriting desktop settings", async () => {
  const signal = new AbortController().signal;
  const result = await renderEnvironment(env, signal, async s => s === env ? base : gpu);
  expect(result).toEqual({ ...env, LIBGL_KOPPER_DRI2: "true", MESA_LOADER_DRIVER_OVERRIDE: "zink" });
  expect(env).not.toHaveProperty("MESA_LOADER_DRIVER_OVERRIDE");
  let probes = 0;
  expect(await renderEnvironment(env, signal, async () => { probes++; return gpu; })).toBe(env);
  expect(probes).toBe(1);
});

test("failed, partial, software and incompatible probes leave the original display alone", async () => {
  const signal = new AbortController().signal;
  for (const result of [base, "", gpu.replace("yes", "no"), gpu.replace("4.6", "3.1"),
    gpu.replace("Vulkan", "Vulkan llvmpipe"), "Accelerated: yes",
    `MESA: error: zink: could not create swapchain\n${gpu}`,
    `MESA: info: vulkan: No DRI3 support detected\n${gpu}`]) {
    expect(await renderEnvironment(env, signal, async s => s === env ? base : result)).toBe(env);
  }
  expect(await renderEnvironment(env, signal, async () => { throw Error("not installed"); })).toBe(env);
  const cancel = new AbortController();
  await expect(renderEnvironment(env, cancel.signal, async () => { cancel.abort(); return base; })).rejects.toThrow();
});

test("falls back to hardware EGL DRM device when Xvfb lacks DRI3 for Zink", async () => {
  const signal = new AbortController().signal;
  const swapchainFail = `MESA: error: zink: could not create swapchain\n${gpu}`;
  const result = await renderEnvironment(env, signal, async s => s === env ? base : swapchainFail, async () => true);
  expect(result).toEqual({ ...env, GAMEHARNESS_EGL_DEVICE: "1" });

  let eglProbed = false;
  const zinkOk = await renderEnvironment(env, signal, async s => s === env ? base : gpu, async () => {
    eglProbed = true;
    return true;
  });
  expect(zinkOk).toEqual({ ...env, LIBGL_KOPPER_DRI2: "true", MESA_LOADER_DRIVER_OVERRIDE: "zink" });
  expect(eglProbed).toBe(false);

  expect(await renderEnvironment(env, signal, async s => s === env ? base : swapchainFail, async () => {
    throw Error("no egl");
  })).toBe(env);
});
