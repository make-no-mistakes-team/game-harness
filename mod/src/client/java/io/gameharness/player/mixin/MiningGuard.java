package io.gameharness.player.mixin;

import io.gameharness.player.Motion;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Vanilla refreshes the crosshair after the opening tick callback.
 * Never redirect a held stroke onto a newly observed block. */
@Mixin(MinecraftClient.class)
abstract class MiningGuard {
    @ModifyVariable(method="handleBlockBreaking", at=@At("HEAD"), argsOnly=true)
    private boolean guardTarget(boolean pressed) {
        return Motion.permitMining((MinecraftClient)(Object)this,pressed);
    }
}
