package io.gameharness.survival;

import net.minecraft.client.option.KeyBinding;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFW;

import static org.junit.jupiter.api.Assertions.*;

final class CoPilotInputTest {
    @Test
    void keyboardRepeatCannotToggleThePartnerOffAndOn() {
        var controller = new CoPilotClient();
        var key = new KeyBinding("test.copilot.toggle", GLFW.GLFW_KEY_K, KeyBinding.GAMEPLAY_CATEGORY);
        key.setPressed(true);
        KeyBinding.onKeyPressed(key.getDefaultKey());
        assertTrue(controller.togglePressed(key));
        for (int i = 0; i < 10; i++) {
            KeyBinding.onKeyPressed(key.getDefaultKey());
            assertFalse(controller.togglePressed(key));
        }
        KeyBinding.onKeyPressed(key.getDefaultKey());
        key.setPressed(false);
        assertFalse(controller.togglePressed(key));
        assertFalse(controller.togglePressed(key));

        // A fresh tap can start and finish between two ticks.
        KeyBinding.onKeyPressed(key.getDefaultKey());
        assertTrue(controller.togglePressed(key));
        assertFalse(controller.togglePressed(key));
    }
}
