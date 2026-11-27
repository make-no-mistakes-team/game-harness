package io.gameharness.bedwars.mixin;

import io.gameharness.bedwars.BedWarsClient;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class BedWarsRenderMixin {
    @Inject(method = "renderWorld", at = @At("HEAD"))
    private void steer(CallbackInfo ci) { BedWarsClient.steerFrame(); }

    @Inject(method = "render", at = @At("TAIL"))
    private void capture(CallbackInfo ci) { BedWarsClient.captureFrame(); }
}
