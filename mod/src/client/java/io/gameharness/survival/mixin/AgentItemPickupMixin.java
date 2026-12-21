package io.gameharness.survival.mixin;

import io.gameharness.survival.PlayerPickup;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.network.packet.s2c.play.ItemPickupAnimationS2CPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPlayNetworkHandler.class)
abstract class AgentItemPickupMixin implements PlayerPickup.Source {
    @Unique private PlayerPickup agent$observation;

    @Override public PlayerPickup agent$pickup() {
        if (agent$observation == null) agent$observation = new PlayerPickup();
        return agent$observation;
    }

    @Inject(method = "onItemPickupAnimation", at = @At("RETURN"))
    private void agent$observePickup(ItemPickupAnimationS2CPacket packet, CallbackInfo ci) {
        if (agent$observation != null) agent$observation.animated(
            packet.getEntityId(), packet.getCollectorEntityId(), packet.getStackAmount());
    }
}
