package io.gameharness.survival.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "io.gameharness.survival.GuiHands", remap = false)
abstract class CoPilotHandsMixin {
    // Even the shared crafter's error recovery must leave opening and closing menus to the captain.
    @Inject(method = "sendKey", at = @At("HEAD"), cancellable = true)
    private void leaveKeyboardToPlayer(int key, CallbackInfo ci) {
        ci.cancel();
    }
}
