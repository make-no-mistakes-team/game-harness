package io.gameharness.survival.mixin;

import io.gameharness.survival.CoPilotClient;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(MinecraftClient.class)
abstract class CoPilotMiningMixin {
    // Contribute one frame of mining only on the intended live hit. Never latch a key.
    @ModifyVariable(method = "handleBlockBreaking", at = @At("HEAD"), argsOnly = true)
    private boolean holdForTarget(boolean pressed) {
        return pressed || CoPilotClient.miningTargetUnderCursor();
    }
}
