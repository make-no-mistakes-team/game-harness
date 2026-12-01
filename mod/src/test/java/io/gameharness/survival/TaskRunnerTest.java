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

    @Test
    void drownEscapeRoutesAroundSolidAquiferWallAndUnderOverhangsToBreathableAir() {
        BlockPos start = new BlockPos(0, 12, 0);
        // Solid wall at (1, 12, 0); dry tunnel lies at (2, 12, 0) reachable by swimming around z=+1
        BlockPos wall = new BlockPos(1, 12, 0);
        BlockPos dryTunnel = new BlockPos(2, 12, 0);
        BlockPos stepAround = SurvivalReflexes.findDrownEscapeStep(
            start,
            6,
            p -> p.getY() == 12 && p.getX() >= 0 && p.getX() <= 2 && p.getZ() >= 0 && p.getZ() <= 1 && !p.equals(wall),
            p -> p.equals(dryTunnel)
        );
        assertEquals(new BlockPos(0, 12, 1), stepAround);

        // Flooded overhang at (1, 12, 0): must duck down to y=11 before emerging into dry pocket at (2, 12, 0)
        BlockPos stepDown = SurvivalReflexes.findDrownEscapeStep(
            start,
            6,
            p -> p.equals(new BlockPos(0, 11, 0))
                || p.equals(new BlockPos(1, 11, 0))
                || p.equals(new BlockPos(2, 11, 0))
                || p.equals(new BlockPos(2, 12, 0)),
            p -> p.equals(new BlockPos(2, 12, 0))
        );
        assertEquals(new BlockPos(0, 11, 0), stepDown);

        // Sealed pocket with no reachable air returns null so reflex digs a ceiling air pocket
        BlockPos sealed = SurvivalReflexes.findDrownEscapeStep(
            start,
            4,
            p -> p.equals(start),
            p -> false
        );
        assertNull(sealed);
    }

    @Test
    void emergencyShelterRequiresEitherAnActiveThreatOrAbilityToRegenerate() {
        assertFalse(SurvivalReflexes.isShelterUseful(0, false, 2.0f, 10, 0));
        assertTrue(SurvivalReflexes.isShelterUseful(1, false, 2.0f, 10, 0));
        assertTrue(SurvivalReflexes.isShelterUseful(0, true, 20.0f, 10, 0));
        assertTrue(SurvivalReflexes.isShelterUseful(0, false, 8.0f, 18, 0));
        assertTrue(SurvivalReflexes.isShelterUseful(0, false, 8.0f, 10, 2));
        assertFalse(SurvivalReflexes.isShelterUseful(0, false, 20.0f, 20, 4));
    }
}
