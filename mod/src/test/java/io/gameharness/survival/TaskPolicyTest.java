package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import io.gameharness.survival.TaskRunner.Task;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

class TaskPolicyTest {
    @Test void clearanceIsAnObservedCellStateEvenIfTheInventoryAlreadyContainsTheMaterial() {
        VanillaTags.load();
        Task work = new Task("room", CLEAR_BLOCK, "deepslate", 1, new BlockPos(2, 67, 1), true, "model");
        var empty = net.minecraft.block.Blocks.AIR.getDefaultState();
        var rock = net.minecraft.block.Blocks.DEEPSLATE.getDefaultState();
        var other = net.minecraft.block.Blocks.COBBLED_DEEPSLATE.getDefaultState();
        assertEquals("checking", TaskPolicy.clearance(work, empty, false));
        assertEquals("checking", TaskPolicy.clearance(work, null, false));
        assertEquals("cut", TaskPolicy.clearance(work, rock, true));
        assertEquals("blocked", TaskPolicy.clearance(work, other, true));
        assertEquals("clear", TaskPolicy.clearance(work, empty, true));
    }

    @Test void criticallyHurtPlayersNeedAFoodLeadBeforeStartingAnOptionalBatch() {
        Task fuel = new Task("fuel", SMELT, "charcoal", 2, null, true, "model");
        Task meal = new Task("meal", SMELT, "cooked_chicken", 2, null, true, "model");
        assertTrue(TaskPolicy.deferBatch(fuel, 2, 16, 0, 0));
        assertFalse(TaskPolicy.deferBatch(fuel, 2, 16, 0, 2));
        assertFalse(TaskPolicy.deferBatch(fuel, 2, 20, 0, 0));
        assertFalse(TaskPolicy.deferBatch(fuel, 18, 12, 0, 0));
        assertFalse(TaskPolicy.deferBatch(meal, 2, 16, 0, 0));
    }

    @Test void contiguousCraftsShareAnAffordableIronBatchWithoutSmeltingForAnUnfundedItem() {
        int bucket = TaskPolicy.fundedIron(0, 6, 3, 1);
        assertEquals(4, TaskPolicy.fundedIron(bucket, 6, 1, 1));
        assertEquals(3, TaskPolicy.fundedIron(bucket, 6, 4, 1));
        assertEquals(3, TaskPolicy.fundedIron(bucket, 6, 1, -1));
        assertEquals(6, TaskPolicy.fundedIron(bucket, 6, 3, Integer.MAX_VALUE));
    }

    @Test void delayedWaterOrderSearchesLocallyInsteadOfBacktrackingButKeepsNearbyCliffLeads() {
        Task spring = new Task("a", FILL_WATER, "water", 1, new BlockPos(10, 62, 20), true, "model");
        assertNull(TaskPolicy.localWaterOrder(spring, 80, 20).pos());
        assertSame(spring, TaskPolicy.localWaterOrder(spring, 10, 13));
        Task waypoint = new Task("b", NAVIGATE, "water", 2, spring.pos(), true, "model");
        assertSame(waypoint, TaskPolicy.localWaterOrder(waypoint, 90, 30));
    }

    @Test void appendedRefillWaitsForCookingAndCraftingButNotADeepDescent() {
        var q = new ArrayDeque<Task>();
        var stop = new TaskPolicy.WaterStop();
        Task meal = new Task("a", SMELT, "raw_meat", 6, null, true, "model");
        Task light = new Task("b", CRAFT, "torch", 20, null, true, "model");
        Task cave = new Task("c", EXPLORE_CAVE, "lava", -54, null, true, "model");
        Task water = new Task("d", FILL_WATER, "water", 1, new BlockPos(8, 55, 11), true, "model");
        Task pick = new Task("f", CRAFT, "stone_pickaxe", 4, null, true, "model");
        q.add(light);
        q.add(cave);
        stop.appended(cave, water);
        q.addLast(water);
        q.addLast(pick);
        assertNull(stop.due(q, meal, 49));
        assertNull(stop.due(q, null, 49));
        assertSame(light, q.removeFirst());
        assertNull(stop.due(q, light, 49));
        assertSame(water, stop.due(q, null, 49));
        assertArrayEquals(new Task[] {cave, water, pick}, q.toArray());
        stop.promote(q, null);
        assertArrayEquals(new Task[] {water, cave, pick}, q.toArray());
        assertTrue(stop.detour(q.removeFirst()));
        assertNull(stop.due(q, null, 49));
    }

    @Test void cavePreferenceNeverAuthorizesAReorderedRefillOrADeepLightingBudget() {
        var water = new Task("w", FILL_WATER, "water", 1, null, true, "model");
        var q = new ArrayDeque<Task>();
        q.addLast(water);
        for (String target : new String[] {"iron", "coal", "branch:iron", "branch:coal"}) {
            var stop = new TaskPolicy.WaterStop();
            var survey = new Task("c", EXPLORE_CAVE, target, 16, null, true, "model");
            stop.appended(survey, water);
            assertNull(stop.due(q, survey, 78));
            assertEquals(0, PassageLighting.descent(survey, 78));
        }
    }

