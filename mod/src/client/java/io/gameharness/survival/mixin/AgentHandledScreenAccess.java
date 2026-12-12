package io.gameharness.survival.mixin;

import java.util.Set;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.screen.slot.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Geometry of the same slots that vanilla renders and hit-tests under the pointer. */
@Mixin(HandledScreen.class)
public interface AgentHandledScreenAccess {
    @Accessor("x") int agent$x();
    @Accessor("y") int agent$y();
    @Accessor("cursorDragging") boolean agent$cursorDragging();
    @Accessor("cursorDragging") void agent$setCursorDragging(boolean dragging);
    @Accessor("cancelNextRelease") void agent$setCancelNextRelease(boolean cancel);
    @Accessor("cursorDragSlots") Set<Slot> agent$cursorDragSlots();
    @Invoker("getSlotAt") Slot agent$slotAt(double x, double y);
}
