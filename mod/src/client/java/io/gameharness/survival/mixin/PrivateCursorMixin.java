package io.gameharness.survival.mixin;

import io.gameharness.survival.MacCapture;
import net.minecraft.client.util.InputUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(InputUtil.class)
abstract class PrivateCursorMixin {
    @Inject(method = "setCursorParameters", at = @At("HEAD"), cancellable = true)
    private static void leaveSystemCursorAlone(CallbackInfo ci) {
        if (MacCapture.enabled()) ci.cancel();
    }
}
