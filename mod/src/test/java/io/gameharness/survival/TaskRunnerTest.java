package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class TaskRunnerTest {
    @Test
    void replacementPickaxeNeedsATableOrEnoughWoodForBothTableAndHandles() {
        assertFalse(TaskRunner.canCraftStonePickaxe(3, 2, 0, 0, false));
        assertFalse(TaskRunner.canCraftStonePickaxe(3, 0, 0, 1, false));
        assertTrue(TaskRunner.canCraftStonePickaxe(3, 2, 0, 1, false));
        assertTrue(TaskRunner.canCraftStonePickaxe(3, 0, 2, 1, false));
        assertTrue(TaskRunner.canCraftStonePickaxe(3, 2, 0, 0, true));
        assertFalse(TaskRunner.canCraftStonePickaxe(2, 2, 4, 0, true));
    }

    @Test
    void pillarPlacementUsesTheStartingBlockEvenAfterFeetCrossTheNextBlockBoundary() {
        BlockPos base = new BlockPos(0, 62, 0);
        assertFalse(SurvivalReflexes.shouldPlaceBurrowPillarBlock(63.0, base));
        assertTrue(SurvivalReflexes.shouldPlaceBurrowPillarBlock(63.05, base));
    }

    @Test
    void surfaceTasksExtendTimeoutDuringActiveUndergroundClimbAndExploreCaveGetsDeepWindow() {
        assertTrue(TaskRunner.isSurfaceSeekingTask(TaskRunner.TaskKind.GATHER_WOOD));
        assertTrue(TaskRunner.isSurfaceSeekingTask(TaskRunner.TaskKind.GATHER_FOOD));
        assertFalse(TaskRunner.isSurfaceSeekingTask(TaskRunner.TaskKind.EXPLORE_CAVE));

        assertEquals(0, TaskRunner.effectiveActiveTicks(2500, 2500));
        assertEquals(400, TaskRunner.effectiveActiveTicks(2900, 2500));
        assertEquals(10800, TaskRunner.maxTaskTicks(TaskRunner.TaskKind.EXPLORE_CAVE, false));
        assertEquals(6000, TaskRunner.maxTaskTicks(TaskRunner.TaskKind.EXPLORE_CAVE, true));
        assertEquals(2400, TaskRunner.maxTaskTicks(TaskRunner.TaskKind.GATHER_WOOD, false));
    }

    @Test
    void lavaCavingRequiresSpareWoodReserveBeforeDescendingFromSurface() {
        assertTrue(TaskRunner.needsSpareWoodBeforeLavaCaving(64, 0));
        assertTrue(TaskRunner.needsSpareWoodBeforeLavaCaving(48, 11));
        assertFalse(TaskRunner.needsSpareWoodBeforeLavaCaving(48, 12));
        assertFalse(TaskRunner.needsSpareWoodBeforeLavaCaving(12, 0));
    }
}
