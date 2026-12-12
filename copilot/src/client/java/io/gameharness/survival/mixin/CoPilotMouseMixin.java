package io.gameharness.survival.mixin;

import io.gameharness.survival.CoPilotMouse;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.Mouse;
import net.minecraft.client.input.Scroller;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.util.math.Smoother;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Mouse.class)
abstract class CoPilotMouseMixin implements CoPilotMouse {
    @Shadow @Final private MinecraftClient client;
    @Shadow @Final private Smoother cursorXSmoother;
    @Shadow @Final private Smoother cursorYSmoother;
    @Shadow @Final private Scroller scroller;
    @Shadow private boolean leftButtonClicked;
    @Shadow private boolean middleButtonClicked;
    @Shadow private boolean rightButtonClicked;
    @Shadow private int activeButton;
    @Shadow private int controlLeftClicks;
    @Shadow private int field_1796; // Vanilla's touchscreen press counter
    @Shadow private boolean cursorLocked;
    @Shadow private double cursorDeltaX;
    @Shadow private double cursorDeltaY;
    @Shadow private double x;
    @Shadow private double y;
    @Unique private boolean copilot$owned;
    @Unique private int copilot$held;

    @Override
    public void copilot$changeOwner(boolean agent) {
        if (copilot$owned == agent) return;
        copilot$owned = agent;
        cursorDeltaX = cursorDeltaY = 0;
        cursorXSmoother.clear();
        cursorYSmoother.clear();
        scroller.update(0, 0);
        activeButton = -1;
        controlLeftClicks = field_1796 = 0;
        leftButtonClicked = middleButtonClicked = rightButtonClicked = false;

        for (KeyBinding binding : client.options.allKeys) {
            if (KeyBindingHelper.getBoundKeyOf(binding).getCategory() != InputUtil.Type.MOUSE) continue;
            binding.setPressed(false);
            while (binding.wasPressed()) { /* discard queued clicks from the previous owner */ }
        }

        long window = client.getWindow().getHandle();
        if (!cursorLocked) {
            GLFW.glfwSetInputMode(window, GLFW.GLFW_CURSOR, agent ? GLFW.GLFW_CURSOR_HIDDEN : GLFW.GLFW_CURSOR_NORMAL);
        }
        // A held physical button must not release into a different screen after handoff.
        copilot$held = 0;
        for (int button = 0; button <= GLFW.GLFW_MOUSE_BUTTON_LAST; button++) {
            if (GLFW.glfwGetMouseButton(window, button) == GLFW.GLFW_PRESS) copilot$held |= 1 << button;
        }
        if (!agent) {
            // Rebase relative look on the real pointer, not on the last crafting slot.
            double[] px = new double[1], py = new double[1];
            GLFW.glfwGetCursorPos(window, px, py);
            x = px[0];
            y = py[0];
        }
    }

    @Inject(method = "onMouseButton", at = @At("HEAD"), cancellable = true)
    private void copilot$button(long window, int button, int action, int modifiers, CallbackInfo ci) {
        int mask = 1 << button;
        if (copilot$owned || action == GLFW.GLFW_RELEASE && (copilot$held & mask) != 0) ci.cancel();
        copilot$held &= ~mask;
    }

    @Inject(method = {"onCursorPos", "onMouseScroll"}, at = @At("HEAD"), cancellable = true)
    private void copilot$motion(long window, double horizontal, double vertical, CallbackInfo ci) {
        if (copilot$owned) ci.cancel();
    }

    @Inject(method = "unlockCursor", at = @At("RETURN"))
    private void copilot$hidePhysicalPointer(CallbackInfo ci) {
        if (copilot$owned) {
            GLFW.glfwSetInputMode(client.getWindow().getHandle(), GLFW.GLFW_CURSOR, GLFW.GLFW_CURSOR_HIDDEN);
        }
    }

    @Override
    public void copilot$pointAt(double guiX, double guiY) {
        if (!copilot$owned || client.currentScreen == null) return;
        var window = client.getWindow();
        x = guiX * window.getWidth() / window.getScaledWidth();
        y = guiY * window.getHeight() / window.getScaledHeight();
    }
}
