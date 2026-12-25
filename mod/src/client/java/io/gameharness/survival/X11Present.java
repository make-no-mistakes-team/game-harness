package io.gameharness.survival;

import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import com.sun.jna.platform.unix.X11;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeX11;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

/**
 * Copy completed back/front buffers from an accelerated off-screen context
 * (Zink or EGL DRM device) to the private X11 window without stalling the
 * render thread. Uses double-buffered async PBO readbacks and a dedicated
 * X11 upload thread with its own display connection so both live viewers
 * and the recorder see complete 30 FPS frames while Minecraft stays responsive.
 */
public final class X11Present {
    private static final int WIDTH = 1280, HEIGHT = 720, ROW = WIDTH * 4, BYTES = ROW * HEIGHT;
    private static final long PRESENT_INTERVAL_NS = 33_000_000L;
    private static boolean enabled = Boolean.getBoolean("gh.agent.x11Present")
        && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private static X11Present active;

    private final long handle;
    private final X11.Display display;
    private final X11.Window window;
    private final X11.GC gc;
    private final X11.Pixmap stage;
    private final X11.XImage image;
    private final ByteBuffer topDown;
    private final int[] pbos = new int[2];
    private final int[] width = new int[1], height = new int[1];
    private final ArrayBlockingQueue<ByteBuffer> free = new ArrayBlockingQueue<>(2);
    private final ArrayBlockingQueue<ByteBuffer> ready = new ArrayBlockingQueue<>(2);
    private final Thread uploader;
    private int writeIndex;
    private boolean primed;
    private long lastPresentNs;
    private volatile boolean closed;

