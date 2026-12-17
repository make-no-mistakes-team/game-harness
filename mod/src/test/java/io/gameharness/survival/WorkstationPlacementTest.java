package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class WorkstationPlacementTest {
    @Test void turnSurvivesRescoringButRepeatedMissesRetireTheCell() {
        var placement = new WorkstationPlacement();
        var feet = new BlockPos(4, 64, 8);
        var first = feet.north();
        var second = feet.east();
        for (int tick = 0; tick < 32; tick++) {
            assertTrue(placement.begin(feet, tick));
            // A drop can move out of sight during the turn, flipping the winning score.
            var winner = tick % 2 == 0 ? first : second;
            placement.aim(placement.target() == null ? winner : placement.target());
            assertEquals(first, placement.target());
        }
        assertTrue(placement.begin(feet, 32));
        assertTrue(placement.excluded(first));
        assertNull(placement.target());
        assertFalse(placement.excluded(second));
        placement.aim(second);
        placement.reject();
        assertTrue(placement.excluded(second));
    }

    @Test void reissuedPlansCannotResetAPhysicalPlacementFailure() {
        var placement = new WorkstationPlacement();
        var feet = BlockPos.ORIGIN;
        for (int tick = 0; tick < 120; tick++) {
            assertTrue(placement.begin(feet, tick));
            if (tick % 20 == 0) placement.reject();
        }
        assertFalse(placement.begin(feet, 120));
        assertFalse(placement.begin(feet, 180));
        assertTrue(placement.begin(feet.east(), 181));
        placement.aim(feet);
        placement.reset();
        assertTrue(placement.begin(feet, 182));
        assertNull(placement.target());
    }

    @Test void combineRequestedReplacementPicksButNeverSkipACompetingRecipe() {
        var trip = new TaskRunner.Task("trip", TaskRunner.TaskKind.EXPLORE_CAVE, "lava", -54, null, true, "model");
        var water = new TaskRunner.Task("water", TaskRunner.TaskKind.FILL_WATER, "water", 1, null, true, "model");
        var batch = new TaskRunner.Task("picks", TaskRunner.TaskKind.CRAFT, "stone_pickaxe", 4, null, true, "model");
        var furnace = new TaskRunner.Task("meal", TaskRunner.TaskKind.CRAFT, "furnace", 1, null, true, "model");
        var orders = new ArrayDeque<>(List.of(trip, water, batch));
        assertSame(batch, TaskRunner.replacementPick(orders, 80, 12));
        assertEquals(List.of(trip, water), List.copyOf(orders));
        orders.add(furnace);
        orders.add(batch);
        assertEquals(1, TaskRunner.replacementPick(orders, 81, 64).count());
        assertEquals(List.of(trip, water, furnace, batch), List.copyOf(orders));
    }
}
