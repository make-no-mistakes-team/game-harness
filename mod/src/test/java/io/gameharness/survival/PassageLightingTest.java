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

    @Test void equippedCaveSearchPricesThreeCharcoalAndTheLastRepair() {
        var cave = new Task("cave", TaskKind.EXPLORE_CAVE, "lava", -54, null, true, "local");
        var pack = kit(4, 2, 3);
        assertEquals(2, supply(pack).charcoal(cave, 57, List.of()));
        pack.setStack(6, new ItemStack(Items.STONE_PICKAXE));
        assertEquals(3, supply(pack).charcoal(cave, 57, List.of()));
        pack.getStack(6).setDamage(pack.getStack(6).getMaxDamage() - 3);
        assertEquals(2, supply(pack).charcoal(cave, 57, List.of()));
        pack.getStack(6).setDamage(0);
        var cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        assertEquals(new FurnaceBatch.Load(3, 2, 0), cold.plan(3, 4, 2, 300));
        assertEquals(1, supply(pack).charcoal(cave, 57, List.of(order(TaskKind.SMELT, "iron_ingot", 3))));
        assertEquals(0, supply(pack).charcoal(cave, 57, List.of(order(TaskKind.SMELT, "charcoal", 4))));
        pack.getStack(1).decrement(1);
        pack.setStack(8, new ItemStack(Items.OAK_PLANKS));
        assertTrue(supply(pack).charcoal(cave, 57, List.of()) < 3, "Separate stacks cannot share a burn");
        pack.setStack(9, new ItemStack(Items.BIRCH_LOG, 5));
        assertEquals(3, supply(pack).charcoal(cave, 57, List.of()), "Extra fuel can pay for separate loads");
        assertEquals(1, supply(kit(3, 1, 2)).charcoal(cave, 20, List.of()));
        var route = order(TaskKind.EXPLORE, "seek:underground:check another opening", 24);
        assertEquals(1, supply(kit(2, 3, 2)).charcoal(route, -54, List.of()));
        assertEquals(0, supply(kit(1, 1, 2)).charcoal(route, -54, List.of()));
    }

    @Test void oneOptionalTrunkCanFundRepeatedColdLoadsAlongALongStair() {
        var cave = new Task("cave", TaskKind.EXPLORE_CAVE, "lava", -54, null, true, "local");
        var pack = kit(4, 2, 3);
        pack.setStack(6, new ItemStack(Items.STONE_PICKAXE));
        var tree = new BlockPos(4, 57, 0);
        var stop = supply(pack).nearby(111, 0, () -> null, () -> tree);
        assertEquals(TaskKind.GATHER_BLOCK, stop.kind());
        assertEquals(tree, stop.site());
        assertEquals(10, stop.count());
        pack.setStack(0, new ItemStack(Items.BIRCH_LOG, stop.count()));
        assertNull(supply(pack).nearby(111, 0, () -> fail("already funded"), () -> fail("enough wood")));
        var handler = new PlayerScreenHandler(pack, false, null);
        var cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        int lights = 0;
        // Account for every menu intermediate. No spare heat is available
        // when the next stop happens forty-eight levels lower.
        for (int depth : List.of(57, 9, -39)) {
            int batch = supply(pack).charcoal(cave, depth, List.of());
            assertEquals(depth == -39 ? 1 : 3, batch);
            if (FurnaceBatch.needsPlanks(batch, pack.count(Items.BIRCH_LOG), pack.count(Items.BIRCH_PLANKS), true, 0)) {
                pack.getStack(0).decrement(1);
                pack.setStack(1, new ItemStack(Items.BIRCH_PLANKS, 4 + pack.count(Items.BIRCH_PLANKS)));
            }
            var load = cold.plan(batch, pack.count(Items.BIRCH_LOG), pack.count(Items.BIRCH_PLANKS), 300);
            assertEquals(batch, load.input());
            pack.getStack(0).decrement(load.input());
            pack.getStack(1).decrement(load.fuel());
            pack.setStack(7, new ItemStack(Items.CHARCOAL, batch));
            for (int action = 0; action < 6 && pack.count(Items.CHARCOAL) > 0; action++) {
                int n = supply(pack).torches(0, List.of());
                assertTrue(n > 0);
                var step = CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, n, false, false);
                assertNull(step.blocker());
                if (step.recipe() == RecipeId.STICK) {
                    pack.getStack(1).decrement(2);
                    pack.setStack(2, new ItemStack(Items.STICK, 4 + pack.count(Items.STICK)));
                } else {
                    assertEquals(RecipeId.TORCH, step.recipe());
                    pack.getStack(7).decrement(step.executions());
                    pack.getStack(2).decrement(step.executions());
                    lights += 4 * step.executions();
                }
            }
            assertEquals(0, pack.count(Items.CHARCOAL));
        }
        assertEquals(28, lights);
        assertTrue(TaskRunner.canCraftStonePickaxe(3, pack.count(Items.STICK), pack.count(Items.BIRCH_PLANKS),
            pack.count(Items.BIRCH_LOG), true));
    }

    @Test void supplyStopNeedsAWitnessAndCannotRearmAtTheSameDeparture() {
        var stock = supply(kit(4, 2, 3));
        var at = new BlockPos(3, 62, 4);
        assertNull(stock.nearby(111, 0, () -> null, () -> null));
        var coal = stock.nearby(111, 0, () -> at.east(3), () -> fail("prefer a known coal face"));
        assertEquals(TaskKind.MINE_ORE, coal.kind());
        var departure = new PassageLighting.Departure();
        var job = new Task("fuel", coal.kind(), coal.target(), coal.count(), coal.site(), true, "local");
        var route = new Task("cave", TaskKind.EXPLORE_CAVE, "iron", -45, null, true, "local");
        assertSame(job, departure.begin(job, at, 20));
        assertTrue(departure.active(job));
        assertFalse(departure.active(route));
        assertFalse(departure.due(at.east(6), 300));
        assertTrue(departure.due(at.east(11), 300));
        assertTrue(departure.due(at, 420));
        assertFalse(departure.eligible(route, false, at, 2000));
        assertTrue(departure.eligible(route, false, at.east(20), 2000));
        departure.reset();
        assertTrue(departure.eligible(route, false, at, 2000));
    }

    @Test void aWoodenPickDoesNotMaskMissingStoneToolsOnAnUndergroundApproach() {
        var route = new Task("trip", TaskKind.EXPLORE, "seek:underground:lava approach", 24, null, true, "local");
        var pack = kit(2, 3, 2);
        pack.setStack(5, new ItemStack(Items.WOODEN_PICKAXE));
        pack.setStack(8, new ItemStack(Items.COBBLESTONE, 8));
        var feet = new BlockPos(4, -54, 2);
        var step = new Pathfinder.Step(feet, feet.east(), Pathfinder.MoveKind.DIG_WALK,
            List.of(feet.east(), feet.east().up()), List.of(), 50);
        var plan = new Pathfinder.Plan(List.of(step), true, step.to(), false);
        var sight = new Perception(null, false);
        assertFalse(PassageLighting.rockAhead(plan, feet, sight::getObserved));
        sight.recordObserved(feet.east(), Blocks.DIRT.getDefaultState(), false);
        assertFalse(PassageLighting.rockAhead(plan, feet, sight::getObserved));
        sight.recordObserved(feet.east().up(), Blocks.DEEPSLATE.getDefaultState(), false);
        assertTrue(PassageLighting.rockAhead(plan, feet, sight::getObserved));
        assertFalse(PassageLighting.rockAhead(plan, feet.west(8), sight::getObserved));
        assertTrue(PassageLighting.needsSpare(route, -54, pack, List.of(), 8));
        assertFalse(PassageLighting.needsSpare(route, -54, pack, List.of(order(TaskKind.MINE_STONE, "stone", 6)), 8));
        assertFalse(PassageLighting.needsSpare(route, -54, pack, List.of(order(TaskKind.CRAFT, "shield", 1)), 8));
        assertTrue(PassageLighting.supplyWindow(route, 0, 9));
        var handler = new PlayerScreenHandler(pack, false, null);
        assertNull(CraftCapacity.nextStep(pack, handler, RecipeId.STONE_PICKAXE, 1, true, false).blocker());
        pack.setStack(20, new ItemStack(Items.STONE_PICKAXE));
        assertFalse(PassageLighting.needsSpare(route, -54, pack, List.of(), 8));
        assertFalse(PassageLighting.needsSpare(order(TaskKind.EXPLORE, "seek:surface:forest", 24),
            -54, pack, List.of(), 8));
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
