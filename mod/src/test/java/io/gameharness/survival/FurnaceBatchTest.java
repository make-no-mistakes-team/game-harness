package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.FurnaceBatch.Action.*;
import static org.junit.jupiter.api.Assertions.*;

final class FurnaceBatchTest {
    @Test void anIdleBatchMustBeFullySuppliedFromThePack() {
        assertTrue(FurnaceBatch.supplied(8, 0, 8, 10, true));
        assertTrue(FurnaceBatch.supplied(8, 3, 5, 5, true));
        assertFalse(FurnaceBatch.supplied(8, 3, 4, 8, true));
        assertFalse(FurnaceBatch.supplied(8, 3, 8, 4, true));
        assertFalse(FurnaceBatch.supplied(8, 3, 8, 8, false));
        assertFalse(FurnaceBatch.supplied(8, 8, 8, 8, true));
    }

    @Test
    void resumeAnInterruptedFirstLoadOnceOnlyWithTheOriginalInputIntact() {
        var empty = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        var load = new FurnaceBatch.FirstLoad();
        load.started(3);
        assertFalse(load.retry(empty, 3, 1, false));
        assertFalse(load.retry(empty, 2, 10, false));
        assertFalse(load.retry(empty, 3, 10, true));
        assertFalse(load.retry(new FurnaceBatch(0, 1, 0, 0, 0, 200), 3, 10, false));
        assertTrue(load.retry(empty, 3, 10, false));
        load.started(3);
        assertFalse(load.retry(empty, 3, 20, false));
    }

    @Test
    void charcoalHandsItsEmptyFurnaceToIronButNotToAnotherSiteOrAnUnfundedOrder() {
        var site = new BlockPos(2, 1, 0);
        var iron = new Task("a", TaskKind.SMELT, "iron_ingot", 4, null, true, "model");
        assertTrue(TaskRunner.reuseFurnace(iron, site, 5, 0));
        assertFalse(TaskRunner.reuseFurnace(iron, site, 0, 0));
        assertFalse(TaskRunner.reuseFurnace(iron, site, 5, 4));
        assertFalse(TaskRunner.reuseFurnace(new Task("b", TaskKind.SMELT, "iron_ingot", 4,
            site.up(), true, "model"), site, 5, 0));
        assertFalse(TaskRunner.reuseFurnace(new Task("c", TaskKind.CRAFT, "bucket", 1,
            null, true, "model"), site, 5, 0));
        var emptied = new FurnaceBatch(0, 0, 90, 0, 0, 200);
        assertEquals(LOAD, emptied.action(false));
        assertEquals(new FurnaceBatch.Load(4, 1, 0), emptied.plan(4, 5, 4, 1600));
    }

    @Test
    void aRevisedIronGoalUsesOneFireAndOneReceiptEvenIfFourAreAlreadyCooked() {
        var four = new Task("a", TaskKind.SMELT, "iron_ingot", 4, null, true, "model");
        var five = new Task("b", TaskKind.SMELT, "raw_iron", 5, null, true, "model");
        var bucket = new Task("c", TaskKind.CRAFT, "bucket", 1, null, true, "model");
        var after = new Task("d", TaskKind.SMELT, "iron_ingot", 5, null, true, "model");
        var queue = new ArrayDeque<Task>();
        var change = new OrderLedger().admit(null, false, queue, List.of(four, five, bucket, after),
            false, null, 0, 1, ignored -> false, ignored -> {});
        assertTrue(change.admission().accepted());
        var order = queue.removeFirst();
        assertEquals(5, order.count());
        assertArrayEquals(new Task[] {bucket, after}, queue.toArray(), "Later replenishment follows consumption");

        var output = new FurnaceBatch.Output();
        var hot = new FurnaceBatch(0, 4, 815, 0, 0, 200);
        int extra = hot.extension(output.remaining(order.count(), 0), 7, 64);
        assertEquals(1, extra);
        assertEquals(0, hot.extension(4, 7, 64), "A spare raw stack is not permission to smelt it");
        assertEquals(0, hot.extension(5, 0, 64));
        assertEquals(0, hot.extension(5, 1, 4));
        var topUp = hot.plan(extra, 7, 3, 1600);
        assertEquals(new FurnaceBatch.Load(1, 0, 4), topUp);
        assertFalse(hot.confirmsLoad(topUp, 7, 6), "A missing raw item is not proof of loading");
        assertFalse(new FurnaceBatch(1, 0, 785, 0, 1, 200).confirmsLoad(topUp, 7, 6));
        assertTrue(new FurnaceBatch(1, 4, 785, 0, 1, 200).confirmsLoad(topUp, 7, 6));
        assertEquals(0, output.collected());
        output.expect(5, 0);
        assertFalse(output.reconcileEmpty(4));
        assertTrue(output.reconcileEmpty(5));
        assertEquals(5, output.collected());
        assertEquals(0, output.remaining(order.count(), 5));
    }

