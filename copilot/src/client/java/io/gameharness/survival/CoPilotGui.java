package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.Slot;
import io.gameharness.survival.mixin.AgentHandledScreenAccess;

/** Adapts the shared hands to ordinary mouse gestures without modifier or number keys. */
public final class CoPilotGui {
    private static final Map<Object, CoPilotGui> OWNERS = new IdentityHashMap<>();
    private final MinecraftClient client;
    private final AgentGuiPointer pointer = new AgentGuiPointer();
    private final ArrayDeque<Click> clicks = new ArrayDeque<>();
    private HandledScreen<?> screen;
    private boolean stowing;
    private boolean awaitingEquip;
    private Slot equipSource, equipTarget;
    private ItemStack equipHeld, equipReplaced;
    private long waitUntil;
    private String failure;
    private record Click(Slot slot, ItemStack before, ItemStack cursor) {}

    CoPilotGui(MinecraftClient client, GuiHands hands) { this.client = client; OWNERS.put(hands, this); }
    void close(GuiHands hands) { clear(); OWNERS.remove(hands); }
    boolean pending() { return stowing || awaitingEquip || !clicks.isEmpty(); }
    String failure() { return failure; }
    void clear() {
        clicks.clear(); stowing = awaitingEquip = false; screen = null; pointer.reset(); failure = null;
        equipSource = equipTarget = null; equipHeld = equipReplaced = null;
    }

    public static boolean intercept(Object owner, HandledScreen<?> screen, Object raw, double x, double y) {
        CoPilotGui self = OWNERS.get(owner);
        if (self == null) return true; // An unregistered shared controller has no input authority here.
        if (Screen.hasShiftDown()) {
            self.failure = "blocked_human_modifier";
            return true;
        }
        GuiHands.GuiAction action = (GuiHands.GuiAction) raw;
        if (action.kind() == GuiHands.ClickKind.LEFT || action.kind() == GuiHands.ClickKind.RIGHT) return false;
        if (action.kind() != GuiHands.ClickKind.SHIFT_RESULT) {
            self.failure = "blocked_keyboard_gesture";
            return true;
        }
        if (!screen.getScreenHandler().getCursorStack().isEmpty()) {
            self.failure = "blocked_cursor";
            return true;
        }
        self.screen = screen;
        boolean accepted = screen.mouseClicked(x, y, 0);
        screen.mouseReleased(x, y, 0);
        if (!accepted || screen.getScreenHandler().getCursorStack().isEmpty()) self.failure = "blocked_unconfirmed";
        else {
            self.stowing = true;
            self.waitUntil = System.nanoTime() + 120_000_000L;
            self.pointer.reset();
        }
        return true;
    }

    boolean equip(HandledScreen<?> opened, String item) {
        clear();
        screen = opened;
        var player = client.player;
        Slot source = null, target = null;
        for (Slot slot : opened.getScreenHandler().slots) {
            if (slot.inventory != player.getInventory() || !slot.isEnabled()) continue;
            if (slot.getIndex() >= 0 && slot.getIndex() < 9 && slot.canTakeItems(player)) {
                if (target == null || !slot.hasStack()) target = slot;
            }
            if (slot.getIndex() >= 9 && slot.getIndex() < 36 && slot.hasStack()
                    && net.minecraft.registry.Registries.ITEM.getId(slot.getStack().getItem()).getPath().equals(item)) source = slot;
        }
        if (source == null || target == null || !target.canInsert(source.getStack())
                || !source.canTakeItems(player) || target.hasStack() && !source.canInsert(target.getStack())) return false;
        ItemStack held = source.getStack().copy(), replaced = target.getStack().copy();
        equipSource = source; equipTarget = target; equipHeld = held.copy(); equipReplaced = replaced.copy();
        clicks.add(new Click(source, held.copy(), ItemStack.EMPTY));
        clicks.add(new Click(target, replaced.copy(), held.copy()));
        if (!replaced.isEmpty()) clicks.add(new Click(source, ItemStack.EMPTY, replaced));
        return true;
    }

