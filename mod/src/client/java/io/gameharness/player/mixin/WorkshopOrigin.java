package io.gameharness.player.mixin;

import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.screen.slot.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** A recipe book or a resize can shift a live grid off center. */
@Mixin(HandledScreen.class)
public interface WorkshopOrigin {
    @Accessor("x") int gameharness$left();
    @Accessor("y") int gameharness$top();
    @Invoker("getSlotAt") Slot gameharness$slotAt(double x, double y);
}
