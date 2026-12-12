package io.gameharness.survival;

import net.minecraft.screen.slot.Slot;

/** One scoped vanilla Shift click on a visible crafting grid or result slot. */
public interface AgentCraftClick {
    boolean agent$shiftClick(Slot slot, double x, double y);
}
