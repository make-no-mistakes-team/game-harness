package io.gameharness.survival;

import io.gameharness.survival.GuiHands.ClickKind;
import io.gameharness.survival.GuiHands.GuiAction;
import io.gameharness.survival.GuiHands.RecipeId;
import java.util.ArrayDeque;
import java.util.Map;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.text.Text;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CraftCapacityTest {
    @BeforeAll
    static void bootstrapItems() {
        VanillaTags.load();
    }

    @Test
    void torchChainBudgetsLogRemainderPlanksSticksAndOutputBeforeCommittingWood() {
        var pack = fullPack();
        var screen = new PlayerScreenHandler(pack, false, null);
        pack.setStack(10, new ItemStack(Items.OAK_LOG, 7));
        pack.removeStack(11);
        pack.removeStack(12);
        assertEquals("inventory_full", CraftCapacity.plan(pack, screen, RecipeId.TORCH, 2, false).blocker());
        pack.removeStack(13);
        var first = CraftCapacity.plan(pack, screen, RecipeId.TORCH, 2, false);
        assertNull(first.blocker());
        assertEquals(RecipeId.PLANKS, first.recipe());
        assertEquals(1, first.executions());
        assertEquals(7, pack.getStack(10).getCount());
        assertTrue(pack.getStack(11).isEmpty());
    }

    @Test
    void dynamicIngredientMustLeaveSpaceForFinalOutputAsWell() {
        var pack = fullPack();
        var screen = new PlayerScreenHandler(pack, false, null);
        pack.setStack(9, new ItemStack(Items.BLAZE_ROD, 2));
        pack.setStack(10, new ItemStack(Items.ENDER_PEARL, 2));
        pack.removeStack(11);
        var step = VanillaRecipeCatalog.get().findNextCraftStep("ender_eye", Map.of("blaze_rod", 2, "ender_pearl", 2));
        assertEquals("inventory_full", CraftCapacity.dynamicBlocker(pack, screen, "ender_eye", step, 1, false, false));
        pack.getStack(10).decrement(1);
        assertNull(CraftCapacity.dynamicBlocker(pack, screen, "ender_eye", step, 1, false, false));
        assertEquals(2, pack.getStack(9).getCount());
        assertEquals("inventory_full", CraftCapacity.dynamicBlocker(pack, screen, "ender_eye", step, 1, true, true));
    }

    @Test
    void incompleteQuotaUsesOneFundedBatchAndReservesSpaceForThePlacedTable() {
        var pack = fullPack();
        var screen = new CraftingScreenHandler(1, pack);
        pack.setStack(9, new ItemStack(Items.COAL));
        var step = CraftCapacity.nextStep(pack, screen, RecipeId.TORCH, 2, true, false);
        assertEquals(RecipeId.TORCH, step.recipe());
        assertEquals(1, step.executions());
        assertEquals("inventory_full", CraftCapacity.nextStep(pack, screen, RecipeId.TORCH, 2, true, true).blocker());
    }

    @Test
    void cursorMergeMustNotClaimTheOnlySlotForUnspentGridItems() {
        var pack = fullPack();
        var screen = new CraftingScreenHandler(1, pack);
        pack.setStack(12, new ItemStack(Items.OAK_LOG, 61));
        pack.setStack(13, new ItemStack(Items.OAK_LOG, 61));
        pack.removeStack(14);
        screen.setCursorStack(new ItemStack(Items.OAK_LOG, 6));
        screen.getInputSlots().getFirst().setStack(new ItemStack(Items.DIAMOND));
        assertTrue(CraftCapacity.canClose(screen, pack));
        var merge = GuiAction.stow(screen, pack);
        assertTrue(merge.ready(screen));
        assertTrue(merge.slot().getStack().isOf(Items.OAK_LOG));
    }

    @Test
    void unexpectedPickupIsNotExchangedForWoodDuringRecovery() {
        var pack = fullPack();
        var screen = new CraftingScreenHandler(1, pack);
        pack.setStack(12, new ItemStack(Items.DIAMOND));
        pack.setStack(15, new ItemStack(Items.COAL, 11));
        screen.setCursorStack(new ItemStack(Items.OAK_LOG, 6));
        var actions = new ArrayDeque<GuiAction>();
        assertFalse(CraftCapacity.canClose(screen, pack));
        assertTrue(GuiHands.stageWorkspace(screen, pack, actions));
        var park = actions.remove();
        assertTrue(park.ready(screen));
        assertTrue(screen.getInputSlots().contains(park.slot()));
        park.slot().setStack(screen.getCursorStack());
        screen.setCursorStack(ItemStack.EMPTY);
        assertTrue(GuiHands.stageWorkspace(screen, pack, actions));
        var pickup = actions.remove();
        assertTrue(pickup.ready(screen));
        screen.setCursorStack(pack.removeStack(pickup.slot().getIndex()));
        var merge = actions.remove();
        assertTrue(merge.ready(screen));
        merge.slot().getStack().increment(screen.getCursorStack().getCount());
        screen.setCursorStack(ItemStack.EMPTY);
        assertTrue(CraftCapacity.canClose(screen, pack));
        assertEquals(28, pack.count(Items.COAL));
        assertTrue(pack.getStack(12).isOf(Items.DIAMOND));
        assertEquals(6, park.slot().getStack().getCount());
    }

    @Test
    void fullPackEquipmentSwapIsAtomicAndRejectsLateReplacement() {
        var pack = fullPack();
        var screen = new PlayerScreenHandler(pack, false, null);
        pack.setStack(11, new ItemStack(Items.SHIELD));
        pack.setStack(PlayerInventory.OFF_HAND_SLOT, new ItemStack(Items.TORCH, 5));
        var swap = GuiHands.InventorySwap.find(screen, pack, s -> s.isOf(Items.SHIELD), true);
        var actions = new ArrayDeque<GuiAction>();
        swap.enqueue(actions);
        assertEquals(1, actions.size());
        assertEquals(ClickKind.SWAP, actions.getFirst().kind());
        assertTrue(swap.intact());
        pack.setStack(PlayerInventory.OFF_HAND_SLOT, new ItemStack(Items.DIAMOND));
        assertFalse(swap.intact());
        assertFalse(swap.confirmed(screen));
    }

    private static PlayerInventory fullPack() {
        var pack = new PlayerInventory(null);
        for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) pack.setStack(i, new ItemStack(Items.COBBLESTONE, 64));
        pack.setStack(9, new ItemStack(Items.COAL, 17));
        pack.setStack(10, new ItemStack(Items.STICK, 6));
        return pack;
    }

    @Test
    void fullPackMustFitEveryTorchBeforeTakingAnything() {
        var pack = fullPack();
        var screen = new PlayerScreenHandler(pack, false, null);
        assertEquals("inventory_full", CraftCapacity.plan(pack, screen, RecipeId.TORCH, 2, false).blocker());
        assertNull(CraftGestures.plan(screen, pack, RecipeId.TORCH, 2));
        pack.setStack(11, new ItemStack(Items.TORCH, 57));
        assertEquals("inventory_full", CraftCapacity.plan(pack, screen, RecipeId.TORCH, 2, false).blocker());
        pack.setStack(12, new ItemStack(Items.TORCH, 63));
        assertNull(CraftCapacity.plan(pack, screen, RecipeId.TORCH, 2, false).blocker());
        var plan = CraftGestures.plan(screen, pack, RecipeId.TORCH, 2);
        assertNotNull(plan);
        assertEquals(ClickKind.RIGHT, plan.actions.getFirst().kind(), "Keep a source reserved while dragging from a tight pack");
        pack.getStack(12).set(DataComponentTypes.CUSTOM_NAME, Text.literal("Saved"));
        assertEquals("inventory_full", CraftCapacity.plan(pack, screen, RecipeId.TORCH, 2, false).blocker());
        assertEquals(17, pack.getStack(9).getCount());
        assertEquals(6, pack.getStack(10).getCount());
    }

    @Test
    void finishingASmallStackCanFundAToolButARecoveredTableAlsoNeedsAReturnSlot() {
        var pack = fullPack();
        var table = new CraftingScreenHandler(1, pack);
        pack.setStack(11, new ItemStack(Items.CRAFTING_TABLE));
        assertEquals("inventory_full", CraftCapacity.plan(pack, table, RecipeId.STONE_PICKAXE, 1, false).blocker());
        pack.setStack(12, new ItemStack(Items.COBBLED_DEEPSLATE, 3));
        assertNull(CraftCapacity.plan(pack, table, RecipeId.STONE_PICKAXE, 1, false).blocker());
        var plan = CraftGestures.plan(table, pack, RecipeId.STONE_PICKAXE, 1);
        assertEquals(12, plan.actions.getFirst().slot().getIndex());
        assertEquals(3, plan.actions.get(1).drag().length);
    }

    @Test
    void pickupAfterGridFillInvalidatesResultClickAndPartialTransferIsNotConfirmation() {
        var pack = fullPack();
        var screen = new CraftingScreenHandler(1, pack);
        pack.removeStack(11);
        var plan = CraftGestures.plan(screen, pack, RecipeId.TORCH, 2);
        var grid = screen.getInputSlots();
        grid.get(0).setStack(pack.getStack(9).split(2));
        grid.get(3).setStack(pack.getStack(10).split(2));
        var result = new ItemStack(Items.TORCH, 4);
        pack.setStack(11, new ItemStack(Items.DIAMOND));
        assertFalse(plan.beginCollection(result));
        assertTrue(pack.getStack(11).isOf(Items.DIAMOND));
        pack.removeStack(11);
        assertTrue(plan.beginCollection(result));
        grid.get(0).getStack().decrement(1);
        grid.get(3).getStack().decrement(1);
        pack.setStack(11, result.copy());
        assertFalse(plan.collected());
        pack.getStack(11).increment(4);
        assertFalse(plan.collected(), "An unrelated torch pickup cannot spend the second layer");
        grid.get(0).setStack(ItemStack.EMPTY);
        grid.get(3).setStack(ItemStack.EMPTY);
        assertTrue(plan.collected());
    }

    @Test
    void cursorAndUnspentGridCompeteForTheSameStorageAndSplitMergesStayGuarded() {
        var pack = fullPack();
        var screen = new CraftingScreenHandler(1, pack);
        screen.setCursorStack(new ItemStack(Items.OAK_LOG, 6));
        pack.setStack(12, new ItemStack(Items.OAK_LOG, 61));
        pack.setStack(13, new ItemStack(Items.OAK_LOG, 61));
        assertTrue(CraftCapacity.canClose(screen, pack));
        var first = GuiAction.stow(screen, pack);
        assertTrue(first.ready(screen));
        pack.getStack(first.slot().getIndex()).increment(3);
        screen.getCursorStack().decrement(3);
        assertTrue(first.stowed(screen));
        var last = GuiAction.stow(screen, pack);
        screen.getInputSlots().getFirst().setStack(new ItemStack(Items.OAK_LOG));
        assertFalse(CraftCapacity.canClose(screen, pack));
        pack.setStack(last.slot().getIndex(), new ItemStack(Items.DIAMOND));
        assertFalse(last.ready(screen));
        assertNull(GuiAction.stow(screen, pack));
    }

    @Test
    void reserveAccountsForTableAndDuplicatedEquipmentAtActualDispatch() {
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        pack.setStack(0, new ItemStack(Items.IRON_INGOT, 3));
        assertFalse(CraftCapacity.readyForReserve(pack, screen, RecipeId.BUCKET, false));
        assertTrue(CraftCapacity.readyForReserve(pack, screen, RecipeId.BUCKET, true));
        pack.setStack(1, new ItemStack(Items.OAK_LOG));
        assertTrue(CraftCapacity.readyForReserve(pack, screen, RecipeId.BUCKET, false));
        pack.setStack(2, new ItemStack(Items.WATER_BUCKET));
        assertFalse(CraftCapacity.readyForReserve(pack, screen, RecipeId.BUCKET, true));
        assertFalse(CraftCapacity.readyForReserve(pack, screen, RecipeId.CRAFTING_TABLE, true));
        assertFalse(CraftCapacity.readyForReserve(pack, screen, RecipeId.FLINT_AND_STEEL, false));
        pack.setStack(3, new ItemStack(Items.FLINT));
        assertTrue(CraftCapacity.readyForReserve(pack, screen, RecipeId.FLINT_AND_STEEL, false));
        assertEquals(3, pack.getStack(0).getCount());
    }

    @Test
    void oneCoalFundsOnlyOneBatchAndDoesNotTriggerAnEmptyGridRetry() {
        var pack = fullPack();
        var screen = new PlayerScreenHandler(pack, false, null);
        pack.setStack(9, new ItemStack(Items.COAL));
        assertEquals("coal or charcoal 1/2", CraftCapacity.plan(pack, screen, RecipeId.TORCH, 2, false).blocker());
        assertNull(CraftCapacity.plan(pack, screen, RecipeId.TORCH, 1, false).blocker());
        pack.removeStack(9);
        assertEquals("coal or charcoal 0/1", CraftCapacity.plan(pack, screen, RecipeId.TORCH, 1, false).blocker());
    }
}
