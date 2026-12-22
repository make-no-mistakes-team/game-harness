package io.gameharness.player.mixin;

import net.minecraft.client.Mouse;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Update only the game's logical cursor. Never warp a system pointer. */
@Mixin(Mouse.class)
public interface WorkshopPointer {
    @Invoker("onCursorPos") void gameharness$moveCursor(long window, double x, double y);
}
