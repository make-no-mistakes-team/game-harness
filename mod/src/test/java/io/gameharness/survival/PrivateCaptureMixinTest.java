package io.gameharness.survival;

import java.util.Arrays;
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
        assertHook(Window.class, "privateRenderSize");
        assertHook(MinecraftClient.class, "exportFrame");
        assertHook(MinecraftClient.class, "agentFocus");
        assertHook(InputUtil.class, "leaveSystemCursorAlone");
    }

    private static void assertHook(Class<?> target, String handler) {
        assertTrue(Arrays.stream(target.getDeclaredMethods()).anyMatch(method -> method.getName().endsWith("$" + handler)),
                () -> "Missing capture hook " + handler + " on " + target.getSimpleName());
    }
}
