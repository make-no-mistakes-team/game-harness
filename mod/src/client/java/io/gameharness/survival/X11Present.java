package io.gameharness.survival;

import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import com.sun.jna.platform.unix.X11;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeX11;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

/**
 * On an accelerated Zink context backed by Xvfb a buffer swap can stall
 * the next GL upload for a whole frame. Copy the completed back buffer to
 * the same GLFW window. Both live viewers and the recorder still see X11,
 * including the cursor. Only the owning render thread touches these buffers.
 */
public final class X11Present {
    private static final int WIDTH = 1280, HEIGHT = 720, ROW = WIDTH * 4;
    private static final long EGL_PRESENT_INTERVAL_NS = 16_000_000L;
    private static boolean enabled = Boolean.getBoolean("gh.agent.x11Present")
        && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private static X11Present active;
    private long lastPresentNs;

    private final X11.Display display = new X11.Display();
    private final long handle;
    private final X11.Window window;
    private final X11.GC gc;
    private final X11.Pixmap stage;
    private final X11.XImage image;
    private final ByteBuffer pixels = ByteBuffer.allocateDirect(ROW * HEIGHT);
    private final ByteBuffer topDown;
    private final int[] width = new int[1], height = new int[1];

    private X11Present(long handle) {
        this.handle = handle;
        long x = GLFWNativeX11.glfwGetX11Display();
        long id = GLFWNativeX11.glfwGetX11Window(handle);
        if (x == 0 || id == 0) throw new IllegalStateException("No private X11 window");
        display.setPointer(new Pointer(x));
        window = new X11.Window(id);
        X11 api = X11.INSTANCE;
        var attributes = new X11.XWindowAttributes();
        if (api.XGetWindowAttributes(display, window, attributes) == 0 || attributes.depth != 24
                || attributes.width != WIDTH || attributes.height != HEIGHT)
            throw new IllegalStateException("Unexpected private display geometry");
        // XDestroyImage owns the C allocation once XCreateImage succeeds.
        var data = new Pointer(Native.malloc(ROW * HEIGHT));
        if (Pointer.nativeValue(data) == 0) throw new IllegalStateException("No display buffer");
        image = api.XCreateImage(display, attributes.visual, 24, X11.ZPixmap, 0, data, WIDTH, HEIGHT, 32, ROW);
        if (image == null) {
            Native.free(Pointer.nativeValue(data));
            throw new IllegalStateException("Could not allocate XImage");
        }
        topDown = data.getByteBuffer(0, ROW * HEIGHT);
        stage = api.XCreatePixmap(display, window, WIDTH, HEIGHT, 24);
        gc = api.XCreateGC(display, window, new NativeLong(0), null);
    }

    public static boolean present(long handle) {
        if (!enabled) return false;
        boolean egl = EglDeviceContext.isActive();
        try {
            if (active == null) active = new X11Present(handle);
            if (active.handle != handle) return egl;
            if (egl) {
                long now = System.nanoTime();
                if (now - active.lastPresentNs < EGL_PRESENT_INTERVAL_NS) {
                    GL11.glFlush();
                    return true;
                }
                if (active.copy(true)) {
                    active.lastPresentNs = now;
                } else {
                    GL11.glFlush();
                }
                return true;
            }
            return active.copy(false);
        } catch (RuntimeException | LinkageError unavailable) {
            System.err.println("Private X11 copy unavailable, using GLFW");
            enabled = false;
            return egl;
        }
    }

    private boolean copy(boolean egl) {
        GLFW.glfwGetFramebufferSize(handle, width, height);
        int expectedRead = egl ? GL11.GL_FRONT : GL11.GL_BACK;
        if (width[0] != WIDTH || height[0] != HEIGHT
                || GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING) != 0
                || GL11.glGetInteger(GL11.GL_READ_BUFFER) != expectedRead
                || GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING) != 0
                || GL11.glGetInteger(GL11.GL_PACK_ROW_LENGTH) != 0
                || GL11.glGetInteger(GL11.GL_PACK_SKIP_ROWS) != 0
                || GL11.glGetInteger(GL11.GL_PACK_SKIP_PIXELS) != 0) return false;
        GL11.glReadPixels(0, 0, WIDTH, HEIGHT, GL12.GL_BGRA, GL11.GL_UNSIGNED_BYTE, pixels);
        flipRows(pixels, topDown, ROW, HEIGHT);
        // A large XPutImage spans multiple requests. Display it in one
        // operation so a concurrent recorder cannot see half a turn.
        X11 api = X11.INSTANCE;
        api.XPutImage(display, stage, gc, image, 0, 0, 0, 0, WIDTH, HEIGHT);
        api.XCopyArea(display, stage, window, gc, 0, 0, WIDTH, HEIGHT, 0, 0);
        api.XFlush(display);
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
        X11 api = X11.INSTANCE;
        api.XFreeGC(owner.display, owner.gc);
        api.XFreePixmap(owner.display, owner.stage);
        api.XDestroyImage(owner.image);
    }
}
