package io.gameharness.survival;

import org.junit.jupiter.api.Test;

import static io.gameharness.survival.FurnaceBatch.Action.*;
import static org.junit.jupiter.api.Assertions.*;

final class FurnaceBatchTest {
    @Test
    void anEmptyPlacementOrStagedClickIsNeverTimePaidForCooking() {
        var empty = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        var plan = new FurnaceBatch.Load(14, 2);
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
        var mutton = new FurnaceBatch(1, 0, 297, 0, 4, 200);
        assertEquals(196, mutton.nextCheckTicks());
    }

    @Test
    void aReopenedBatchChecksAtFuelExhaustionAndRefuelsWithoutAddingRawInput() {
        var runningOut = new FurnaceBatch(9, 5, 42, 0, 123, 200);
        assertEquals(42, runningOut.nextCheckTicks());
        var cold = new FurnaceBatch(9, 5, 0, 0, 0, 200);
        assertEquals(REFUEL, cold.action(true));
        assertEquals(0, cold.nextCheckTicks());
        assertEquals(new FurnaceBatch.Load(0, 2), cold.plan(14, 64, 10, 1600));
        assertEquals(new FurnaceBatch.Load(0, 6), cold.plan(1, 0, 7, 300));
        assertNull(cold.plan(14, 64, 0, 0));
    }

    @Test
    void aLoadIsBoundedByOneActualInputAndFuelStackIncludingOddPlankCounts() {
        var empty = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        assertEquals(new FurnaceBatch.Load(14, 2), empty.plan(14, 14, 2, 1600));
        assertEquals(new FurnaceBatch.Load(8, 1), empty.plan(14, 14, 1, 1600));
        assertEquals(new FurnaceBatch.Load(3, 2), empty.plan(14, 3, 10, 300));
        assertEquals(new FurnaceBatch.Load(4, 3), empty.plan(14, 14, 3, 300));
        assertEquals(new FurnaceBatch.Load(1, 2), empty.plan(1, 1, 2, 100));
        assertNull(empty.plan(1, 1, 1, 100));
        assertNull(empty.plan(1, 0, 8, 1600));
        var hot = new FurnaceBatch(0, 0, 430, 0, 0, 200);
        assertEquals(new FurnaceBatch.Load(2, 0), hot.plan(2, 2, 0, 0));
    }
}
