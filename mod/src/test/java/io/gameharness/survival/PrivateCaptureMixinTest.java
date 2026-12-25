package io.gameharness.survival;

import java.util.Arrays;
import java.nio.ByteBuffer;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.util.Window;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PrivateCaptureMixinTest {
    @Test
    void fabricAppliesTheCaptureHooksWithoutOpeningAGameWindow() {
        assertFalse(MacCapture.enabled());
        assertHook(Window.class, "privateWindow");
        assertHook(Window.class, "closePresenter");
        assertHook(Window.class, "makePrivateContextCurrent");
        assertHook(Window.class, "setPrivateSwapInterval");
        assertHook(RenderSystem.class, "presentWindow");
        assertHook(Window.class, "privateRenderSize");
        assertHook(MinecraftClient.class, "exportFrame");
        assertHook(MinecraftClient.class, "agentFocus");
        assertHook(InputUtil.class, "leaveSystemCursorAlone");
        assertFalse(EglDeviceContext.isActive());
        assertTrue(EglDeviceContext.isSoftwareRenderer("llvmpipe (LLVM 22.1.8, 256 bits)"));
        assertTrue(EglDeviceContext.isSoftwareRenderer(null));
        assertFalse(EglDeviceContext.isSoftwareRenderer("AMD Radeon Graphics (radeonsi, renoir, ACO)"));
    }

    @Test void aWindowCopyPreservesPixelsAndReusesBothBuffers() {
        assertFalse(X11Present.present(0), "the ordinary JVM does not touch an X11 window");
        var pixels = ByteBuffer.allocateDirect(24);
        var out = ByteBuffer.allocateDirect(24);
        for (int frame = 0; frame < 3; frame++) {
            for (int b = 0; b < 24; b++) pixels.put(b, (byte) (b + frame));
            X11Present.flipRows(pixels, out, 8, 3);
            for (int b = 0; b < 24; b++) assertEquals(frame + 8 * (2 - b / 8) + b % 8, out.get(b));
            assertEquals(0, out.position());
            assertEquals(0, pixels.position());
        }
    }

    private static void assertHook(Class<?> target, String handler) {
        assertTrue(Arrays.stream(target.getDeclaredMethods()).anyMatch(method -> method.getName().endsWith("$" + handler)),
                () -> "Missing capture hook " + handler + " on " + target.getSimpleName());
    }
}
