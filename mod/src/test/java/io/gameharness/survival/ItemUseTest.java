package io.gameharness.survival;

import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ItemUseTest {
    @BeforeAll
    static void bootstrapItems() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    @Test
    void anAcceptedBiteWithoutConsumptionIsNotEating() {
        var bite = new ItemUse(Items.ROTTEN_FLESH, 2, 0, 6, null, 0, null, 100);
        assertFalse(bite.confirmed(2, 0, 6, 0));
        assertFalse(bite.confirmed(1, 0, 6, 0));
        assertFalse(bite.confirmed(2, 0, 10, 0));
        assertTrue(bite.confirmed(1, 0, 10, 0));
    }

    @Test
    void questionableFoodIsLastResortAndNeverOverridesSafeCarriedFood() {
        var rotten = new ItemStack(Items.ROTTEN_FLESH);
        assertFalse(ItemUse.canEat(rotten, 16, 6, false, false));
        assertFalse(ItemUse.canEat(rotten, 5, 6, false, true));
        assertTrue(ItemUse.canEat(rotten, 5, 6, false, false));
        assertTrue(ItemUse.canEat(rotten, 16, 2, true, false));
        assertFalse(ItemUse.canEat(new ItemStack(Items.SPIDER_EYE), 2, 1, false, false));
        assertFalse(ItemUse.canEat(new ItemStack(Items.SUSPICIOUS_STEW), 2, 1, false, false));
        assertFalse(ItemUse.canEat(new ItemStack(Items.BEEF), 6, 10, true, false));
        assertTrue(ItemUse.canEat(new ItemStack(Items.BREAD), 16, 6, true, true));
    }

    @Test
    void stalledCookingPermitsASafeBiteAtTheSprintThreshold() {
        var recovery = new FoodRecovery();
        recovery.preparationFailed(100);
        for (var item : new net.minecraft.item.Item[] {
                Items.MUTTON, Items.BEEF, Items.PORKCHOP, Items.RABBIT, Items.COD, Items.SALMON }) {
            var raw = new ItemStack(item);
            assertTrue(ItemUse.canEat(raw, 15, 6, !recovery.preparationBlocked(120), false));
            assertFalse(ItemUse.canEat(raw, 15, 6, !recovery.preparationBlocked(400), false));
            assertFalse(ItemUse.canEat(raw, 15, 6, false, true));
            assertFalse(ItemUse.canEat(raw, 15, 8, false, false));
        }
        assertFalse(ItemUse.canEat(new ItemStack(Items.CHICKEN), 15, 6, false, false));
    }

    @Test
    void riskyHotbarFoodCannotHideASaferBackpackMeal() {
        var inventory = new net.minecraft.inventory.SimpleInventory(36);
        inventory.setStack(0, new ItemStack(Items.CHICKEN));
        assertEquals(-1, SurvivalReflexes.recoveryFoodSlot(inventory, 15, 6, false));
        assertEquals(0, SurvivalReflexes.recoveryFoodSlot(inventory, 15, 2, false));
        inventory.setStack(20, new ItemStack(Items.MUTTON));
        assertEquals(20, SurvivalReflexes.recoveryFoodSlot(inventory, 15, 2, false));
        assertEquals(20, SurvivalReflexes.recoveryFoodSlot(inventory, 15, 6, false));
        inventory.setStack(30, new ItemStack(Items.BREAD));
        assertEquals(30, SurvivalReflexes.recoveryFoodSlot(inventory, 15, 2, false));
    }

    @Test
    void aBucketRequiresAnActualExchangeAndAnEligibleSourceOrPlacement() {
        var pour = new ItemUse(Items.WATER_BUCKET, 1, 0, -1, Items.BUCKET, 2, BlockPos.ORIGIN, 10);
        assertFalse(pour.confirmed(0, 0, 20, 2));
        assertFalse(pour.confirmed(1, 0, 20, 3));
        assertTrue(pour.confirmed(0, 0, 20, 3));
        var flowing = Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 3);
        assertFalse(ItemUse.validBucketTarget(Items.BUCKET, flowing));
        assertFalse(ItemUse.validBucketTarget(Items.WATER_BUCKET, flowing));
        assertFalse(ItemUse.validBucketTarget(Items.WATER_BUCKET, null));
        assertTrue(ItemUse.validBucketTarget(Items.WATER_BUCKET, Blocks.STONE.getDefaultState()));
        assertTrue(ItemUse.validBucketTarget(Items.BUCKET, Blocks.LAVA.getDefaultState()));
    }
}
