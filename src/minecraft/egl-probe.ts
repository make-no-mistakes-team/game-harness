import { CFunction, dlopen, FFIType, type Pointer, ptr } from "bun:ffi";

const EGL_PLATFORM_DEVICE_EXT = 0x313f;
const EGL_OPENGL_API = 0x30a2;
const EGL_SURFACE_TYPE = 0x3033;
const EGL_PBUFFER_BIT = 0x0001;
const EGL_RENDERABLE_TYPE = 0x3040;
const EGL_OPENGL_BIT = 0x0008;
const EGL_RED_SIZE = 0x3024;
const EGL_GREEN_SIZE = 0x3023;
const EGL_BLUE_SIZE = 0x3022;
const EGL_ALPHA_SIZE = 0x3021;
const EGL_DEPTH_SIZE = 0x3025;
const EGL_WIDTH = 0x3057;
const EGL_HEIGHT = 0x3056;
const EGL_NONE = 0x3038;
const EGL_CONTEXT_MAJOR_VERSION = 0x3098;
const EGL_CONTEXT_MINOR_VERSION = 0x30fb;
const EGL_CONTEXT_OPENGL_PROFILE_MASK = 0x30fd;
const EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT = 0x00000001;
const GL_RENDERER = 0x1f01;
const GL_VERSION = 0x1f02;

function main(): number {
  const egl = dlopen("libEGL.so.1", {
    eglGetProcAddress: { args: [FFIType.cstring], returns: FFIType.ptr },
    eglGetPlatformDisplay: { args: [FFIType.u32, FFIType.ptr, FFIType.ptr], returns: FFIType.ptr },
    eglInitialize: { args: [FFIType.ptr, FFIType.ptr, FFIType.ptr], returns: FFIType.u32 },
    eglBindAPI: { args: [FFIType.u32], returns: FFIType.u32 },
    eglChooseConfig: { args: [FFIType.ptr, FFIType.ptr, FFIType.ptr, FFIType.i32, FFIType.ptr], returns: FFIType.u32 },
    eglCreateContext: { args: [FFIType.ptr, FFIType.ptr, FFIType.ptr, FFIType.ptr], returns: FFIType.ptr },
    eglCreatePbufferSurface: { args: [FFIType.ptr, FFIType.ptr, FFIType.ptr], returns: FFIType.ptr },
    eglMakeCurrent: { args: [FFIType.ptr, FFIType.ptr, FFIType.ptr, FFIType.ptr], returns: FFIType.u32 },
    eglDestroySurface: { args: [FFIType.ptr, FFIType.ptr], returns: FFIType.u32 },
    eglDestroyContext: { args: [FFIType.ptr, FFIType.ptr], returns: FFIType.u32 },
    eglTerminate: { args: [FFIType.ptr], returns: FFIType.u32 },
  });
  const gl = dlopen("libGL.so.1", {
    glGetString: { args: [FFIType.u32], returns: FFIType.cstring },
  });

  const queryPtr = egl.symbols.eglGetProcAddress(Buffer.from("eglQueryDevicesEXT\0"));
  if (!queryPtr) return 1;
  const queryDevices = CFunction({
    ptr: queryPtr,
    args: [FFIType.i32, FFIType.ptr, FFIType.ptr],
    returns: FFIType.u32,
  });

  const devices = new BigUint64Array(16);
  const count = new Int32Array(1);
  if (!queryDevices(devices.length, ptr(devices), ptr(count)) || count[0]! <= 0) return 1;

  const cfgAttribs = new Int32Array([
    EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
    EGL_RENDERABLE_TYPE, EGL_OPENGL_BIT,
    EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
    EGL_DEPTH_SIZE, 24,
    EGL_NONE,
  ]);
  const ctxAttribs = new Int32Array([
    EGL_CONTEXT_MAJOR_VERSION, 3,
    EGL_CONTEXT_MINOR_VERSION, 2,
    EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT,
    EGL_NONE,
  ]);
  const surfAttribs = new Int32Array([EGL_WIDTH, 64, EGL_HEIGHT, 64, EGL_NONE]);
  const major = new Int32Array(1);
  const minor = new Int32Array(1);
  const configs = new BigUint64Array(1);
  const numConfigs = new Int32Array(1);

  for (let i = 0; i < count[0]!; i++) {
    const dev = devices[i]!;
    if (!dev) continue;
    const dpy = egl.symbols.eglGetPlatformDisplay(EGL_PLATFORM_DEVICE_EXT, dev, null);
    if (!dpy || !egl.symbols.eglInitialize(dpy, ptr(major), ptr(minor))) continue;
    let ctx: bigint | Pointer | null = null;
    let surf: bigint | Pointer | null = null;
    try {
      if (!egl.symbols.eglBindAPI(EGL_OPENGL_API)) continue;
      if (!egl.symbols.eglChooseConfig(dpy, ptr(cfgAttribs), ptr(configs), 1, ptr(numConfigs)) || numConfigs[0]! < 1) continue;
      const cfg = configs[0]!;
      ctx = egl.symbols.eglCreateContext(dpy, cfg, null, ptr(ctxAttribs));
      surf = egl.symbols.eglCreatePbufferSurface(dpy, cfg, ptr(surfAttribs));
      if (!ctx || !surf || !egl.symbols.eglMakeCurrent(dpy, surf, surf, ctx)) continue;
      const renderer = gl.symbols.glGetString(GL_RENDERER)?.toString() ?? "";
      const version = gl.symbols.glGetString(GL_VERSION)?.toString() ?? "";
      egl.symbols.eglMakeCurrent(dpy, null, null, null);
      if (renderer && !/llvmpipe|softpipe|swrast|lavapipe/i.test(renderer)
          && /^(?:[4-9]\.\d|3\.[2-9])/.test(version)) {
        console.log(`EGL_DEVICE_OK: ${renderer} | ${version}`);
        return 0;
      }
    } finally {
      egl.symbols.eglMakeCurrent(dpy, null, null, null);
      if (surf) egl.symbols.eglDestroySurface(dpy, surf);
      if (ctx) egl.symbols.eglDestroyContext(dpy, ctx);
      egl.symbols.eglTerminate(dpy);
    }
  }
  return 1;
}

try {
  process.exit(main());
} catch {
  process.exit(1);
}
