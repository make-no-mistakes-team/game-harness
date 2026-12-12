package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.Deque;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ProgressMonitorTest {
    @Test
    void detectsUndergroundSquareLoopEvenWhileMovingEverySecond() {
        Deque<ProgressMonitor.Sample> history = new ArrayDeque<>();
        int[][] square = {{5, 35, 561}, {5, 36, 555}, {1, 32, 561}, {0, 32, 555}};
        for (int sec = 0; sec < 50; sec++) {
            int[] p = square[(sec / 4) & 3];
            history.addLast(new ProgressMonitor.Sample(
                14000 + sec * 20, p[0], p[1], p[2], 12345,
                "gather_food", "detouring around overhead hazard", false
            ));
        }
        ProgressMonitor.LoopMetrics metrics = ProgressMonitor.analyzeLoop(history, 45);
        assertTrue(metrics.loopDetected(), "Expected 6x6 square loop to be flagged");
        assertTrue(metrics.bboxSpan() <= 16);
    }

    @Test
    void ignoresStraightLineTravelAndLegitimateFurnaceWaits() {
        Deque<ProgressMonitor.Sample> travel = new ArrayDeque<>();
        for (int sec = 0; sec < 50; sec++) {
            travel.addLast(new ProgressMonitor.Sample(
                1000 + sec * 20, sec * 2, 68, 0, 999,
                "explore", "exploring terrain", false
            ));
        }
        assertFalse(ProgressMonitor.analyzeLoop(travel, 45).loopDetected());

        Deque<ProgressMonitor.Sample> smelting = new ArrayDeque<>();
        for (int sec = 0; sec < 50; sec++) {
            smelting.addLast(new ProgressMonitor.Sample(
                2000 + sec * 20, 10, 64, 10, 999,
                "smelt", "waiting for furnace", true
            ));
        }
        assertFalse(ProgressMonitor.analyzeLoop(smelting, 45).loopDetected());
    }

    @Test
    void macroLoopDetectsMultiMinuteRegionStallAndRepeatedFailures() {
        Deque<ProgressMonitor.MacroSample> history = new ArrayDeque<>();
        for (int i = 0; i < 24; i++) {
            history.addLast(new ProgressMonitor.MacroSample(
                10000 + i * 200, (i % 5) * 3, -40 + (i % 3), (i % 4) * 3,
                "minecraft:overworld", 4242, "fill_water"
            ));
        }
        var receipts = java.util.List.of(
            new TaskRunner.TaskReceipt("r1", "navigate", "west", "failed", "route stuck", 13800),
            new TaskRunner.TaskReceipt("r2", "navigate", "north", "failed", "route stuck", 14100),
            new TaskRunner.TaskReceipt("r3", "navigate", "south", "failed", "route stuck", 14500)
        );
        var snap = ProgressMonitor.analyzeMacroLoop(history, receipts, 14600, 1);
        assertTrue(snap.active());
        assertEquals("repeated_navigate_failures_in_stalled_region", snap.diagnosis());
        assertEquals(3, snap.repeatedFailedCount());

        // When player changes Y level across 30+ blocks with no failures, macro loop must NOT fire
        Deque<ProgressMonitor.MacroSample> descending = new ArrayDeque<>();
        for (int i = 0; i < 24; i++) {
            descending.addLast(new ProgressMonitor.MacroSample(
                10000 + i * 200, i * 2, 60 - i * 4, 0,
                "minecraft:overworld", 4242, "dig_down"
            ));
        }
        assertFalse(ProgressMonitor.analyzeMacroLoop(descending, java.util.List.of(), 14600, 1).active());
    }

    @Test void travelWithoutMovementReplansThenReleasesTheTaskButWorkAndRealStepsResetIt() {
        var watch = new ProgressMonitor.TravelWatch();
        var none = ProgressMonitor.TravelWatch.Response.NONE;
        for (int tick = 1; tick <= 59; tick++) {
            assertEquals(none, watch.observe(true, 1, -24, (tick % 2) * 0.1));
        }
        assertEquals(ProgressMonitor.TravelWatch.Response.REPLAN, watch.observe(true, 1, -24, 0));
        for (int tick = 61; tick <= 119; tick++) assertEquals(none, watch.observe(true, 1, -24, 0));
        assertEquals(ProgressMonitor.TravelWatch.Response.ABANDON, watch.observe(true, 1, -24, 0));
        for (int tick = 0; tick < 220; tick++) {
            assertEquals(none, watch.observe(false, 1, -24, 0));
            assertEquals(none, watch.observe(true, 1, -24, 0));
        }
        for (int tick = 0; tick < 200; tick++) assertEquals(none, watch.observe(true, 1, -24 - tick / 40, 0));
    }

    @Test
    void lavaEscapeSelectsAdjacentSolidRimInsteadOfPouringIntoLava() {
        net.minecraft.util.math.BlockPos feet = new net.minecraft.util.math.BlockPos(10, -30, 10);
        net.minecraft.util.math.BlockPos rim = feet.north();
        net.minecraft.util.math.BlockPos chosen = SurvivalReflexes.findLavaEscapeWaterSupport(
            feet,
            p -> p.equals(rim),
            p -> p.equals(feet) || p.equals(feet.down())
        );
        assertEquals(rim, chosen, "Must aim at adjacent solid rim block when standing inside lava");
    }
}
