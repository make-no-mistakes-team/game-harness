package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.player.HungerManager;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class EmergencyFoodTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static PlayerInventory supplies() {
        var pack = new PlayerInventory(null);
        for (int i = 0; i < 35; i++) pack.setStack(i, new ItemStack(Items.TORCH));
        pack.setStack(0, new ItemStack(Items.OAK_SAPLING));
        pack.setStack(1, new ItemStack(Items.SPIDER_EYE));
        pack.setStack(2, new ItemStack(Items.ARROW));
        pack.setStack(3, new ItemStack(Items.BONE, 2));
        pack.setStack(4, new ItemStack(Items.SNOWBALL, 16));
        pack.setStack(5, new ItemStack(Items.SNOWBALL, 12));
        pack.setStack(6, new ItemStack(Items.FURNACE));
        pack.setStack(7, new ItemStack(Items.COAL, 4));
        pack.setStack(24, new ItemStack(Items.ROTTEN_FLESH, 3));
        return pack;
    }

    @Test void sixFreeSlotsAndRegenerationCanBothBeReachedWithoutSaferFood() {
        var pack = supplies();
        var stock = new InventoryTriage.Stock("custom");
        stock.recovery(6.43f, 13);
        var selected = InventoryTriage.plan(InventoryTriage.snapshotSlots(pack, i -> false), stock, false, 6);
        assertEquals(5, selected.size());
        assertTrue(selected.contains(5));
        assertFalse(selected.contains(24));
        for (int index : selected) {
            assertTrue(InventoryTriage.stillDisposable(pack, stock, index));
            pack.setStack(index, ItemStack.EMPTY);
        }
        assertEquals(3, pack.count(Items.ROTTEN_FLESH));
        assertFalse(SurvivalReflexes.hasCookingInput(pack), "a furnace and coal are not a meal");
        var hunger = new HungerManager();
        hunger.setFoodLevel(13);
        for (int bite = 0; bite < 2; bite++) {
            int food = hunger.getFoodLevel();
            assertTrue(SurvivalReflexes.needsFood(6.43f, food, false));
            int slot = SurvivalReflexes.recoveryFoodSlot(pack, 6.43f, food, SurvivalReflexes.hasCookingInput(pack), bite > 0);
            assertEquals(24, slot);
            var stack = pack.getStack(slot);
            var use = new ItemUse(stack.getItem(), stack.getCount(), 0, food, null, 0, null, 100);
            hunger.eat(stack.get(DataComponentTypes.FOOD));
            stack.decrement(1);
            assertTrue(use.confirmed(stack.getCount(), 0, hunger.getFoodLevel(), 0));
        }
        assertEquals(20, hunger.getFoodLevel());
        assertEquals(1, pack.count(Items.ROTTEN_FLESH));
        assertEquals(-1, SurvivalReflexes.recoveryFoodSlot(pack, 6.43f, 18, false, true));
    }

    @Test void theLastStackSurvivesButSurplusOrUnneededFleshCanBeCleared() {
        var pack = supplies();
        var stock = new InventoryTriage.Stock("custom");
        pack.setStack(23, new ItemStack(Items.ROTTEN_FLESH));
        assertTrue(InventoryTriage.stillDisposable(pack, stock, 23));
        assertFalse(InventoryTriage.stillDisposable(pack, stock, 24));
        pack.setStack(35, new ItemStack(Items.BREAD));
        assertTrue(InventoryTriage.stillDisposable(pack, stock, 24));
        stock.recovery(6.43f, 13);
        assertFalse(InventoryTriage.stillDisposable(pack, stock, 24), "injury during the discard preview");
        pack.setStack(35, new ItemStack(Items.BREAD, 3));
        assertTrue(InventoryTriage.stillDisposable(pack, stock, 24));
    }

    @Test void aLateUseOrderProtectsItsExactStackAndCannotBeMistakenForAHunt() {
        var pack = supplies();
        var stock = new InventoryTriage.Stock("custom");
        pack.setStack(35, new ItemStack(Items.BREAD, 3));
        var bite = new Task("bite", USE_ITEM, "minecraft:rotten_flesh", 1, null, true, "model");
        assertTrue(InventoryTriage.stillDisposable(pack, stock, 24));
        stock.reserve(bite);
        assertFalse(InventoryTriage.stillDisposable(pack, stock, 24));
        assertFalse(new FoodRecovery().mayInterrupt(bite, null, true));
        var snow = new Task("snow", USE_ITEM, "snowball", 1, null, true, "model");
        stock.reserve(snow);
        assertFalse(InventoryTriage.stillDisposable(pack, stock, 5));
        var clear = InventoryTriage.plan(InventoryTriage.snapshotSlots(pack, i -> false), stock, false, 6);
        assertEquals(java.util.List.of(0, 1, 3), clear,
            "only sapling, spider eye and bones are expendable after both reservations");
        assertFalse(InventoryTriage.stillDisposable(pack, stock, 2), "keep the arrow even before the bow");
        pack.setStack(2, new ItemStack(Items.EGG));
        assertEquals(4, InventoryTriage.plan(InventoryTriage.snapshotSlots(pack, i -> false), stock, false, 6).size(),
            "the clear can still use the same slot if it contains clutter");
    }

    @Test void aPaidMealOrSaferFoodDefersRiskButNotIndefinitely() {
        var pack = supplies();
        var recovery = new FoodRecovery();
        recovery.expectMeal(200);
        assertEquals(-1, SurvivalReflexes.recoveryFoodSlot(pack, 6, 13, recovery.mealExpected(130), false));
        assertEquals(24, SurvivalReflexes.recoveryFoodSlot(pack, 6, 13, recovery.mealExpected(241), false));
        recovery.expectMeal(1200);
        assertFalse(recovery.mealExpected(250), "a long batch cannot withhold emergency food for a minute");
        assertTrue(recovery.mealExpected(1150));
        recovery.endCooking();
        assertFalse(recovery.mealExpected(1151));
        assertEquals(24, SurvivalReflexes.recoveryFoodSlot(pack, 6, 4, true, true));
        assertEquals(-1, SurvivalReflexes.recoveryFoodSlot(pack, 20, 13, false, false));
        assertEquals(24, SurvivalReflexes.recoveryFoodSlot(pack, 20, 5, false, false));
        assertEquals(-1, SurvivalReflexes.recoveryFoodSlot(pack, 20, 5, false, true));
        pack.setStack(0, new ItemStack(Items.CHICKEN));
        assertTrue(SurvivalReflexes.hasCookingInput(pack));
        assertEquals(-1, SurvivalReflexes.recoveryFoodSlot(pack, 6, 13, true, false));
        pack.setStack(28, new ItemStack(Items.MUTTON));
        assertEquals(28, SurvivalReflexes.recoveryFoodSlot(pack, 6, 13, false, true));
        pack.setStack(32, new ItemStack(Items.BREAD));
        assertEquals(32, SurvivalReflexes.recoveryFoodSlot(pack, 6, 13, false, true));
    }
}
