package io.gameharness.survival;

import com.sun.jna.Function;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import java.util.Locale;

/**
 * Headless hardware OpenGL context via EGL_PLATFORM_DEVICE_EXT (/dev/dri/renderD*).
 * Used when the private Xvfb display lacks DRI3 for Zink so Minecraft still renders
 * on the local GPU and X11Present blits completed frames to the private X11 window.
 */
public final class EglDeviceContext {
    private static final int EGL_PLATFORM_DEVICE_EXT = 0x313F;
    private static final int EGL_OPENGL_API = 0x30A2;
    private static final int EGL_SURFACE_TYPE = 0x3033;
    private static final int EGL_PBUFFER_BIT = 0x0001;
    private static final int EGL_RENDERABLE_TYPE = 0x3040;
    private static final int EGL_OPENGL_BIT = 0x0008;
    private static final int EGL_RED_SIZE = 0x3024;
    private static final int EGL_GREEN_SIZE = 0x3023;
    private static final int EGL_BLUE_SIZE = 0x3022;
    private static final int EGL_ALPHA_SIZE = 0x3021;
    private static final int EGL_DEPTH_SIZE = 0x3025;
    private static final int EGL_WIDTH = 0x3057;
    private static final int EGL_HEIGHT = 0x3056;
    private static final int EGL_NONE = 0x3038;
    private static final int EGL_CONTEXT_MAJOR_VERSION = 0x3098;
    private static final int EGL_CONTEXT_MINOR_VERSION = 0x30FB;
    private static final int EGL_CONTEXT_OPENGL_PROFILE_MASK = 0x30FD;
    private static final int EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT = 0x00000001;
    private static final int GL_RENDERER = 0x1F01;

    private interface EGL extends Library {
        Pointer eglGetProcAddress(String name);
        Pointer eglGetPlatformDisplay(int platform, Pointer nativeDisplay, int[] attribList);
        boolean eglInitialize(Pointer dpy, IntByReference major, IntByReference minor);
        boolean eglBindAPI(int api);
        boolean eglChooseConfig(Pointer dpy, int[] attribList, Pointer[] configs, int configSize, IntByReference numConfig);
        Pointer eglCreateContext(Pointer dpy, Pointer config, Pointer shareContext, int[] attribList);
        Pointer eglCreatePbufferSurface(Pointer dpy, Pointer config, int[] attribList);
        boolean eglMakeCurrent(Pointer dpy, Pointer draw, Pointer read, Pointer ctx);
        boolean eglDestroySurface(Pointer dpy, Pointer surface);
        boolean eglDestroyContext(Pointer dpy, Pointer ctx);
        boolean eglTerminate(Pointer dpy);
        int eglGetError();
    }

    private static boolean enabled = Boolean.getBoolean("gh.agent.eglDevice");
    private static EglDeviceContext active;

    private final EGL egl;
    private final Pointer display;
    private final Pointer surface;
    private final Pointer context;

    private EglDeviceContext(EGL egl, Pointer display, Pointer surface, Pointer context) {
        this.egl = egl;
        this.display = display;
        this.surface = surface;
        this.context = context;
    }

    public static boolean isActive() {
        return active != null;
    }

    static boolean isSoftwareRenderer(String renderer) {
        if (renderer == null || renderer.isBlank()) return true;
        String lower = renderer.toLowerCase(Locale.ROOT);
        return lower.contains("llvmpipe") || lower.contains("softpipe")
            || lower.contains("swrast") || lower.contains("lavapipe");
    }

    /** Create and verify a hardware EGL device context before GLFW opens the X11 window. */
    public static boolean prepare(int width, int height) {
        if (!enabled) return false;
        if (active != null) return true;
        try {
            EGL egl = Native.load("EGL", EGL.class);
            Pointer queryAddr = egl.eglGetProcAddress("eglQueryDevicesEXT");
            if (queryAddr == null) {
                enabled = false;
                return false;
            }
            Function queryDevices = Function.getFunction(queryAddr);
            Pointer[] devices = new Pointer[16];
            IntByReference count = new IntByReference();
            if (queryDevices.invokeInt(new Object[]{devices.length, devices, count}) == 0 || count.getValue() <= 0) {
                enabled = false;
                return false;
            }

            int[] cfgAttribs = {
                EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_BIT,
                EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                EGL_DEPTH_SIZE, 24,
                EGL_NONE
            };
            int[] ctxAttribs = {
                EGL_CONTEXT_MAJOR_VERSION, 3,
                EGL_CONTEXT_MINOR_VERSION, 2,
                EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT,
                EGL_NONE
            };
            int[] surfAttribs = { EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE };

            for (int i = 0; i < count.getValue(); i++) {
                Pointer dev = devices[i];
                if (dev == null) continue;
                Pointer dpy = egl.eglGetPlatformDisplay(EGL_PLATFORM_DEVICE_EXT, dev, null);
                IntByReference maj = new IntByReference(), min = new IntByReference();
                if (dpy == null || !egl.eglInitialize(dpy, maj, min)) continue;
                Pointer ctx = null;
                Pointer surf = null;
                boolean keep = false;
                try {
                    if (!egl.eglBindAPI(EGL_OPENGL_API)) continue;
                    Pointer[] configs = new Pointer[1];
                    IntByReference numCfg = new IntByReference();
                    if (!egl.eglChooseConfig(dpy, cfgAttribs, configs, 1, numCfg) || numCfg.getValue() < 1) continue;
                    ctx = egl.eglCreateContext(dpy, configs[0], null, ctxAttribs);
                    surf = egl.eglCreatePbufferSurface(dpy, configs[0], surfAttribs);
                    if (ctx == null || surf == null || !egl.eglMakeCurrent(dpy, surf, surf, ctx)) continue;
                    String renderer = queryRenderer(egl);
                    egl.eglMakeCurrent(dpy, null, null, null);
                    if (!isSoftwareRenderer(renderer)) {
                        active = new EglDeviceContext(egl, dpy, surf, ctx);
                        keep = true;
                        return true;
                    }
                } finally {
                    if (!keep) {
                        egl.eglMakeCurrent(dpy, null, null, null);
                        if (surf != null) egl.eglDestroySurface(dpy, surf);
                        if (ctx != null) egl.eglDestroyContext(dpy, ctx);
                        egl.eglTerminate(dpy);
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Fall back cleanly to standard GLFW GLX context creation.
        }
        enabled = false;
        return false;
    }

    private static String queryRenderer(EGL egl) {
        Pointer addr = egl.eglGetProcAddress("glGetString");
        Function fn = addr != null ? Function.getFunction(addr) : NativeLibrary.getInstance("GL").getFunction("glGetString");
        Pointer str = fn.invokePointer(new Object[]{GL_RENDERER});
        return str == null ? null : str.getString(0);
    }

    public static boolean makeCurrent() {
        var owner = active;
        if (owner == null) return false;
        if (!owner.egl.eglMakeCurrent(owner.display, owner.surface, owner.surface, owner.context)) {
            throw new IllegalStateException("Failed to bind EGL device context: 0x"
                + Integer.toHexString(owner.egl.eglGetError()));
        }
        return true;
    }

    public static void close() {
        var owner = active;
        if (owner == null) return;
        active = null;
        owner.egl.eglMakeCurrent(owner.display, null, null, null);
        owner.egl.eglDestroySurface(owner.display, owner.surface);
        owner.egl.eglDestroyContext(owner.display, owner.context);
        owner.egl.eglTerminate(owner.display);
    }
}
