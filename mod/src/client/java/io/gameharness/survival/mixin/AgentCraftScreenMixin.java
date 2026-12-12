package io.gameharness.survival.mixin;

import io.gameharness.survival.AgentCraftClick;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.util.InputUtil;
import net.minecraft.screen.AbstractCraftingScreenHandler;
import net.minecraft.screen.slot.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_LEFT;

@Mixin(HandledScreen.class)
abstract class AgentCraftScreenMixin implements AgentCraftClick {
    @Unique private boolean agent$craftShift;
    @Unique private boolean agent$craftShiftPolled;

    @Override
    public final boolean agent$shiftClick(Slot slot, double x, double y) {
        var client = MinecraftClient.getInstance();
        var screen = (HandledScreen<?>) (Object) this;
        if (agent$craftShift || !client.isOnThread() || client.currentScreen != screen
                || !client.isWindowFocused() || client.getOverlay() != null || client.player == null
                || !(screen instanceof InventoryScreen || screen instanceof CraftingScreen)
                || !(screen.getScreenHandler() instanceof AbstractCraftingScreenHandler handler)
                || client.player.currentScreenHandler != handler
                || (slot != handler.getOutputSlot() && !handler.getInputSlots().contains(slot))
                || ((AgentHandledScreenAccess) screen).agent$slotAt(x, y) != slot
                || !handler.getCursorStack().isEmpty() || !slot.hasStack() || !slot.isEnabled()) return false;
        agent$craftShift = true;
        agent$craftShiftPolled = false;
        try {
            return screen.mouseClicked(x, y, GLFW_MOUSE_BUTTON_LEFT) && agent$craftShiftPolled;
        } finally {
            agent$craftShift = false;
            agent$craftShiftPolled = false;
            screen.mouseReleased(x, y, GLFW_MOUSE_BUTTON_LEFT);
        }
    }

    @Redirect(method = "mouseClicked", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/util/InputUtil;isKeyPressed(JI)Z"))
    private boolean agent$checkCraftShift(long window, int key) {
        if (agent$craftShift && key == InputUtil.GLFW_KEY_LEFT_SHIFT) {
            var client = MinecraftClient.getInstance();
            if (client.isOnThread() && client.currentScreen == (Object) this
                    && window == client.getWindow().getHandle()) {
                agent$craftShiftPolled = true;
                return true;
            }
        }
        return InputUtil.isKeyPressed(window, key);
    }
}
