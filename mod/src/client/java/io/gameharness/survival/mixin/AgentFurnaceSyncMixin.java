package io.gameharness.survival.mixin;

import io.gameharness.survival.AgentFurnaceSync;
import java.util.List;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.FurnaceScreenHandler;
import net.minecraft.screen.ScreenHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ScreenHandler.class)
abstract class AgentFurnaceSyncMixin implements AgentFurnaceSync {
    @Unique private boolean agent$furnaceContentsSynced;
    @Unique private int agent$burnTicks;
    @Unique private int agent$cookTicks;
    @Unique private int agent$recipeTicks;

    @Override
    public boolean agent$furnaceContentsSynced() { return agent$furnaceContentsSynced; }

    @Override
    public int agent$furnaceBurnTicks() { return agent$burnTicks; }

    @Override
    public int agent$furnaceCookTicks() { return agent$cookTicks; }

    @Override
    public int agent$furnaceRecipeTicks() { return agent$recipeTicks; }

    @Inject(method = "updateSlotStacks", at = @At("RETURN"))
    private void agent$furnaceContents(int revision, List<ItemStack> contents, ItemStack cursor, CallbackInfo callback) {
        if ((Object) this instanceof FurnaceScreenHandler) agent$furnaceContentsSynced = true;
    }

    // Same four vanilla screen properties as the flame and progress bars. Keep the ticks
    // rather than rounding their displayed fractions, especially for the last item.
    @Inject(method = "setProperty", at = @At("RETURN"))
    private void agent$furnaceProperty(int id, int value, CallbackInfo callback) {
        if (!((Object) this instanceof FurnaceScreenHandler)) return;
        switch (id) {
            case 0 -> agent$burnTicks = value;
            case 2 -> agent$cookTicks = value;
            case 3 -> agent$recipeTicks = value;
        }
    }
}
