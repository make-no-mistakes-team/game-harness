package io.gameharness.survival.mixin;

import io.gameharness.survival.AgentPlayerInventorySync;
import java.util.List;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ScreenHandler.class)
abstract class AgentPlayerInventorySyncMixin implements AgentPlayerInventorySync {
    @Unique private boolean agent$inventorySynced;

    @Override public boolean agent$inventorySynced() { return agent$inventorySynced; }

    @Inject(method = "updateSlotStacks", at = @At("RETURN"))
    private void agent$initialInventory(int revision, List<ItemStack> contents, ItemStack cursor, CallbackInfo ci) {
        if ((Object) this instanceof PlayerScreenHandler) agent$inventorySynced = true;
    }
}