    void frame() {
        if (!pending() || failure != null) return;
        if (client.currentScreen != screen || client.player == null || client.player.currentScreenHandler != screen.getScreenHandler()) {
            fail("blocked_screen_changed"); return;
        }
        if (!client.isWindowFocused() || client.getOverlay() != null || Screen.hasShiftDown()) return;
        long now = System.nanoTime();
        if (now < waitUntil) return;
        var handler = screen.getScreenHandler();
        if (awaitingEquip) {
            awaitingEquip = false;
            if (!handler.getCursorStack().isEmpty() || !ItemStack.areEqual(equipSource.getStack(), equipReplaced)
                    || !ItemStack.areEqual(equipTarget.getStack(), equipHeld)) fail("blocked_unconfirmed");
            return;
        }
        if (clicks.isEmpty() && stowing) {
            ItemStack held = handler.getCursorStack();
            if (held.isEmpty()) { stowing = false; return; }
            Slot target = stowTarget(handler.slots, client.player.getInventory(), held);
            if (target == null) { fail("blocked_inventory"); return; }
            clicks.add(new Click(target, target.getStack().copy(), held.copy()));
        }
        Click action = clicks.peek();
        if (action == null) return;
        if (!ItemStack.areEqual(action.before(), action.slot().getStack())
                || !ItemStack.areEqual(action.cursor(), handler.getCursorStack())) { fail("blocked_inventory_changed"); return; }
        var access = (AgentHandledScreenAccess) screen;
        var window = client.getWindow();
        double sx = (double) window.getWidth() / window.getScaledWidth();
        double sy = (double) window.getHeight() / window.getScaledHeight();
        double x = access.agent$x() + action.slot().x, y = access.agent$y() + action.slot().y;
        if (!pointer.matches(x, y, 16, 16, sx, sy)) pointer.plan(now, client.mouse.getX()/sx, client.mouse.getY()/sy,
            x, y, 16, 16, sx, sy, false, 0, 0, x+8, y+8);
        pointer.advance(now);
        pointer.observe(now, pointer.x, pointer.y);
        CoPilotMouse.of(client).copilot$pointAt(pointer.x, pointer.y);
        if (!pointer.settled) return;
        if (!client.isWindowFocused() || client.getOverlay() != null || net.minecraft.client.gui.screen.Screen.hasShiftDown()
                || access.agent$cursorDragging() || access.agent$slotAt(pointer.x, pointer.y) != action.slot()) return;
        boolean accepted = screen.mouseClicked(pointer.x, pointer.y, 0);
        screen.mouseReleased(pointer.x, pointer.y, 0);
        if (!accepted) { fail("blocked_click"); return; }
        clicks.remove();
        pointer.reset();
        waitUntil = now + 140_000_000L;
        if (clicks.isEmpty() && equipSource != null) awaitingEquip = true;
    }

    private void fail(String reason) { failure = reason; clicks.clear(); stowing = awaitingEquip = false; }

    /** Keep an existing stack together, and leave usable products ready for the human's next action. */
    static Slot stowTarget(List<Slot> slots, PlayerInventory inventory, ItemStack held) {
        boolean usable = held.getItem() instanceof BlockItem || held.isDamageable()
            || Motor.foodScore(held, false) > 0 || held.isOf(Items.BUCKET) || held.isOf(Items.WATER_BUCKET)
            || held.isOf(Items.LAVA_BUCKET) || held.isOf(Items.ENDER_PEARL) || held.isOf(Items.ENDER_EYE);
        Slot best = null;
        int bestRank = Integer.MAX_VALUE;
        for (Slot slot : slots) {
            if (slot.inventory != inventory || slot.getIndex() < 0 || slot.getIndex() >= 36
                    || !slot.isEnabled() || !slot.canInsert(held)) continue;
            boolean merge = slot.hasStack();
            if (merge && (!ItemStack.areItemsAndComponentsEqual(slot.getStack(), held)
                    || slot.getStack().getCount() + held.getCount() > slot.getMaxItemCount(held))) continue;
            if (!merge && held.getCount() > slot.getMaxItemCount(held)) continue;
            boolean hotbar = slot.getIndex() < 9;
            int rank = merge ? (hotbar ? 0 : 1) : hotbar == usable ? 2 : 3;
            if (rank < bestRank || rank == bestRank && slot.getIndex() < best.getIndex()) {
                best = slot;
                bestRank = rank;
            }
        }
        return best;
    }
}
