package io.gameharness.survival.mixin;

import io.gameharness.survival.AgentClient;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Vanilla has refreshed the crosshair and sampled the held key. A false input cancels cracking. */
@Mixin(MinecraftClient.class)
abstract class AgentHeldMiningMixin {
    @ModifyVariable(method = "handleBlockBreaking(Z)V", at = @At("HEAD"), argsOnly = true, index = 1)
    private boolean agent$checkHeldAttack(boolean pressed) {
        return AgentClient.allowHeldMining(pressed);
    }
}