    @Test
    void consecutiveMeatsShareHeatButNotTheirOutputCounts() {
        var mutton = new Task("a", TaskKind.SMELT, "mutton", 2, null, true, "model");
        var pork = new Task("b", TaskKind.SMELT, "porkchop", 3, null, true, "model");
        assertFalse(TaskRunner.sameSmelt(mutton, pork));
        var hot = new FurnaceBatch(0, 0, 1090, 0, 0, 200);
        assertEquals(new FurnaceBatch.Load(3, 0, 0), hot.plan(pork.count(), 3, 0, 0));
        var scarce = new FurnaceBatch(0, 2, 230, 0, 0, 200);
        assertEquals(1, scarce.extension(6, 4, 64));
        assertEquals(0, new FurnaceBatch(0, 2, 0, 0, 0, 200).extension(6, 4, 64));
    }

    @Test
    void oneLogCanFundTheRestWithoutConvertingTheOnlyInputOrIgnoringResidualHeat() {
        assertTrue(FurnaceBatch.needsPlanks(5, 5, 0, true, 0));
        assertFalse(FurnaceBatch.needsPlanks(4, 4, 4, true, 0));
        assertFalse(FurnaceBatch.needsPlanks(1, 1, 0, true, 0));
        assertFalse(FurnaceBatch.needsPlanks(1, 8, 0, false, 450));
        assertTrue(FurnaceBatch.needsPlanks(3, 1, 0, false, 450));
    }

    @Test
    void anEmptyPlacementOrStagedClickIsNeverTimePaidForCooking() {
        var empty = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        var plan = new FurnaceBatch.Load(14, 2, 0);
        assertEquals(LOAD, empty.action(false));
        assertEquals(EMPTY, empty.action(true));
        assertFalse(empty.confirmsLoad(plan, 14, 14));
        assertEquals(0, empty.nextCheckTicks());
        var staged = new FurnaceBatch(14, 0, 0, 3200, 0, 200);
        assertFalse(staged.confirmsLoad(plan, 14, 0));
        assertEquals(SYNC, staged.action(true));
        assertEquals(OCCUPIED, staged.action(false));
        assertEquals(0, staged.nextCheckTicks());
        var lit = new FurnaceBatch(14, 0, 1594, 1600, 7, 200);
        assertFalse(lit.confirmsLoad(plan, 14, 3));
        assertEquals(OCCUPIED, lit.action(false), "A different task cannot inherit another batch's timer");
        assertTrue(lit.confirmsLoad(plan, 14, 0));
        assertEquals(2793, lit.nextCheckTicks());
    }

    @Test
    void interruptionAndALateLastItemRequireRecheckingRawAndFuelBeforePacking() {
        var interrupted = new FurnaceBatch(9, 5, 600, 1600, 1, 200);
        assertEquals(CHECK_LATER, interrupted.action(true));
        assertEquals(1799, interrupted.nextCheckTicks());
        var lastIron = new FurnaceBatch(1, 13, 410, 0, 191, 200);
        assertEquals(CHECK_LATER, lastIron.action(true));
        assertEquals(9, lastIron.nextCheckTicks());
        var ready = new FurnaceBatch(0, 14, 401, 0, 0, 200);
        assertEquals(UNLOAD, ready.action(true));
        assertEquals(0, ready.nextCheckTicks());
        assertFalse(FurnaceBatch.confirmsCollection(false, 14, 3, 17));
        assertFalse(FurnaceBatch.confirmsCollection(true, 14, 3, 8));
        assertTrue(FurnaceBatch.confirmsCollection(true, 14, 3, 17));
        assertFalse(FurnaceBatch.confirmsCollection(true, 14, 3, 18), "An unrelated gain is not an exact transfer");
        var mutton = new FurnaceBatch(1, 0, 297, 0, 4, 200);
        assertEquals(196, mutton.nextCheckTicks());
    }

    @Test
    void campCollectionCanOverlapANewlyFinishedIngotButNotLeaveOldOutputBehind() {
        var before = new FurnaceBatch(3, 4, 800, 0, 198, 200);
        var next = new FurnaceBatch(2, 1, 795, 0, 3, 200);
        assertTrue(next.confirmsTake(before, 2, 6));
        assertFalse(next.confirmsTake(before, 2, 5));
        assertFalse(new FurnaceBatch(3, 1, 799, 0, 199, 200).confirmsTake(before, 2, 6));
        assertFalse(new FurnaceBatch(2, 0, 795, 0, 3, 200).confirmsTake(before, 2, 6));
    }

