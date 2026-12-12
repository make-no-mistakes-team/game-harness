package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import io.gameharness.survival.TaskRunner.Task;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

class TaskPolicyTest {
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
