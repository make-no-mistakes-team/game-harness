package io.gameharness.survival.mixin;

import io.gameharness.survival.CoPilotMouse;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "io.gameharness.survival.GuiHands", remap = false)
abstract class CoPilotHandsMixin {
    // Keep GuiHands' gesture and slot checks, but move only the in-game pointer.
    @Inject(method = "movePointerTo", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/glfw/GLFW;glfwSetCursorPos(JDD)V", remap = false), cancellable = true)
    private void moveInGame(double x, double y, CallbackInfo ci) {
        CoPilotMouse.of(MinecraftClient.getInstance()).copilot$pointAt(x, y);
        ci.cancel();
    }

    // Even the shared crafter's error recovery must leave opening and closing menus to the captain.
    @Inject(method = "sendKey", at = @At("HEAD"), cancellable = true)
    private void leaveKeyboardToPlayer(int key, CallbackInfo ci) {
        ci.cancel();
    }
}
