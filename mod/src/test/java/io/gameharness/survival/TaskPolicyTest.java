package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import io.gameharness.survival.TaskRunner.Task;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

class TaskPolicyTest {
    @Test void onlyHardFailuresCancelExplicitDependentChains() {
        Task smelt = new Task("b", SMELT, "iron_ingot", 5, null, true, "model", "a");
        Task bucket = new Task("c", CRAFT, "bucket", 1, null, true, "model", "b");
        Task fill = new Task("d", FILL_WATER, "water", 1, null, true, "model", "c");
        Task scout = new Task("e", EXPLORE, "seek:a safer bank", 0, null, true, "model");
        var q = new ArrayDeque<>(java.util.List.of(smelt, bucket, fill, scout));
        TaskPolicy.cancelDependents(q, "a", "partial");
        assertSame(smelt, q.peek(), "a partial vein can still fund a bucket");
        TaskPolicy.cancelDependents(q, "a", "replaced");
        assertSame(smelt, q.peek(), "a food diversion can pause the cut");
        TaskPolicy.cancelDependents(q, "a", "failed");
        assertArrayEquals(new Task[] {scout}, q.toArray());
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

    @Test void repeatedInsertionsAreSeparateActionsNotDuplicateInventoryTargets() {
        var q = new ArrayDeque<Task>();
        Task first = new Task("a", EYE, "insert", 1, null, true, "model");
        Task second = new Task("b", EYE, "insert", 1, null, true, "model");
        TaskPolicy.append(q, first, second);
        assertSame(second, q.peek());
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
        Task retry = new Task("e", FILL_WATER, "water", 1, water.pos().east(), true, "model");
        Task pick = new Task("f", CRAFT, "stone_pickaxe", 4, null, true, "model");
        q.add(light);
        q.add(cave);
        stop.append(q, meal, water);
        stop.append(q, meal, retry);
        TaskPolicy.append(q, meal, pick);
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

    @Test void lateWaterCanPauseAnActiveStairOnlyWhileTheReturnWouldStillBeExpensive() {
        var q = new ArrayDeque<Task>();
        var stop = new TaskPolicy.WaterStop();
        Task stair = new Task("a", DIG_DOWN, "stone", 1, new BlockPos(0, -30, 0), true, "model");
        Task water = new Task("b", FILL_WATER, "water", 1, null, true, "model");
        stop.append(q, stair, water);
        assertNull(stop.due(q, stair, -27));
        assertSame(water, stop.due(q, stair, 5));
        stop.promote(q, stair);
        assertArrayEquals(new Task[] {water, stair}, q.toArray());
        q.removeFirst();
        Task resumed = q.removeFirst();
        Task retry = new Task("c", FILL_WATER, "water", 1, BlockPos.ORIGIN, true, "model");
        stop.append(q, resumed, retry);
        assertNull(stop.due(q, resumed, 4), "another reply must not keep restarting the staircase");
        Task pour = new Task("d", USE_ITEM, "water_bucket", 1, BlockPos.ORIGIN, true, "model");
        TaskPolicy.append(q, resumed, pour);
        TaskPolicy.append(q, resumed, water);
        assertArrayEquals(new Task[] {retry, pour, water}, q.toArray());
    }

    @Test void aDelayedOrderCanRetryAnInterruptedFillButNotAnAlreadyFilledBucket() {
        var history = new TaskPolicy.History();
        Task water = new Task("a", FILL_WATER, "water", 1, BlockPos.ORIGIN, true, "model");
        Task other = new Task("b", FILL_WATER, "water", 1, null, true, "model");
        history.record(water, 120, "partial");
        assertEquals(0, history.firstPending(java.util.List.of(water), 100));
        history.record(water, 210, "completed");
        assertEquals(1, history.firstPending(java.util.List.of(other), 200));
        assertEquals(0, history.firstPending(java.util.List.of(other), 220));
    }

    @Test void newLabelsAndQueuedMaintenanceDoNotDuplicateTheSameJourney() {
        var q = new ArrayDeque<Task>();
        Task nav = new Task("a", NAVIGATE, "waypoint", 2, BlockPos.ORIGIN, true, "model");
        Task relabel = new Task("b", NAVIGATE, "upper_exit", 2, BlockPos.ORIGIN, true, "model");
        Task cave = new Task("c", EXPLORE_CAVE, "lava", -54, null, true, "model");
        Task clean = new Task("d", CLEAR_INVENTORY, "clutter", 6, null, true, "model");
        TaskPolicy.append(q, nav, relabel);
        for (Task t : java.util.List.of(cave, clean, cave, nav, cave)) TaskPolicy.append(q, nav, t);
        assertArrayEquals(new Task[] {cave, clean, nav, cave}, q.toArray());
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

    @Test void delayedPlanCannotRepeatTheSameCraftButCanIncreaseItsTarget() {
        var q = new ArrayDeque<Task>();
        Task pick = new Task("a", CRAFT, "stone_pickaxe", 1, null, true, "model");
        Task spare = new Task("b", CRAFT, "stone_pickaxe", 2, null, true, "model");
        TaskPolicy.append(q, pick, pick);
        TaskPolicy.append(q, pick, spare);
        TaskPolicy.append(q, pick, spare);
        assertArrayEquals(new Task[] {spare}, q.toArray());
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

    @Test void delayedPlanSkipsAnExhaustedVeinButNotFreshCoordinatesOrLaterConsumption() {
        var history = new TaskPolicy.History();
        Task ore = new Task("a", MINE_ORE, "iron", 12, BlockPos.ORIGIN, true, "model");
        Task smelt = new Task("b", SMELT, "iron_ingot", 3, null, true, "model");
        Task more = new Task("c", MINE_ORE, "iron", 12, BlockPos.ORIGIN.east(20), true, "model");
        history.record(ore, 101, "partial");
        history.record(smelt, 110, "completed");
        var jobs = java.util.List.of(ore, smelt, more, smelt);
        assertEquals(2, history.firstPending(jobs, 100));
        assertEquals(0, history.firstPending(jobs, 111));
        assertEquals(0, history.firstPending(java.util.List.of(more), 100));
        var q = new ArrayDeque<Task>();
        Task shield = new Task("d", CRAFT, "shield", 1, null, true, "model");
        for (Task task : java.util.List.of(smelt, shield, more, smelt, shield)) TaskPolicy.append(q, null, task);
        assertArrayEquals(new Task[] {smelt, shield, more, smelt}, q.toArray());
    }

    @Test void delayedSurveyCannotDuplicateTravelOrDiscardLaterFoodOrders() {
        var tasks = new ArrayDeque<Task>();
        Task survey = new Task("a", EXPLORE, "lava", 180, null, true, "model");
        Task food = new Task("b", USE_ITEM, "rotten_flesh", 1, null, true, "model");
        TaskPolicy.append(tasks, survey, new Task("c", EXPLORE, "lava_pool", 400, null, true, "model"));
        TaskPolicy.append(tasks, survey, food);
        TaskPolicy.append(tasks, survey, food);
        assertArrayEquals(new Task[] {food, food}, tasks.toArray());
        TaskPolicy.append(tasks, null, survey);
        TaskPolicy.append(tasks, null, survey);
        assertEquals(3, tasks.size());
        assertFalse(TaskPolicy.sameWork(new Task("a", MINE_ORE, "iron", 3, BlockPos.ORIGIN, true, "model"),
            new Task("b", MINE_ORE, "iron", 3, BlockPos.ORIGIN.up(), true, "model")));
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
