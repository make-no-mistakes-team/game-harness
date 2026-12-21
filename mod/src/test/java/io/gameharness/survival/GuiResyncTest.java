package io.gameharness.survival;

import io.gameharness.survival.GuiHands.GuiAction;
import io.gameharness.survival.GuiHands.InventorySwap;
import io.gameharness.survival.GuiHands.RecipeId;
import java.util.ArrayDeque;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.text.Text;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GuiResyncTest {
    @BeforeAll
    static void bootstrapItems() {
        VanillaTags.load();
    }

    @Test void aRevokedLoadCanUseASinglePackExchangeOnlyWhenTheOtherStackFitsOnClose() {
        var pack = new PlayerInventory(null);
        for (int i = 0; i < 36; i++) pack.setStack(i, new ItemStack(Items.DIAMOND, 64));
        // Vanilla player slots with foreign container slots ahead of them.
        // No client world is needed for this portion of a furnace recovery.
        var screen = GenericContainerScreenHandler.createGeneric9x3(2, pack);
        var stock = new InventoryTriage.Stock("custom");
        screen.setCursorStack(new ItemStack(Items.RAW_IRON, 4));
        var cancelled = new GuiAction(screen.getSlot(0), GuiHands.ClickKind.RIGHT, ItemStack.EMPTY, screen.getCursorStack().copy());
        screen.getSlot(0).setStack(new ItemStack(Items.RAW_COPPER, 12));
        pack.setStack(10, new ItemStack(Items.RAW_COPPER, 2));
        pack.setStack(40, new ItemStack(Items.RAW_COPPER));
        assertEquals(GuiHands.FurnaceHandoff.RECOVER, GuiHands.furnaceHandoff(4, null, screen, pack));
        assertNull(GuiAction.returnViaMerge(screen, pack, stock, cancelled), "Never use menu slots or the offhand");
        pack.setStack(23, new ItemStack(Items.RAW_COPPER, 62));
        assertNull(GuiAction.returnViaMerge(screen, pack, stock, null));
        screen.getCursorStack().increment(1);
        assertNull(GuiAction.returnViaMerge(screen, pack, stock, cancelled));
        screen.getCursorStack().decrement(1);
        var exchange = GuiAction.returnViaMerge(screen, pack, stock, cancelled);
        assertNotNull(exchange);
        assertEquals(GuiHands.ClickKind.LEFT, exchange.kind());
        assertSame(pack, exchange.slot().inventory);
        assertTrue(exchange.canReturnViaMerge(screen, pack, stock));
        assertFalse(exchange.canReturnViaMerge(GenericContainerScreenHandler.createGeneric9x3(2, pack), pack, stock));
        pack.getStack(23).increment(1);
        assertTrue(exchange.ready(screen));
        assertFalse(exchange.canReturnViaMerge(screen, pack, stock), "The spare merge room vanished");
        pack.getStack(23).decrement(1);
        pack.getStack(23).set(DataComponentTypes.CUSTOM_NAME, Text.literal("other"));
        assertFalse(exchange.canReturnViaMerge(screen, pack, stock));
        pack.getStack(23).remove(DataComponentTypes.CUSTOM_NAME);
        var reserved = new InventoryTriage.Stock("custom");
        reserved.reserve(new TaskRunner.Task("new", TaskRunner.TaskKind.SMELT, "copper_ingot", 3, null, true, "model"));
        assertFalse(exchange.canReturnViaMerge(screen, pack, reserved));
        assertNull(GuiAction.returnViaMerge(screen, pack, reserved, cancelled));
        assertTrue(exchange.canReturnViaMerge(screen, pack, stock));
        var displaced = exchange.slot().getStack();
        exchange.slot().setStack(screen.getCursorStack());
        assertFalse(exchange.exchanged(screen), "The cursor change also needs confirmation");
        screen.setCursorStack(displaced);
        assertTrue(exchange.exchanged(screen));
        assertTrue(CraftCapacity.canClose(screen, pack));
        assertEquals(4, pack.count(Items.RAW_IRON));
        assertEquals(12, screen.getSlot(0).getStack().getCount());
    }

    @Test
    void mergedStoneRequiresANewPlanIncludingTheExtraRemainder() {
        var pack = new PlayerInventory(null);
        var table = new CraftingScreenHandler(1, pack);
        pack.setStack(9, new ItemStack(Items.COBBLESTONE, 3));
        pack.setStack(10, new ItemStack(Items.STICK, 4));
        var stale = CraftGestures.plan(table, pack, RecipeId.STONE_AXE, 1);
        pack.getStack(9).increment(1);
        assertFalse(stale.actions.getFirst().ready(table));
        var fresh = CraftGestures.plan(table, pack, RecipeId.STONE_AXE, 1);
        assertTrue(fresh.actions.getFirst().ready(table));
        table.setCursorStack(pack.removeStack(9));
        var drag = fresh.actions.get(1);
        assertTrue(drag.ready(table));
        for (var cell : drag.drag()) cell.setStack(table.getCursorStack().split(1));
        assertTrue(drag.dragApplied(table));
        var exchange = fresh.actions.get(2);
        assertTrue(exchange.ready(table));
        assertEquals(1, exchange.cursorCount());
        assertEquals(10, exchange.slot().getIndex());
    }

    @Test
    void aRecoveredWorkstationCannotBeExchangedForTheRemainderOrWornAsStorage() {
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        for (int i = 0; i < 36; i++) pack.setStack(i, new ItemStack(Items.CRAFTING_TABLE));
        screen.setCursorStack(new ItemStack(Items.OAK_LOG, 3));
        pack.setStack(11, new ItemStack(Items.OAK_LOG, 62));
        pack.setStack(12, new ItemStack(Items.OAK_LOG, 10));
        pack.getStack(12).set(DataComponentTypes.CUSTOM_NAME, Text.literal("Saved"));
        assertNull(GuiAction.stow(screen, pack), "No full, component-compatible return fits");
        pack.setStack(13, new ItemStack(Items.OAK_LOG, 5));
        var merge = GuiAction.stow(screen, pack);
        assertEquals(13, merge.slot().getIndex());
        assertTrue(merge.ready(screen));
        pack.setStack(13, new ItemStack(Items.CRAFTING_TABLE));
        assertFalse(merge.ready(screen));
        pack.removeStack(18);
        var spare = GuiAction.stow(screen, pack);
        assertEquals(18, spare.slot().getIndex());
        assertTrue(spare.ready(screen));
        screen.setCursorStack(new ItemStack(Items.DIAMOND));
        assertFalse(spare.ready(screen));
        assertFalse(spare.stowed(screen));
        screen.setCursorStack(ItemStack.EMPTY);
        assertFalse(spare.stowed(screen), "Clearing the cursor is not proof of a deposit");
        pack.setStack(18, new ItemStack(Items.OAK_LOG, 3));
        assertTrue(spare.stowed(screen));
    }

    @Test
    void equipmentChangesInvalidateBothPickupAndExchangeBeforeAnotherClick() {
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        int hand = PlayerInventory.OFF_HAND_SLOT;
        pack.setStack(10, new ItemStack(Items.SHIELD));
        pack.setStack(hand, new ItemStack(Items.TORCH, 6));
        var swap = InventorySwap.find(screen, pack, s -> s.isOf(Items.SHIELD), true);
        var queue = new ArrayDeque<GuiAction>();
        swap.enqueue(queue);
        assertTrue(swap.intact());
        assertTrue(queue.remove().ready(screen));
        pack.getStack(hand).increment(1);
        assertFalse(swap.intact());
        screen.setCursorStack(pack.removeStack(10));
        assertFalse(queue.remove().ready(screen));
        pack.setStack(10, screen.getCursorStack());
        screen.setCursorStack(ItemStack.EMPTY);
        var updated = InventorySwap.find(screen, pack, s -> s.isOf(Items.SHIELD), true);
        assertFalse(updated.confirmed(screen));
        screen.setCursorStack(pack.removeStack(hand));
        pack.setStack(hand, pack.removeStack(10));
        assertFalse(updated.confirmed(screen));
        pack.setStack(10, screen.getCursorStack());
        screen.setCursorStack(ItemStack.EMPTY);
        assertTrue(updated.confirmed(screen));
        pack.getStack(10).increment(1);
        assertTrue(updated.confirmed(screen), "A pickup merged after the return");
    }

    @Test
    void staleDiscardsAreSkippedIndependentlyAndCannotClaimAnUnchangedSlot() {
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        pack.setStack(9, new ItemStack(Items.DIRT, 7));
        pack.setStack(10, new ItemStack(Items.GRANITE, 4));
        var first = new InventoryTriage.Discard(9, pack.getStack(9).copy()).action(screen.getSlot(9));
        var second = new InventoryTriage.Discard(10, pack.getStack(10).copy()).action(screen.getSlot(10));
        pack.getStack(9).increment(1);
        assertFalse(first.ready(screen));
        assertTrue(second.ready(screen));
        assertFalse(second.thrown(screen));
        pack.removeStack(10);
        assertTrue(second.thrown(screen));
        screen.setCursorStack(new ItemStack(Items.GRANITE, 4));
        assertFalse(second.thrown(screen));
    }

    @Test
    void aLatePickupCanTakeTheReturnSlotWithoutDisplacingTheNewEquipment() {
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        pack.setStack(9, new ItemStack(Items.SHIELD));
        pack.setStack(PlayerInventory.OFF_HAND_SLOT, new ItemStack(Items.TORCH, 8));
        var swap = InventorySwap.find(screen, pack, stack -> stack.isOf(Items.SHIELD), true);
        screen.setCursorStack(pack.removeStack(PlayerInventory.OFF_HAND_SLOT));
        pack.setStack(PlayerInventory.OFF_HAND_SLOT, pack.removeStack(9));
        pack.setStack(9, new ItemStack(Items.DIAMOND));
        var alternate = GuiAction.stow(screen, pack);
        assertTrue(alternate.ready(screen));
        assertNotEquals(9, alternate.slot().getIndex());
        pack.setStack(alternate.slot().getIndex(), screen.getCursorStack());
        screen.setCursorStack(ItemStack.EMPTY);
        assertFalse(swap.confirmed(screen));
        assertTrue(swap.returningTo(alternate.slot()).confirmed(screen));
    }

    @Test
    void aDropSlotRefilledByAPickupIsNeitherARetryTargetNorAConfirmedThrow() {
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        var discard = new InventoryTriage.Discard(9, new ItemStack(Items.DIRT, 7)).action(screen.getSlot(9));
        pack.setStack(9, new ItemStack(Items.DIRT, 7));
        assertFalse(discard.refilled(screen));
        pack.setStack(9, new ItemStack(Items.DIAMOND));
        assertFalse(discard.ready(screen));
        assertFalse(discard.thrown(screen));
        assertTrue(discard.refilled(screen));
    }

    @Test
    void aPickupAloneCannotConfirmACraftAndASpentGridAloneCannotEither() {
        var pack = new PlayerInventory(null);
        var table = new CraftingScreenHandler(1, pack);
        pack.setStack(9, new ItemStack(Items.IRON_INGOT, 3));
        var plan = CraftGestures.plan(table, pack, RecipeId.BUCKET, 1);
        var iron = pack.removeStack(9);
        for (int cell : new int[]{0, 2, 4}) table.getInputSlots().get(cell).setStack(iron.split(1));
        assertTrue(plan.gridComplete());
        pack.setStack(1, new ItemStack(Items.BUCKET));
        plan.beginCollection(new ItemStack(Items.BUCKET));
        pack.getStack(1).increment(1);
        assertFalse(plan.collected());
        pack.getStack(1).decrement(1);
        for (var slot : table.getInputSlots()) slot.setStack(ItemStack.EMPTY);
        assertFalse(plan.collected());
        pack.getStack(1).increment(1);
        assertTrue(plan.collected());
    }
}
