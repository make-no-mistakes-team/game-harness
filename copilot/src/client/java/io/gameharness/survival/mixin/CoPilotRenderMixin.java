package io.gameharness.survival.mixin;

import io.gameharness.survival.CoPilotClient;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class CoPilotRenderMixin {
    @Inject(method = "renderWorld", at = @At("HEAD"))
    private void beforeCamera(CallbackInfo ci) {
        CoPilotClient.renderFrame();
    }
}