    @Test
    void swappingAndEatingDoNotUndoThePaidOutputOrRequireAnotherFurnaceVisit() {
        var output = new FurnaceBatch.Output();
        output.expect(2, 0);
        output.countMeals(0);
        assertTrue(output.confirmMove(2, 2));
        assertTrue(output.reconcileEmpty(1), "A bite after the confirmed transfer cannot invalidate it");
        assertEquals(2, output.collected());
        assertEquals(0, output.remaining(2, 1));
        assertFalse(FurnaceBatch.Output.stocked(2, 1), "an eaten meal is outside the backpack quota");
        assertTrue(FurnaceBatch.Output.stocked(2, 2));
        assertFalse(output.confirmMove(2, 2), "The same output cannot be credited twice");
    }

    @Test
    void heldIngotsCountOnceAndAnInterruptedTransferNeedsExactEvidence() {
        var output = new FurnaceBatch.Output();
        output.expect(7, 2);
        assertFalse(output.reconcileEmpty(2));
        assertFalse(output.reconcileEmpty(10));
        assertTrue(output.reconcileEmpty(9));
        assertEquals(7, output.collected());
        assertEquals(2, output.remaining(11, 9));
        assertTrue(output.reconcileEmpty(9));
        assertEquals(7, output.collected());
    }

    @Test
    void limitedSpaceAndMixedMealsKeepIndependentOutputReceipts() {
        var output = new FurnaceBatch.Output();
        output.expect(3, 0);
        output.countMeals(1); // Another cooked meat was already in the pack.
        assertTrue(output.confirmMove(2, 1));
        assertFalse(output.reconcileEmpty(1));
        output.expect(2, 0); // Last portion was eaten while making space.
        output.countMeals(1);
        assertTrue(output.confirmMove(2, 2));
        assertEquals(1, output.remaining(5, 3));
        output.expect(1, 0); // A different meat in the same food task.
        output.countMeals(3);
        assertTrue(output.confirmMove(2, 1));
        assertEquals(0, output.remaining(5, 4));
        assertEquals(4, output.collected());
    }

    @Test
    void returnedFuelAndRawInputDoNotCountAsOutputEvenWhenTheFuelIsCharcoal() {
        var output = new FurnaceBatch.Output();
        output.expect(3, 0);
        assertTrue(output.confirmMove(1, 2));
        assertTrue(output.confirmMove(0, 1));
        assertEquals(0, output.collected());
        assertTrue(output.confirmMove(2, 3));
        assertEquals(3, output.collected());
        assertEquals(1, output.remaining(3, 2), "Charcoal reused for fuel is not carried output");
    }

    @Test
    void aReopenedBatchChecksAtFuelExhaustionAndRefuelsWithoutAddingRawInput() {
        var runningOut = new FurnaceBatch(9, 5, 42, 0, 123, 200);
        assertEquals(42, runningOut.nextCheckTicks());
        var cold = new FurnaceBatch(9, 5, 0, 0, 0, 200);
        assertEquals(REFUEL, cold.action(true));
        assertEquals(0, cold.nextCheckTicks());
        assertEquals(new FurnaceBatch.Load(0, 2, 14), cold.plan(14, 64, 10, 1600));
        assertEquals(new FurnaceBatch.Load(0, 6, 14), cold.plan(1, 0, 7, 300));
        assertNull(cold.plan(14, 64, 0, 0));
    }

    @Test
    void aLoadIsBoundedByOneActualInputAndFuelStackIncludingOddPlankCounts() {
        var empty = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        assertEquals(new FurnaceBatch.Load(14, 2, 0), empty.plan(14, 14, 2, 1600));
        assertEquals(new FurnaceBatch.Load(8, 1, 0), empty.plan(14, 14, 1, 1600));
        assertEquals(new FurnaceBatch.Load(3, 2, 0), empty.plan(14, 3, 10, 300));
        assertEquals(new FurnaceBatch.Load(4, 3, 0), empty.plan(14, 14, 3, 300));
        assertEquals(new FurnaceBatch.Load(1, 2, 0), empty.plan(1, 1, 2, 100));
        assertNull(empty.plan(1, 1, 1, 100));
        assertNull(empty.plan(1, 0, 8, 1600));
        var hot = new FurnaceBatch(0, 0, 430, 0, 0, 200);
        assertEquals(new FurnaceBatch.Load(2, 0, 0), hot.plan(2, 2, 0, 0));
    }
}
