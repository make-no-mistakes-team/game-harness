package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.GuiHands.RecipeId;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PassageLightingTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void stairsAreLitBeforeTheNextWallReachesNearZero() {
        // One horizontal and one vertical block of attenuation per tread.
        int previous = 0, torches = 0;
        for (int step = 1; step <= 16; step++) {
            int light = 14 - 2 * (step - previous);
            assertTrue(light >= 6);
            if (PassageLighting.dark(0, light)) {
                previous = step;
                torches++;
            }
        }
        assertEquals(4, torches);
        assertFalse(PassageLighting.dark(8, 0));
        assertFalse(PassageLighting.dark(0, 12));
        assertTrue(PassageLighting.dark(2, 1));
    }

    @Test void aClickNeedsAnActualTorchAndFailedAimingYieldsToTheRoute() {
        var light = new PassageLighting();
        var first = BlockPos.ORIGIN;
        light.attempt(first, 10, true);
        assertEquals(first, light.pending());
        assertFalse(light.observe(Blocks.AIR.getDefaultState(), 11));
        assertFalse(light.ready(12));
        assertFalse(light.observe(Blocks.COBBLESTONE.getDefaultState(), 18));
        assertTrue(light.ready(18));
        light.attempt(first, 19, true);
        assertTrue(light.observe(Blocks.WALL_TORCH.getDefaultState(), 20));
        assertNull(light.pending());
        assertFalse(light.ready(21));
        for (int tick = 40; tick < 54; tick++) light.attempt(first, tick, false);
        assertFalse(light.ready(54));
        assertTrue(light.ready(80));
        light.attempt(first, 80, true);
        light.reset();
        assertNull(light.pending());
        assertTrue(light.ready(1));
    }

    @Test void aShortSupplyCanUseOneFreeSlotWithoutSpendingTheLastHandle() {
        var pack = new PlayerInventory(null);
        for (int i = 0; i < 35; i++) pack.setStack(i, new ItemStack(Items.DIRT, 64));
        pack.setStack(0, new ItemStack(Items.COAL, 4));
        pack.setStack(1, new ItemStack(Items.STICK, 4));
        var handler = new PlayerScreenHandler(pack, false, null);
        int batches = PassageLighting.batches(0, 4, 4, 0, 0);
        var first = CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, batches, false, false);
        assertNull(first.blocker());
        assertEquals(RecipeId.TORCH, first.recipe());
        assertEquals(2, first.executions());
        assertEquals(1, PassageLighting.batches(2, 4, 3, 0, 0));
        assertEquals(0, PassageLighting.batches(3, 4, 4, 0, 0));
        assertEquals(0, PassageLighting.batches(0, 4, 2, 0, 0));
        assertEquals(0, PassageLighting.batches(0, 0, 4, 0, 0));
    }

    @Test void aLogCanSupplyHandlesWhenTheirWholeCraftChainFits() {
        var pack = new PlayerInventory(null);
        var handler = new PlayerScreenHandler(pack, false, null);
        pack.setStack(0, new ItemStack(Items.CHARCOAL, 3));
        pack.setStack(1, new ItemStack(Items.OAK_LOG, 3));
        int batches = PassageLighting.batches(1, 3, 0, 0, 3);
        assertEquals(2, batches);
        assertEquals(RecipeId.PLANKS, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, batches, false, false).recipe());
        for (int i = 2; i < 36; i++) pack.setStack(i, new ItemStack(Items.DIRT, 64));
        assertEquals(CraftCapacity.FULL, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, batches, false, false).blocker());
    }

    private static Task order(TaskKind kind, String target, int count) {
        return new Task("work", kind, target, count, null, true, "model");
    }

    private static PassageLighting.Supply supply(PlayerInventory pack) {
        return new PassageLighting.Supply(pack, s -> s.isOf(Items.BIRCH_LOG) || s.isOf(Items.BIRCH_PLANKS)
            || s.isOf(Items.OAK_PLANKS) ? 300 : 0);
    }

    private static PlayerInventory kit(int logs, int planks, int sticks) {
        var pack = new PlayerInventory(null);
        pack.setStack(0, new ItemStack(Items.BIRCH_LOG, logs));
        pack.setStack(1, new ItemStack(Items.BIRCH_PLANKS, planks));
        pack.setStack(2, new ItemStack(Items.STICK, sticks));
        pack.setStack(3, new ItemStack(Items.FURNACE));
        pack.setStack(4, new ItemStack(Items.CRAFTING_TABLE));
        pack.setStack(5, new ItemStack(Items.STONE_PICKAXE));
        return pack;
    }

    @Test void topUpWhileThereIsStillLightButRespectTheCookAndIdleBoundary() {
        var digging = order(TaskKind.DIG_DOWN, "-54", -54);
        assertTrue(PassageLighting.supplyWindow(digging, 0, 9));
        assertFalse(PassageLighting.dark(0, 9));
        assertFalse(PassageLighting.supplyWindow(order(TaskKind.EXPLORE, "inspect", 1), 0, 0));
        assertFalse(PassageLighting.supplyWindow(order(TaskKind.CAST_PORTAL, "shore", 1), 0, 0));
        assertFalse(PassageLighting.supplyWindow(null, 0, 0));
        var cook = List.of(order(TaskKind.SMELT, "iron_ingot", 9));
        var pack = kit(0, 0, 4);
        pack.setStack(0, new ItemStack(Items.COAL, 2));
        assertEquals(0, supply(pack).torches(0, cook));
        pack.setStack(0, new ItemStack(Items.COAL, 3));
        assertEquals(1, supply(pack).torches(0, cook));
    }

    @Test void bothSidesOfTheCharcoalStopLeaveARealIronLoadAndToolHandles() {
        var pack = kit(4, 1, 1);
        var mining = order(TaskKind.MINE_ORE, "iron", 3);
        var queued = List.of(order(TaskKind.SMELT, "iron_ingot", 3), order(TaskKind.CRAFT, "iron_pickaxe", 1));
        assertEquals(1, supply(pack).charcoal(mining, 15, queued));
        var cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        assertEquals(new FurnaceBatch.Load(1, 1, 0), cold.plan(1, 4, 1, 300));
        pack.getStack(0).decrement(1);
        pack.setStack(1, new ItemStack(Items.CHARCOAL));
        assertEquals(1, supply(pack).torches(0, queued));
        var handler = new PlayerScreenHandler(pack, false, null);
        assertEquals(RecipeId.TORCH, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, 1, false, false).recipe());
        pack.setStack(1, ItemStack.EMPTY);
        pack.setStack(2, ItemStack.EMPTY);
        assertTrue(FurnaceBatch.needsPlanks(3, pack.count(Items.BIRCH_LOG), 0, false, 0));
        pack.getStack(0).decrement(1);
        var iron = cold.plan(3, 3, RecipeId.PLANKS.batch, 300);
        assertEquals(new FurnaceBatch.Load(3, 2, 0), iron);
        pack.setStack(1, new ItemStack(Items.BIRCH_PLANKS, RecipeId.PLANKS.batch - iron.fuel()));
        pack.setStack(2, new ItemStack(Items.IRON_INGOT, 3));
        assertEquals(RecipeId.STICK, CraftCapacity.nextStep(pack, handler, RecipeId.IRON_PICKAXE, 1, false, false).recipe());
        assertEquals(2, pack.count(Items.BIRCH_LOG));
    }

    @Test void anEquippedLongStairCanMakeEightAtOneStopAndStillReplaceAPick() {
        var dig = order(TaskKind.DIG_DOWN, "-54", -54);
        var pack = kit(3, 3, 3);
        assertEquals(1, supply(pack).charcoal(dig, -38, List.of()));
        assertEquals(2, supply(pack).charcoal(dig, -20, List.of()));
        assertEquals(1, supply(pack).charcoal(dig, -20, List.of(order(TaskKind.SMELT, "raw_iron", 3))));
        pack.setStack(4, ItemStack.EMPTY);
        assertEquals(1, supply(pack).charcoal(dig, -20, List.of()));
        pack = kit(1, 1, 3);
        pack.setStack(6, new ItemStack(Items.CHARCOAL, 2));
        assertEquals(2, supply(pack).torches(0, List.of()));
        var handler = new PlayerScreenHandler(pack, false, null);
        assertEquals(2, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, 2, false, false).executions());
        pack.getStack(2).decrement(2);
        pack.setStack(6, new ItemStack(Items.COBBLESTONE, 3));
        assertEquals(RecipeId.PLANKS, CraftCapacity.nextStep(pack, handler, RecipeId.STONE_PICKAXE, 1, false, false).recipe());
        assertEquals(0, supply(pack).charcoal(dig, -20, List.of()));
    }

    @Test void aRevisedCookOrToolOrderProtectsTheNewlyMadeCharcoal() {
        var mining = order(TaskKind.MINE_ORE, "iron", 3);
        var iron = order(TaskKind.SMELT, "iron_ingot", 3);
        var one = List.of(iron);
        var more = List.of(iron, order(TaskKind.SMELT, "raw_gold", 1));
        var shield = List.of(iron, order(TaskKind.CRAFT, "shield", 1));
        var before = supply(kit(4, 1, 1));
        assertEquals(1, before.charcoal(mining, 15, one));
        assertEquals(0, before.charcoal(mining, 15, more));
        assertEquals(0, before.charcoal(mining, 15, shield));
        var pack = kit(3, 0, 1);
        pack.setStack(1, new ItemStack(Items.CHARCOAL));
        var after = supply(pack);
        assertEquals(1, after.torches(0, one));
        assertEquals(0, after.torches(0, more));
        assertEquals(0, after.torches(0, shield));
        assertEquals(0, after.torches(0, List.of(order(TaskKind.SMELT, "charcoal", 1))));
        assertEquals(0, after.torches(0, List.of(order(TaskKind.CRAFT, "torch", 8))));
    }

    @Test void craftingTheMissingHandleCannotStrandTheReservedCook() {
        var pack = kit(3, 0, 0);
        var queued = List.of(order(TaskKind.SMELT, "raw_iron", 3));
        pack.setStack(6, new ItemStack(Items.CHARCOAL));
        var handler = new PlayerScreenHandler(pack, false, null);
        for (var expected : List.of(RecipeId.PLANKS, RecipeId.STICK, RecipeId.TORCH)) {
            int amount = supply(pack).torches(0, queued);
            assertEquals(1, amount);
            var step = CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, amount, false, false);
            assertEquals(expected, step.recipe());
            if (expected == RecipeId.PLANKS) {
                pack.getStack(0).decrement(1);
                pack.setStack(1, new ItemStack(Items.BIRCH_PLANKS, 4));
            } else if (expected == RecipeId.STICK) {
                pack.getStack(1).decrement(2);
                pack.setStack(2, new ItemStack(Items.STICK, 4));
            }
        }
        assertEquals(2, pack.count(Items.BIRCH_PLANKS));
        assertEquals(2, pack.count(Items.BIRCH_LOG));
    }

    @Test void heatCannotBeBorrowedFromAnotherStackOrAnotherLoad() {
        var pack = kit(2, 2, 3);
        pack.setStack(6, new ItemStack(Items.CHARCOAL));
        var one = List.of(order(TaskKind.SMELT, "raw_iron", 3));
        var split = List.of(order(TaskKind.SMELT, "raw_iron", 1), order(TaskKind.SMELT, "raw_gold", 2));
        assertEquals(1, supply(pack).torches(0, one));
        assertEquals(0, supply(pack).torches(0, split));
        pack.getStack(1).decrement(1);
        pack.setStack(7, new ItemStack(Items.OAK_PLANKS));
        assertEquals(0, supply(pack).torches(0, one));
        pack.setStack(7, new ItemStack(Items.WARPED_PLANKS, 20));
        pack.setStack(8, new ItemStack(Items.WOODEN_PICKAXE));
        pack.setStack(40, new ItemStack(Items.CHARCOAL, 4));
        assertEquals(0, supply(pack).torches(0, one));
    }

    @Test void aLongDigCanPrepareASpareOnlyWhenAllUsefulPicksAreNearlySpent() {
        var pack = new SimpleInventory(41);
        var worn = new ItemStack(Items.STONE_PICKAXE);
        worn.setDamage(worn.getMaxDamage() - 6);
        pack.setStack(0, worn);
        pack.setStack(1, new ItemStack(Items.CRAFTING_TABLE));
        var dig = order(TaskKind.DIG_DOWN, "-54", -54);
        assertTrue(PassageLighting.needsSpare(dig, -32, pack, List.of(), 3));
        assertFalse(PassageLighting.needsSpare(dig, -51, pack, List.of(), 3));
        assertFalse(PassageLighting.needsSpare(dig, -32, pack, List.of(order(TaskKind.MINE_STONE, "stone", 8)), 9));
        assertFalse(PassageLighting.needsSpare(dig, -32, pack, List.of(order(TaskKind.CRAFT, "shield", 1)), 40));
        assertFalse(PassageLighting.needsSpare(order(TaskKind.NAVIGATE, "stairs", 2), -32, pack, List.of(), 12));
        pack.setStack(15, new ItemStack(Items.IRON_PICKAXE));
        assertFalse(PassageLighting.needsSpare(dig, -32, pack, List.of(), 3));
    }
}
