package io.gameharness.survival;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.input.Scroller;

/** Use vanilla scroll selection. Never synthesize a numbered key or change a container slot. */
final class CoPilotWheel {
    private CoPilotWheel() {}

    static boolean select(MinecraftClient client, int slot) {
        if (slot < 0 || slot > 8 || client.player == null || client.currentScreen != null || client.isPaused()
                || !client.isWindowFocused() || client.player.isUsingItem()) return false;
        var pack = client.player.getInventory();
        if (pack.selectedSlot == slot) return true;
        int direction = Math.floorMod(slot - pack.selectedSlot, 9) <= 4 ? -1 : 1;
        pack.selectedSlot = Scroller.scrollCycling(direction, pack.selectedSlot, 9);
        return false; // let vanilla synchronize before interacting
    }
}
