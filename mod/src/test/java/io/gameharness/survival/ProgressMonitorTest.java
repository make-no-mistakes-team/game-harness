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
}
