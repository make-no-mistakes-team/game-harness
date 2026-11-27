package io.gameharness.bedwars.mixin;

import io.gameharness.bedwars.BedWarsServer;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.ActionResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockItem.class)
public abstract class BedWarsPlacementMixin {
    @Inject(method = "place(Lnet/minecraft/item/ItemPlacementContext;)Lnet/minecraft/util/ActionResult;",
        at = @At("RETURN"))
    private void placementReceipt(ItemPlacementContext context, CallbackInfoReturnable<ActionResult> ci) {
        if (ci.getReturnValue().isAccepted() && context.getPlayer() instanceof ServerPlayerEntity player)
            BedWarsServer.placed(player, context.getBlockPos());
    }
}