    private X11Present(long handle) {
        this.handle = handle;
        long id = GLFWNativeX11.glfwGetX11Window(handle);
        if (id == 0) throw new IllegalStateException("No private X11 window");
        X11 api = X11.INSTANCE;
        // Dedicated Xlib connection owned exclusively by the uploader thread.
        display = api.XOpenDisplay(null);
        if (display == null) throw new IllegalStateException("Could not open private X11 display");
        window = new X11.Window(id);
        var attributes = new X11.XWindowAttributes();
        if (api.XGetWindowAttributes(display, window, attributes) == 0 || attributes.depth != 24
                || attributes.width != WIDTH || attributes.height != HEIGHT) {
            api.XCloseDisplay(display);
            throw new IllegalStateException("Unexpected private display geometry");
        }
        // XDestroyImage owns the C allocation once XCreateImage succeeds.
        var data = new Pointer(Native.malloc(BYTES));
        if (Pointer.nativeValue(data) == 0) {
            api.XCloseDisplay(display);
            throw new IllegalStateException("No display buffer");
        }
        image = api.XCreateImage(display, attributes.visual, 24, X11.ZPixmap, 0, data, WIDTH, HEIGHT, 32, ROW);
        if (image == null) {
            Native.free(Pointer.nativeValue(data));
            api.XCloseDisplay(display);
            throw new IllegalStateException("Could not allocate XImage");
        }
        topDown = data.getByteBuffer(0, BYTES);
        stage = api.XCreatePixmap(display, window, WIDTH, HEIGHT, 24);
        gc = api.XCreateGC(display, window, new NativeLong(0), null);

        GL15.glGenBuffers(pbos);
        for (int pbo : pbos) {
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo);
            GL15.glBufferData(GL21.GL_PIXEL_PACK_BUFFER, BYTES, GL15.GL_STREAM_READ);
        }
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);

        for (int i = 0; i < 2; i++) free.add(ByteBuffer.allocateDirect(BYTES));
        uploader = Thread.ofPlatform().daemon().name("GameHarness X11 present").start(this::uploadLoop);
    }

    private void uploadLoop() {
        X11 api = X11.INSTANCE;
        while (!closed) {
            ByteBuffer raw;
            try {
                raw = ready.poll(50, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                break;
            }
            if (raw == null || closed) continue;
            try {
                flipRows(raw, topDown, ROW, HEIGHT);
                // A large XPutImage spans multiple requests. Display it in one
                // operation so a concurrent recorder cannot see half a turn.
                api.XPutImage(display, stage, gc, image, 0, 0, 0, 0, WIDTH, HEIGHT);
                api.XCopyArea(display, stage, window, gc, 0, 0, WIDTH, HEIGHT, 0, 0);
                api.XFlush(display);
            } finally {
                raw.clear();
                free.offer(raw);
            }
        }
    }

    public static boolean present(long handle) {
        if (!enabled) return false;
        boolean egl = EglDeviceContext.isActive();
        try {
            if (active == null) active = new X11Present(handle);
            if (active.handle != handle) return egl;
            long now = System.nanoTime();
            if (active.lastPresentNs != 0 && now - active.lastPresentNs < PRESENT_INTERVAL_NS) {
                GL11.glFlush();
                return true;
            }
            if (active.enqueueAsync(egl)) {
                active.lastPresentNs = now;
                return true;
            }
            if (egl) GL11.glFlush();
            return egl;
        } catch (RuntimeException | LinkageError unavailable) {
            System.err.println("Private X11 copy unavailable, using GLFW");
            enabled = false;
            return egl;
        }
    }

    private boolean enqueueAsync(boolean egl) {
        GLFW.glfwGetFramebufferSize(handle, width, height);
        int expectedRead = egl ? GL11.GL_FRONT : GL11.GL_BACK;
        if (width[0] != WIDTH || height[0] != HEIGHT
                || GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING) != 0
                || GL11.glGetInteger(GL11.GL_READ_BUFFER) != expectedRead
                || GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING) != 0
                || GL11.glGetInteger(GL11.GL_PACK_ROW_LENGTH) != 0
                || GL11.glGetInteger(GL11.GL_PACK_SKIP_ROWS) != 0
                || GL11.glGetInteger(GL11.GL_PACK_SKIP_PIXELS) != 0) return false;

        int readIndex = 1 - writeIndex;
        try {
            // Queue non-blocking async DMA readback for the current frame.
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbos[writeIndex]);
            GL11.glReadPixels(0, 0, WIDTH, HEIGHT, GL12.GL_BGRA, GL11.GL_UNSIGNED_BYTE, 0L);

            // Harvest the already-completed previous frame without blocking the render thread.
            if (primed) {
                ByteBuffer slot = free.poll();
                if (slot != null) {
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbos[readIndex]);
                    ByteBuffer mapped = GL30.glMapBufferRange(
                        GL21.GL_PIXEL_PACK_BUFFER, 0, BYTES, GL30.GL_MAP_READ_BIT);
                    if (mapped != null) {
                        try {
                            slot.clear();
                            slot.put(mapped);
                            slot.flip();
                        } finally {
                            GL15.glUnmapBuffer(GL21.GL_PIXEL_PACK_BUFFER);
                        }
                        if (!ready.offer(slot)) {
                            slot.clear();
                            free.offer(slot);
                        }
                    } else {
                        free.offer(slot);
                    }
                }
            }
            writeIndex = readIndex;
            primed = true;
        } finally {
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
        }
        GL11.glFlush();
        return true;
    }

    static void flipRows(ByteBuffer source, ByteBuffer out, int stride, int rows) {
        for (int row = 0; row < rows; row++)
            out.put((rows - row - 1) * stride, source, row * stride, stride);
    }

    public static void close() {
        var owner = active;
        if (owner == null) return;
        active = null;
        owner.closed = true;
        owner.uploader.interrupt();
        try {
            owner.uploader.join(1000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        try {
            GL15.glDeleteBuffers(owner.pbos);
        } catch (RuntimeException | LinkageError ignored) {
            // GL context may already be torn down on shutdown.
        }
        X11 api = X11.INSTANCE;
        api.XFreeGC(owner.display, owner.gc);
        api.XFreePixmap(owner.display, owner.stage);
        api.XDestroyImage(owner.image);
        api.XCloseDisplay(owner.display);
    }
}