    @Test void lateWaterCanPauseAnActiveStairOnlyWhileTheReturnWouldStillBeExpensive() {
        var q = new ArrayDeque<Task>();
        var stop = new TaskPolicy.WaterStop();
        Task stair = new Task("a", DIG_DOWN, "stone", 1, new BlockPos(0, -30, 0), true, "model");
        Task water = new Task("b", FILL_WATER, "water", 1, null, true, "model");
        stop.appended(stair, water);
        q.addLast(water);
        assertNull(stop.due(q, stair, -27));
        assertSame(water, stop.due(q, stair, 5));
        stop.promote(q, stair);
        assertArrayEquals(new Task[] {water, stair}, q.toArray());
        q.removeFirst();
        Task resumed = q.removeFirst();
        Task retry = new Task("c", FILL_WATER, "water", 1, BlockPos.ORIGIN, true, "model");
        stop.appended(resumed, retry);
        q.addLast(retry);
        assertNull(stop.due(q, resumed, 4), "another reply must not keep restarting the staircase");
    }

    @Test void failedAutoCraftWaitsForRoomAndNeverHijacksARecoveryRoute() {
        var gate = new TaskPolicy.Workspace();
        gate.failed(1);
        assertFalse(gate.available(0));
        assertFalse(gate.available(1));
        assertTrue(gate.available(5));
        assertTrue(TaskPolicy.recoveryRoute(new Task("a", NAVIGATE, "back to stairs", 1, BlockPos.ORIGIN, true, "model")));
        assertTrue(TaskPolicy.recoveryRoute(new Task("b", CLEAR_INVENTORY, "clutter", 4, null, true, "model")));
        assertFalse(TaskPolicy.recoveryRoute(new Task("c", DIG_DOWN, "stone", -54, null, true, "model")));
    }

    @Test void missingInputsBlockTablePlacementButAllowFundedIntermediates() {
        String[] pick = {"iii", " s ", " s "};
        assertEquals("iron_ingot 2/3", TaskPolicy.missingIngredient(pick, true, true, 1, 0, 0, 0, 2, 0, 0, 0));
        assertNotNull(TaskPolicy.missingIngredient(pick, true, false, 1, 0, 0, 0, 3, 0, 0, 0));
        assertNull(TaskPolicy.missingIngredient(pick, true, false, 1, 2, 0, 0, 3, 0, 0, 0));
        assertEquals("flint", TaskPolicy.missingIngredient(new String[]{"if"}, false, false, 0, 0, 0, 0, 1, 0, 0, 0));
    }

    @Test void brokenFurnaceIsNotCollectedJustBecauseItsDropDisappeared() {
        var claim = new PickupClaim(BlockPos.ORIGIN, 1, 100);
        assertEquals(PickupClaim.Result.APPROACH, claim.observe(104, 1, null, false));
        assertEquals(PickupClaim.Result.WAIT, claim.observe(108, 1, BlockPos.ORIGIN.east(), true));
        assertEquals(BlockPos.ORIGIN.east(), claim.target());
        assertEquals(PickupClaim.Result.WAIT, claim.observe(114, 1, null, true));
        assertEquals(PickupClaim.Result.COLLECTED, claim.observe(115, 2, null, true));
    }

    @Test void occludedFlintKeepsItsLastKnownPositionButCannotBlockWorkForever() {
        var claim = new PickupClaim(BlockPos.ORIGIN, 0, 100);
        claim.observe(110, 0, BlockPos.ORIGIN.west(), false);
        assertEquals(PickupClaim.Result.APPROACH, claim.observe(138, 0, null, false));
        assertEquals(BlockPos.ORIGIN.west(), claim.target());
        assertEquals(PickupClaim.Result.EXPIRED, claim.observe(142, 0, null, false));
        assertEquals(PickupClaim.Result.EXPIRED, claim.observe(191, 0, BlockPos.ORIGIN, false));
    }

    @Test void aMissingFurnaceIsActionableOnlyWithMaterialOrAWorkingPick() {
        assertTrue(TaskPolicy.needFurnace(false, true, 0, 6, 8, false, false));
        assertTrue(TaskPolicy.needFurnace(false, true, 0, 6, 5, true, false));
        assertFalse(TaskPolicy.needFurnace(false, true, 0, 6, 5, false, false));
        assertFalse(TaskPolicy.needFurnace(true, true, 0, 6, 8, true, false));
        assertFalse(TaskPolicy.needFurnace(false, true, 6, 6, 8, true, false));
        assertFalse(TaskPolicy.needFurnace(false, true, 0, 6, 8, true, true));
    }

    @Test void delayedZombieHuntCannotOverrideSurvivalOrDisengagement() {
        assertFalse(TaskPolicy.canPursue(6, false, false, false, true, false));
        assertFalse(TaskPolicy.canPursue(20, false, false, true, true, false));
        assertFalse(TaskPolicy.canPursue(20, false, false, false, true, true));
        assertFalse(TaskPolicy.canPursue(20, true, false, false, true, false));
        assertFalse(TaskPolicy.canPursue(20, false, true, false, true, false));
        assertTrue(TaskPolicy.canPursue(20, false, false, false, true, false));
    }
}
