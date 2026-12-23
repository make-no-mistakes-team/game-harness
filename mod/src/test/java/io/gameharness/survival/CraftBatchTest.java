package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class CraftBatchTest {
    private static Task order(TaskKind kind, String target, int count) {
        return new Task(kind + "-" + count, kind, target, count, null, true, "model");
    }

    @Test void fundedPicksMoveAheadOfAnAlreadyCoveredStoneStopWithoutCancellingIt() {
        Task trip = order(EXPLORE_CAVE, "iron", 16);
        Task reserve = order(MINE_STONE, "stone", 14);
        Task picks = order(CRAFT, "stone_pickaxe", 2);
        var pending = new ArrayDeque<>(List.of(trip, reserve, picks));
        assertEquals(1, TaskRunner.replacementPick(pending, 10, 19).count());
        assertEquals(List.of(trip, reserve, picks), List.copyOf(pending));
        assertSame(picks, TaskRunner.replacementPick(pending, 11, 20));
        assertEquals(List.of(trip, reserve), List.copyOf(pending));
    }

    @Test void anAppendedQuotaCanJoinTheInterruptedTripButCannotSpendAnotherRecipesStock() {
        Task trip = order(DIG_DOWN, "coal", 24);
        Task furnace = order(CRAFT, "furnace", 1);
        Task three = order(CRAFT, "stone_pickaxe", 3);
        Task four = order(CRAFT, "stone_pickaxe", 4);
        var pending = new ArrayDeque<>(List.of(trip, three, furnace, four));
        var batch = new CraftBatch();
        batch.interrupt(trip);
        Task replacement = TaskRunner.replacementPick(new ArrayDeque<>(), 10, 64);
        assertSame(three, batch.extend(replacement, pending, 64));
        assertSame(three, batch.extend(three, pending, 64));
        assertEquals(List.of(trip, furnace, four), List.copyOf(pending));
    }

    @Test void urgentToolReplacementCannotClaimADependentSpare() {
        Task trip = order(MINE_ORE, "iron", 5);
        Task picks = new Task("picks", CRAFT, "stone_pickaxe", 3, null, true, "model", trip.id());
        var pending = new ArrayDeque<>(List.of(trip, picks));
        Task repair = TaskRunner.replacementPick(pending, 10, 64);
        assertEquals("local", repair.source());
        assertEquals(1, repair.count());
        assertEquals(List.of(trip, picks), List.copyOf(pending));
    }

    @Test void adjacentInventoryQuotasTakeTheMaximumAndStopAtConsumption() {
        Task one = order(CRAFT, "stone_pickaxe", 1);
        Task two = order(CRAFT, "stone_pickaxe", 2);
        Task three = order(CRAFT, "stone_pickaxe", 3);
        Task dig = order(DIG_DOWN, "coal", 24);
        var pending = new ArrayDeque<>(List.of(three, two, dig, one));
        assertSame(three, CraftBatch.merge(one, pending));
        assertEquals(List.of(dig, one), List.copyOf(pending));
    }

    @Test void tableStaysAvailableOnlyDuringTheSameNearbyResumedWork() {
        Task trip = order(EXPLORE_CAVE, "iron", 16);
        Task picks = order(CRAFT, "stone_pickaxe", 2);
        var batch = new CraftBatch();
        assertFalse(batch.resume(picks, trip, 20));
        batch.interrupt(trip);
        assertTrue(batch.resume(picks, trip, 40));
        assertTrue(batch.nearby(trip, 130, 9));
        assertFalse(batch.nearby(trip, 130, 25));
        assertFalse(batch.nearby(order(EXPLORE_CAVE, "iron", 16), 130, 4));
        assertFalse(batch.nearby(trip, 240, 1));
        batch.clear();
        assertFalse(batch.nearby(trip, 132, 4));
    }

    @Test void carriedCatchCanSettleBeforePackingForTheFollowingRecipe() {
        var batch = new CraftBatch();
        Task pick = order(CRAFT, "stone_pickaxe", 1);
        Task catchFood = order(GATHER_FOOD, "food", 5);
        Task stove = order(CRAFT, "furnace", 1);
        var pending = new ArrayDeque<>(List.of(catchFood, stove));
        assertTrue(batch.resume(pick, pending, 20, false));
        assertTrue(batch.nearby(catchFood, 21, 4));
        assertFalse(batch.nearby(catchFood, 22, 4), "pack before an actual hunt");
        assertEquals(List.of(catchFood, stove), List.copyOf(pending));
        assertFalse(batch.resume(pick, new ArrayDeque<>(List.of(catchFood, order(DIG_DOWN, "stone", 16))), 30, true));
    }

    @Test void nearbyStoneCutsCanSupplyTheNextRecipeWithoutASecondPlacement() {
        var batch = new CraftBatch();
        Task pick = order(CRAFT, "wooden_pickaxe", 1);
        Task stone = order(MINE_STONE, "stone", 3);
        Task tool = order(CRAFT, "stone_pickaxe", 1);
        var pending = new ArrayDeque<>(List.of(stone, tool));
        assertFalse(batch.resume(pick, pending, 20, false), "pack before walking to distant stone");
        assertTrue(batch.resume(pick, pending, 20, true));
        assertTrue(batch.nearby(stone, 88, 8));
        pending.removeFirst();
        assertFalse(batch.promoteFollowUp(stone, pending, 3, 0));
        assertSame(tool, pending.getFirst());
        assertFalse(batch.nearby(stone, 88, 16));
        assertFalse(batch.nearby(stone, 166, 4));
        assertFalse(batch.nearby(order(MINE_STONE, "stone", 4), 35, 4));
    }

    @Test void delayedBatchNeedsJustTheMissingPickAndDoesNotInterruptAnUnrelatedRoute() {
        var batch = new CraftBatch();
        Task trip = order(EXPLORE_CAVE, "coal", 24);
        Task reserve = order(MINE_STONE, "stone", 12);
        Task three = order(CRAFT, "stone_pickaxe", 3);
        var pending = new ArrayDeque<>(List.of(reserve, three));
        batch.interrupt(trip);
        assertTrue(batch.resume(order(CRAFT, "stone_pickaxe", 2), trip, 40));
        assertFalse(batch.promoteFollowUp(trip, pending, 15, 3));
        assertFalse(batch.promoteFollowUp(trip, pending, 14, 2));
        assertFalse(batch.promoteFollowUp(order(DIG_DOWN, "coal", 24), pending, 15, 2));
        assertTrue(batch.promoteFollowUp(trip, pending, 15, 2));
        assertEquals(List.of(three, trip, reserve), List.copyOf(pending));
        assertFalse(batch.nearby(trip, 55, 1));
    }

    @Test void staleOrUnrelatedPlansDoNotKeepTemporaryTablesOut() {
        var batch = new CraftBatch();
        Task trip = order(DIG_DOWN, "iron", 16);
        Task picks = order(CRAFT, "stone_pickaxe", 2);
        batch.interrupt(trip);
        assertFalse(batch.resume(picks, order(NAVIGATE, "camp", 1), 40));
        assertFalse(batch.nearby(trip, 41, 1));
        batch.interrupt(trip);
        assertFalse(batch.resume(order(CRAFT, "furnace", 1), trip, 40));
    }

    @Test void aRepickTriesToKeepTheNextTreadClear() {
        BlockPos feet = new BlockPos(0, 40, 0);
        assertTrue(WorkstationPlacement.inDescent(feet, feet.east().down(), 1, 0));
        assertTrue(WorkstationPlacement.inDescent(feet, feet.north(), 0, -1));
        assertFalse(WorkstationPlacement.inDescent(feet, feet.west().up(), 1, 0));
        assertFalse(WorkstationPlacement.inDescent(feet, feet.south(), 1, 0));
        assertFalse(WorkstationPlacement.inDescent(feet, feet.north(), 0, 0));
    }
}
