package io.gameharness.survival;

import java.util.Map;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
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
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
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
