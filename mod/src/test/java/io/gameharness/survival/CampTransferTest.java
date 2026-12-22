package io.gameharness.survival;

import java.util.Map;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.text.Text;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CampTransferTest {
    @BeforeAll
    static void bootstrapItems() {
        VanillaTags.load();
    }

    @Test
    void afterTheFirstWithdrawalOnlyThatClickCanSettle() {
        var pack = new PlayerInventory(null);
        var chest = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        chest.updateSlotStacks(1, chest.getStacks(), ItemStack.EMPTY);
        chest.getInventory().setStack(0, new ItemStack(Items.BREAD, 3));
        chest.getInventory().setStack(1, new ItemStack(Items.COAL, 4));
        var transfer = new CampTransfer(chest, GuiHands.CacheMode.PACK_ALL);
        var first = transfer.next();
        assertTrue(transfer.permits(first.quickAction()));
        chest.quickMove(null, first.source().id);
        transfer.retire();
        transfer.retire();
        assertEquals(Map.of("bread", 3), transfer.received());
        assertEquals(Map.of("coal", 4), transfer.result().contents());
        assertFalse(transfer.permits(first.quickAction()));
        assertNull(transfer.next());
    }

    @Test
    void aSplitWithdrawalReturnsTheRemainingCursorOnlyToTheSameSlot() {
        var pack = new PlayerInventory(null);
        var chest = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        chest.updateSlotStacks(1, chest.getStacks(), ItemStack.EMPTY);
        chest.getInventory().setStack(0, new ItemStack(Items.BREAD, 12));
        var transfer = new CampTransfer(chest, GuiHands.CacheMode.WITHDRAW);
        var move = transfer.next();
        assertEquals(3, move.amount());
        chest.setCursorStack(move.source().takeStack(6));
        move.destination().setStack(chest.getCursorStack().split(1));
        transfer.retire();
        assertEquals(1, transfer.moved(), "another five on the cursor are not delivered");
        var action = transfer.returnRemainder();
        assertSame(move.source(), action.slot());
        assertTrue(action.ready(chest));
        move.source().setStack(new ItemStack(Items.COAL));
        assertFalse(action.ready(chest));
        assertNull(transfer.next());
    }

    @Test
    void aStockFloorAndAQueuedRecipeLeaveExactlyTwoLogsForTheCache() {
        var floor = new TaskRunner.Task("floor", TaskRunner.TaskKind.GATHER_BLOCK, "oak_log", 8, null, true, "model");
        var recipe = new TaskRunner.Task("boards", TaskRunner.TaskKind.CRAFT, "oak_planks", 4, null, true, "model");
        var jobs = java.util.List.of(floor, recipe);
        var pack = new PlayerInventory(null);
        assertEquals(2, SupplyReserve.free(Items.OAK_LOG, 11, null, jobs, pack));
        assertEquals(1, SupplyReserve.free(Items.OAK_LOG, 10, null, jobs.reversed(), pack));
        assertEquals(0, SupplyReserve.free(Items.OAK_LOG, 9, null, jobs, pack));
        assertEquals(0, SupplyReserve.free(Items.OAK_LOG, 8, null, jobs, pack));
    }

    @Test
    void anInterruptedDepositCountsOnlyThePaidSingleAndHonorsNewReservationsAtRelease() {
        var pack = new PlayerInventory(null);
        var chest = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        chest.updateSlotStacks(1, chest.getStacks(), ItemStack.EMPTY);
        pack.setStack(9, new ItemStack(Items.OAK_LOG, 11));
        var floor = new int[] {8};
        var transfer = new CampTransfer(chest, GuiHands.CacheMode.DEPOSIT, (item, held) -> held - floor[0]);
        var move = transfer.next();
        assertEquals(2, move.amount());
        chest.setCursorStack(move.source().takeStack(6));
        move.destination().setStack(chest.getCursorStack().split(1));
        var second = new GuiHands.GuiAction(move.destination(), GuiHands.ClickKind.RIGHT, move.stack(), 1, 5);
        assertTrue(transfer.permits(second));
        floor[0] = 10;
        assertFalse(transfer.permits(second));
        transfer.retire();
        assertEquals(1, transfer.moved());
        assertEquals(1, transfer.result().contents().get("oak_log"));
        assertNull(transfer.next());
        assertNull(transfer.returnRemainder(), "the cursor must go back in the bag");
    }

    @Test
    void topUpReservesTravelSuppliesAndNeverMovesTheOnlyUsefulPick() {
        PlayerInventory pack = new PlayerInventory(null);
        var chest = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        pack.setStack(0, new ItemStack(Items.STONE_PICKAXE));
        pack.setStack(1, new ItemStack(Items.DIAMOND));
        pack.setStack(2, new ItemStack(Items.WATER_BUCKET));
        pack.setStack(3, new ItemStack(Items.COOKED_BEEF, 4));
        pack.setStack(4, new ItemStack(Items.OAK_LOG, 2));
        pack.setStack(5, new ItemStack(Items.COBBLESTONE, 16));
        var named = new ItemStack(Items.WOODEN_PICKAXE);
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Keepsake"));
        pack.setStack(9, named);
        var deposit = new CampTransfer(chest, GuiHands.CacheMode.DEPOSIT);
        assertNull(deposit.next());

        pack.setStack(10, new ItemStack(Items.WOODEN_PICKAXE));
        var spare = deposit.next();
        assertEquals(10, spare.source().getIndex());
        assertTrue(spare.quickMove());
        chest.quickMove(null, spare.source().id);
        assertTrue(deposit.confirm());
        assertNull(deposit.next());
        assertEquals(Map.of("wooden_pickaxe", 1), deposit.result().contents());
        assertTrue(pack.getStack(0).isOf(Items.STONE_PICKAXE));
    }

    @Test
    void partialDepositsRespectExistingMixedStacksAndWithdrawOnlyMissingSupplies() {
        PlayerInventory pack = new PlayerInventory(null);
        var chest = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        chest.getInventory().setStack(0, new ItemStack(Items.BREAD, 1));
        chest.getInventory().setStack(1, new ItemStack(Items.SPRUCE_PLANKS, 4));
        pack.setStack(9, new ItemStack(Items.COOKED_BEEF, 5));
        pack.setStack(10, new ItemStack(Items.OAK_LOG, 12));
        var deposit = new CampTransfer(chest, GuiHands.CacheMode.DEPOSIT);
        var food = deposit.next();
        assertFalse(food.quickMove());
        assertEquals(1, food.amount());
        assertFalse(deposit.confirm(), "A planned click without inventory change is not a transfer");
        food.destination().setStack(food.source().takeStack(food.amount()));
        assertTrue(deposit.confirm());
        var wood = deposit.next();
        assertEquals(1, wood.amount(), "One log tops up the four cached planks");
        wood.destination().setStack(wood.source().takeStack(wood.amount()));
        assertTrue(deposit.confirm());
        assertNull(deposit.next());
        assertEquals(2, deposit.result().moved());

        var recovery = new CampTransfer(chest, GuiHands.CacheMode.WITHDRAW);
        assertNull(recovery.next(), "A stocked player should not drain a recovery kit");
        pack.clear();
        chest.getInventory().setStack(0, new ItemStack(Items.BREAD, 30));
        pack.setStack(0, new ItemStack(Items.APPLE, 2));
        var ration = recovery.next();
        assertFalse(ration.quickMove());
        assertEquals(1, ration.amount());
        assertTrue(ration.source().getStack().isOf(Items.BREAD));
    }

    @Test
    void packAllMergesWhatFitsAndNeverReportsAnUnemptiedChestAsSafeToBreak() {
        PlayerInventory pack = new PlayerInventory(null);
        var chest = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        var transfer = new CampTransfer(chest, GuiHands.CacheMode.PACK_ALL);
        assertFalse(transfer.synced());
        chest.updateSlotStacks(1, chest.getStacks(), ItemStack.EMPTY);
        assertTrue(transfer.synced());
        for (int i = 0; i < 36; i++) pack.setStack(i, new ItemStack(Items.DIRT, 64));
        pack.setStack(12, new ItemStack(Items.COBBLESTONE, 61));
        chest.getInventory().setStack(0, new ItemStack(Items.IRON_INGOT, 2));
        chest.getInventory().setStack(1, new ItemStack(Items.COBBLESTONE, 8));
        var merge = transfer.next();
        assertTrue(merge.quickMove());
        assertEquals(3, merge.amount());
        chest.quickMove(null, merge.source().id);
        assertTrue(transfer.confirm());
        assertNull(transfer.next());
        assertTrue(transfer.result().full());
        assertFalse(transfer.result().empty());
        assertEquals(Map.of("iron_ingot", 2, "cobblestone", 5), transfer.result().contents());
        pack.setStack(0, ItemStack.EMPTY);
        pack.setStack(1, ItemStack.EMPTY);
        for (int i = 0; i < 2; i++) {
            var move = transfer.next();
            chest.quickMove(null, move.source().id);
            assertTrue(transfer.confirm());
        }
        assertNull(transfer.next());
        assertTrue(transfer.result().empty());
        assertFalse(transfer.result().full());
        assertEquals(10, transfer.result().moved());
    }

    @Test
    void genericBedRequiresSameColorWoolAndAcceptsMixedPlanksInsteadOfRecoloringGear() {
        var recipes = VanillaRecipeCatalog.get();
        assertNull(recipes.findCraftableRecipe("bed", Map.of("white_wool", 2, "black_wool", 1, "oak_planks", 3)));
        var dye = Map.of("white_bed", 1, "red_dye", 1);
        assertNull(recipes.findCraftableRecipe("bed", dye));
        assertNotNull(recipes.findCraftableRecipe("red_bed", dye));
        var bed = recipes.findCraftableRecipe("bed", Map.of("white_bed", 1, "red_dye", 1,
            "gray_wool", 3, "oak_planks", 2, "birch_planks", 1));
        assertEquals("gray_bed", bed.outputId());
        assertTrue(bed.needsTable());
        assertNotNull(recipes.findCraftableRecipe("chest", Map.of("oak_planks", 4, "birch_planks", 4)));
        assertNull(recipes.findCraftableRecipe("chest", Map.of("oak_planks", 7)));
    }
}
