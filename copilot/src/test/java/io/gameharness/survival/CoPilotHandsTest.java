package io.gameharness.survival;

import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFW;

import static org.junit.jupiter.api.Assertions.*;

final class CoPilotHandsTest {
    @Test
    void sharedHandsCannotOpenCloseOrNumberSwapWithKeyboardInput() throws Exception {
        // A null client would fail immediately if the shared implementation reached its keyboard path.
        var hands = new GuiHands(null);
        Method input = GuiHands.class.getDeclaredMethod("sendKey", int.class);
        input.setAccessible(true);
        for (int key : new int[]{GLFW.GLFW_KEY_E, GLFW.GLFW_KEY_ESCAPE, GLFW.GLFW_KEY_1, GLFW.GLFW_KEY_LEFT_SHIFT})
            assertDoesNotThrow(() -> input.invoke(hands, key));
    }

    @Test
    void unregisteredHandsCannotAcquireInputThroughTheMouseAdapter() {
        assertTrue(CoPilotGui.intercept(new Object(), null, null, 0, 0));
    }
}
