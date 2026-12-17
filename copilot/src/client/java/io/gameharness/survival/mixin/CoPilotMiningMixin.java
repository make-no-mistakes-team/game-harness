package io.gameharness.survival.mixin;

import io.gameharness.survival.CoPilotClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(MinecraftClient.class)
abstract class CoPilotMiningMixin {
    @Redirect(method = "handleInputEvents", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/option/KeyBinding;isPressed()Z"))
    private boolean copilot$holdUse(KeyBinding binding) {
        return binding.isPressed() || binding == MinecraftClient.getInstance().options.useKey && CoPilotClient.holdingUse();
    }

    // Contribute one frame of mining only on the intended live hit. Never latch a key.
    @ModifyVariable(method = "handleBlockBreaking", at = @At("HEAD"), argsOnly = true)
    private boolean holdForTarget(boolean pressed) {
        return pressed || CoPilotClient.miningTargetUnderCursor();
    }
}
