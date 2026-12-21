package io.gameharness.survival.mixin;

import io.gameharness.survival.MacCapture;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MinecraftClient.class)
abstract class PrivateClientMixin {
    // The hidden client receives only the agent's synthetic input.
    @Inject(method = "isWindowFocused", at = @At("HEAD"), cancellable = true)
    private void agentFocus(CallbackInfoReturnable<Boolean> ci) {
        if (MacCapture.enabled()) ci.setReturnValue(true);
    }

    @Inject(method = "render", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gl/Framebuffer;endWrite()V", shift = At.Shift.AFTER))
    private void exportFrame(CallbackInfo ci) {
        if (!MacCapture.enabled()) return;
        var framebuffer = MinecraftClient.getInstance().getFramebuffer();
        MacCapture.capture(framebuffer.getColorAttachment(), framebuffer.textureWidth, framebuffer.textureHeight);
    }
}
