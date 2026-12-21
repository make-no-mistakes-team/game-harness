package io.gameharness.survival;

import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.FurnaceScreenHandler;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;

/** Plans one transfer at a time from the open vanilla screen. Never edits the stacks it reads. */
final class CampTransfer {
    record Move(Slot source, Slot destination, ItemStack stack, int amount, int carriedBefore, int storedBefore) {
        boolean quickMove() { return destination == null; }
        GuiHands.GuiAction quickAction() {
            return new GuiHands.GuiAction(source, GuiHands.ClickKind.SHIFT_RESULT, stack, ItemStack.EMPTY);
        }
    }

    final ScreenHandler handler;
    final GuiHands.CacheMode mode;
    private final int containerSize;
    private final boolean deposit;
    private int moved;
    private final Map<String, Integer> received = new LinkedHashMap<>();
    private boolean full;
    private final FurnaceBatch.Output furnaceOutput;
    private final Item outputItem;
    private Move pending;

    CampTransfer(GenericContainerScreenHandler chest, GuiHands.CacheMode mode) {
        handler = chest;
        containerSize = chest.getRows() * 9;
        this.mode = mode;
        deposit = mode == GuiHands.CacheMode.DEPOSIT;
        furnaceOutput = null;
        outputItem = null;
    }

    CampTransfer(FurnaceScreenHandler furnace, FurnaceBatch.Output output) {
        handler = furnace;
        containerSize = 3;
        mode = GuiHands.CacheMode.PACK_ALL;
        deposit = false;
        furnaceOutput = output;
        outputItem = furnace.getSlot(2).getStack().getItem();
    }

    boolean synced() {
        // A newly constructed chest handler contains placeholder empty slots until the initial
        // inventory packet supplies its first revision. Elapsed ticks alone are not evidence.
        return handler instanceof FurnaceScreenHandler furnace
            ? ((AgentFurnaceSync) furnace).agent$furnaceContentsSynced() : handler.getRevision() != 0;
    }

    boolean confirm() {
        if (!handler.getCursorStack().isEmpty()) return false;
        if (furnaceOutput != null && handler.getSlot(2).hasStack()
                && !handler.getSlot(2).getStack().isOf(outputItem)) return false;
        if (pending == null) return true;
        int change = deposit ? -pending.amount : pending.amount;
        if (count(true, pending.stack) != pending.carriedBefore + change
                || count(false, pending.stack) != pending.storedBefore - change) return false;
        // Record only the result slot, not returned raw input or spare fuel
        // (which can even be the same item as the result, e.g. charcoal).
        if (furnaceOutput != null && !furnaceOutput.confirmMove(pending.source.id, pending.amount)) return false;
        if (!deposit && handler instanceof GenericContainerScreenHandler)
            received.merge(id(pending.stack), pending.amount, Integer::sum);
        moved += pending.amount;
        pending = null;
        return true;
    }

    Map<String, Integer> received() { return Map.copyOf(received); }

    private int count(boolean carried, ItemStack match) {
        int total = 0;
        int end = carried ? handler.slots.size() : containerSize;
        for (int i = carried ? containerSize : 0; i < end; i++) {
            ItemStack stack = handler.getSlot(i).getStack();
            if (ItemStack.areItemsAndComponentsEqual(stack, match)) total += stack.getCount();
        }
        return total;
    }

    private static String id(ItemStack stack) {
        return Registries.ITEM.getId(stack.getItem()).getPath();
    }

    private static int durability(ItemStack stack) {
        return stack.getMaxDamage() - stack.getDamage();
    }

    private CampSupplies supplies() {
        CampSupplies supplies = new CampSupplies();
        for (Slot slot : handler.slots) {
            ItemStack stack = slot.getStack();
            if (stack.isEmpty()) continue;
            supplies.observe(slot.id, slot.id >= containerSize, id(stack), stack.getCount(), durability(stack));
        }
        return supplies;
    }

    Move next() {
        CampSupplies supplies = mode == GuiHands.CacheMode.PACK_ALL ? null : supplies();
        full = false;
        int end = deposit ? handler.slots.size() : containerSize;
        for (int i = deposit ? containerSize : 0; i < end; i++) {
            // Collect the paid output first, then stop further cooking by removing the input.
            Slot source = handler.getSlot(handler instanceof FurnaceScreenHandler ? (i + 2) % 3 : i);
            ItemStack stack = source.getStack();
            if (stack.isEmpty()) continue;
            int limit = stack.getCount();
            if (supplies != null) {
                if (stack.hasEnchantments() || stack.contains(DataComponentTypes.CUSTOM_NAME)) continue;
                limit = Math.min(limit, supplies.allowance(deposit, source.id, id(stack), durability(stack)));
                if (limit == 0) continue;
            }
            int capacity = 0;
            Slot target = null;
            int targetSpace = 0;
            int destEnd = deposit ? containerSize : handler.slots.size();
            for (int j = deposit ? 0 : containerSize; j < destEnd; j++) {
                Slot dest = handler.getSlot(j);
                if (!dest.canInsert(stack) || (dest.hasStack()
                        && !ItemStack.areItemsAndComponentsEqual(dest.getStack(), stack))) continue;
                int space = dest.getMaxItemCount(stack) - dest.getStack().getCount();
                if (space <= 0) continue;
                capacity += space;
                if (target == null || (dest.hasStack() && !target.hasStack())
                        || (dest.hasStack() == target.hasStack() && space > targetSpace)) {
                    target = dest;
                    targetSpace = space;
                }
                if (capacity >= stack.getCount() && limit == stack.getCount()) break;
            }
            if (target == null) {
                full = true;
                continue; // a later stack might still merge into an occupied slot
            }
            int amount = Math.min(limit, capacity);
            boolean quick = limit == stack.getCount();
            if (!quick) amount = Math.min(amount, targetSpace);
            pending = new Move(source, quick ? null : target, stack.copy(), amount, count(true, stack), count(false, stack));
            return pending;
        }
        return null;
    }

    GuiHands.CacheResult result() {
        Map<String, Integer> contents = new LinkedHashMap<>();
        for (int i = 0; i < containerSize; i++) {
            ItemStack stack = handler.getSlot(i).getStack();
            if (!stack.isEmpty()) contents.merge(id(stack), stack.getCount(), Integer::sum);
        }
        return new GuiHands.CacheResult(moved, contents.isEmpty(), full, Map.copyOf(contents));
    }
}
