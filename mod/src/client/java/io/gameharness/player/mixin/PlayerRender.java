package io.gameharness.player.mixin;

import io.gameharness.player.PlayerClient;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class PlayerRender {
    @Inject(method="render",at=@At("HEAD"))
    private void playerFrame(CallbackInfo ci) { PlayerClient.render(); }
}
